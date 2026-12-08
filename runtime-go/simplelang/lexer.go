// Package simplelang 是 JetBrains 官方 Simple Language（IntelliJ Platform
// Custom Language Support Tutorial 的 .properties 小语言）的 Go 移植版。
//
// 移植依据（官方源码，Apache-2.0）：
//   - Simple.flex       —— JFlex 词法规则
//   - Simple.bnf        —— Grammar-Kit 语法规则
//   - SimpleTypes.java  —— elementType 常量
//
// 目的：作为「用 IDEA PSI 实现的小语言」的可对照基准——Go 移植版与原生
// IDEA 版解析同一份文本，逐节点对照 elementType / offset / text 以验证
// 移植正确性，并对照纯解析速度。详见 docs/11-IDEA-PSI-对照基准.md。
package simplelang

// ElementType 与官方 SimpleTypes / TokenType 的 elementType 名称一一对应。
// 用字符串而非整数，便于与 IDEA 侧 dump 出的树逐节点文本比对。
type ElementType string

const (
	// 语法节点（PSI composite）
	EFile     ElementType = "SIMPLE_FILE" // 官方 grammar: simpleFile（composite root）
	EProperty ElementType = "PROPERTY"    // official SimpleTypes.PROPERTY

	// token（官方 SimpleTypes）
	EComment   ElementType = "COMMENT"
	ECRLF      ElementType = "CRLF"
	EKey       ElementType = "KEY"
	ESeparator ElementType = "SEPARATOR"
	EValue     ElementType = "VALUE"

	// 平台 token（com.intellij.psi.TokenType）
	EWhitespace   ElementType = "WHITE_SPACE"
	EBadCharacter ElementType = "BAD_CHARACTER"

	// PsiBuilder 错误恢复节点（recoverWhile 生成的 ERROR_ELEMENT）
	EErrorElem ElementType = "ERROR_ELEMENT"
)

// Token 是一个词法单元。Start/End 均为 UTF-16 code unit 偏移，与 IDEA
// CharSequence 偏移口径一致（Java String / PsiElement.getTextRange()）。
type Token struct {
	Type       ElementType
	StartUTF16 int
	EndUTF16   int
	Text       string
}

// LexerState 对应 Simple.flex 的 %state WAITING_VALUE。
type LexerState int

const (
	StateInitial LexerState = iota
	StateWaitingValue
)

// 以下是官方 Simple.flex 的字符类（逐字）：
//
//	CRLF=\R
//	WHITE_SPACE=[\ \n\t\f]
//	FIRST_VALUE_CHARACTER=[^ \n\f\\] | "\\"{CRLF} | "\\".
//	VALUE_CHARACTER=[^\n\f\\] | "\\"{CRLF} | "\\".
//	END_OF_LINE_COMMENT=("#"|"!")[^\r\n]*
//	SEPARATOR=[:=]
//	KEY_CHARACTER=[^:=\ \n\t\f\\] | "\\ "
//
// 注意：KEY_CHARACTER **不排除 \r**（这是之前穷举暴露的关键 bug：\r 单独
// 出现时应是 KEY，而不是 WHITE_SPACE）；FIRST_VALUE_CHARACTER / VALUE_CHARACTER
// 同样允许 \r。

func isKeyChar(b byte) bool {
	switch b {
	case ':', '=', ' ', '\n', '\t', '\f', '\\':
		return false
	}
	return true
}

func isValueChar(b byte) bool {
	switch b {
	case '\n', '\f', '\\':
		return false
	}
	return true
}

func isFirstValueChar(b byte) bool {
	switch b {
	case ' ', '\n', '\f', '\\':
		return false
	}
	return true
}

// isCR 判定 \R（CRLF）：\r 或 \n（\r\n 由两个 CRLF 字符组成，JFlex 最长匹配
// 会优先吞 \r\n，但作为字符类成员等价于逐字符处理）。
func isCR(b byte) bool { return b == '\r' || b == '\n' }

func isWhiteSpace(b byte) bool {
	return b == ' ' || b == '\n' || b == '\t' || b == '\f'
}

// utf16Len 返回 UTF-8 字节串 s 的 UTF-16 code unit 长度。
func utf16Len(s string) int {
	n := 0
	for i := 0; i < len(s); {
		_, size := decodeRune(s, i)
		if size >= 4 {
			n += 2
		} else {
			n++
		}
		i += size
	}
	return n
}

func decodeRune(s string, i int) (rune, int) {
	c := s[i]
	switch {
	case c < 0x80:
		return rune(c), 1
	case c&0xE0 == 0xC0 && i+1 < len(s):
		return rune(c&0x1F)<<6 | rune(s[i+1]&0x3F), 2
	case c&0xF0 == 0xE0 && i+2 < len(s):
		return rune(c&0x0F)<<12 | rune(s[i+1]&0x3F)<<6 | rune(s[i+2]&0x3F), 3
	case c&0xF8 == 0xF0 && i+3 < len(s):
		return rune(c&0x07)<<18 | rune(s[i+1]&0x3F)<<12 | rune(s[i+2]&0x3F)<<6 | rune(s[i+3]&0x3F), 4
	default:
		return rune(c), 1
	}
}

// escapedLen 返回从 pos 起反斜杠转义消耗的字节数。
// 官方 "\\"{CRLF} | "\\". ：反斜杠吃一个字符；若后跟 \r\n，JFlex 的 \R
// 最长匹配会吞 3 字节（\ + \r\n），否则 "\\". 吞 2 字节。
func escapedLen(src string, pos int) int {
	if src[pos] != '\\' || pos+1 >= len(src) {
		return 0
	}
	if src[pos+1] == '\r' && pos+2 < len(src) && src[pos+2] == '\n' {
		return 3
	}
	return 2
}

// rule 是一次规则匹配的候选。prio 为官方 flex 中的声明顺序（同长度取先声明）。
type rule struct {
	end  int
	typ  ElementType
	next LexerState
	prio int
}

// best 在同一批候选中选 JFlex 语义的胜者：最长匹配，同长按声明顺序。
func best(cands []rule) rule {
	b := cands[0]
	for _, c := range cands[1:] {
		if c.end > b.end || (c.end == b.end && c.prio < b.prio) {
			b = c
		}
	}
	return b
}

// lex 按官方 Simple.flex 的状态机与最长匹配语义切词。
// 规则声明顺序（prio）：
//
//	1 END_OF_LINE_COMMENT      <YYINITIAL>      -> COMMENT,   INITIAL
//	2 KEY_CHARACTER+           <YYINITIAL>      -> KEY,       INITIAL
//	3 SEPARATOR                <YYINITIAL>      -> SEPARATOR, WAITING
//	4 CRLF(CRLF|WS)+           <WAITING_VALUE>  -> WS,        INITIAL
//	5 WHITE_SPACE+             <WAITING_VALUE>  -> WS,        WAITING
//	6 FIRST_VALUE VALUE*       <WAITING_VALUE>  -> VALUE,     INITIAL
//	7 (CRLF|WS)+               (both)           -> WS,        INITIAL
//	8 [^]                      (both)           -> BAD_CHARACTER
func lex(src string) []Token {
	var out []Token
	state := StateInitial
	bytePos, u16Pos := 0, 0

	for bytePos < len(src) {
		var cands []rule

		// prio 1: END_OF_LINE_COMMENT = ("#"|"!")[^\r\n]*  —— 仅 <YYINITIAL>
		if state == StateInitial && (src[bytePos] == '#' || src[bytePos] == '!') {
			j := bytePos + 1
			for j < len(src) && src[j] != '\r' && src[j] != '\n' {
				j++
			}
			cands = append(cands, rule{j, EComment, StateInitial, 1})
		}

		if state == StateInitial {
			// prio 2: KEY_CHARACTER+。KEY_CHARACTER 含转义 "\ "（反斜杠+空格），
			// 因此 '\' 后紧跟空格时也可作为 key 起始。
			if isKeyChar(src[bytePos]) || (src[bytePos] == '\\' && bytePos+1 < len(src) && src[bytePos+1] == ' ') {
				j := bytePos
				for j < len(src) {
					if src[j] == '\\' && j+1 < len(src) && src[j+1] == ' ' {
						j += 2
						continue
					}
					if !isKeyChar(src[j]) {
						break
					}
					_, size := decodeRune(src, j)
					j += size
				}
				cands = append(cands, rule{j, EKey, StateInitial, 2})
			}
			// prio 3: SEPARATOR = [:=]
			if src[bytePos] == ':' || src[bytePos] == '=' {
				cands = append(cands, rule{bytePos + 1, ESeparator, StateWaitingValue, 3})
			}
		} else {
			// prio 4: CRLF(CRLF|WS)+ —— 至少一个 CR/LF，后跟 CRLF 或 WS
			if isCR(src[bytePos]) {
				j := bytePos
				sawCR := false
				for j < len(src) && (isCR(src[j]) || isWhiteSpace(src[j])) {
					if isCR(src[j]) {
						sawCR = true
					}
					j++
				}
				if sawCR && j > bytePos+1 {
					cands = append(cands, rule{j, EWhitespace, StateInitial, 4})
				}
			}
			// prio 5: WHITE_SPACE+
			if isWhiteSpace(src[bytePos]) {
				j := bytePos
				for j < len(src) && isWhiteSpace(src[j]) {
					j++
				}
				cands = append(cands, rule{j, EWhitespace, StateWaitingValue, 5})
			}
			// prio 6: FIRST_VALUE_CHARACTER VALUE_CHARACTER*
			if isFirstValueChar(src[bytePos]) || escapedLen(src, bytePos) > 0 {
				j := bytePos
				first := true
				for j < len(src) {
					if n := escapedLen(src, j); n > 0 {
						j += n
						first = false
						continue
					}
					if first {
						if !isFirstValueChar(src[j]) {
							break
						}
						first = false
					} else if !isValueChar(src[j]) {
						break
					}
					_, size := decodeRune(src, j)
					j += size
				}
				if j > bytePos {
					cands = append(cands, rule{j, EValue, StateInitial, 6})
				}
			}
		}

		// prio 7: ({CRLF}|{WHITE_SPACE})+ —— 两个 lexical state 都生效
		if isCR(src[bytePos]) || isWhiteSpace(src[bytePos]) {
			j := bytePos
			for j < len(src) && (isCR(src[j]) || isWhiteSpace(src[j])) {
				j++
			}
			cands = append(cands, rule{j, EWhitespace, StateInitial, 7})
		}

		// prio 8: [^] -> BAD_CHARACTER（逐 rune）
		_, size := decodeRune(src, bytePos)
		cands = append(cands, rule{bytePos + size, EBadCharacter, StateInitial, 8})

		win := best(cands)
		text := src[bytePos:win.end]
		out = append(out, Token{win.typ, u16Pos, u16Pos + utf16Len(text), text})
		u16Pos += utf16Len(text)
		bytePos = win.end
		state = win.next
	}

	return out
}

// Lex 是 lex 的导出包装，供 benchmark 与外部工具调用。
func Lex(src string) []Token { return lex(src) }
