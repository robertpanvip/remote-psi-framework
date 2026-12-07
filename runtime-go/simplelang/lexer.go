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
//
// 语义：SEPARATOR / WHITE_SPACE 规则会 yybegin(WAITING_VALUE)，在该状态下
// KEY_CHARACTER+ 规则不再匹配，值由 FIRST_VALUE_CHARACTER 规则接管。这正是
// `foo=bar` 中 bar 被识别为 VALUE 而非 KEY 的原因（否则 grammar
// `property ::= KEY? SEPARATOR VALUE?` 无法归约）。移植版忠实还原此状态机。
type LexerState int

const (
	StateInitial LexerState = iota
	StateWaitingValue
)

// isKeyChar 判定 KEY_CHARACTER = [^:=\ \n\t\f\\] | "\\ "
// 注意：官方 KEY_CHARACTER 排除冒号、等号、空格、换行、tab、formfeed、反斜杠，
// 但允许转义序列 "\ "（反斜杠 + 空格）作为一个整体。
func isKeyChar(b byte) bool {
	switch b {
	case ':', '=', ' ', '\n', '\t', '\f', '\\', '\r':
		return false
	}
	return true
}

// isValueChar 判定 VALUE_CHARACTER = [^\n\f\\] | "\\"{CRLF} | "\\".
// 普通值字符排除换行(\n)、formfeed(\f)、反斜杠；反斜杠仅作为转义引导。
func isValueChar(b byte) bool {
	switch b {
	case '\n', '\f', '\\':
		return false
	}
	return true
}

// isFirstValueChar 判定 FIRST_VALUE_CHARACTER = [^ \n\f\\] | "\\"{CRLF} | "\\".
// 与 VALUE_CHARACTER 相比额外排除前导空格（值的首个字符不能是空格）。
func isFirstValueChar(b byte) bool {
	switch b {
	case ' ', '\n', '\f', '\\':
		return false
	}
	return true
}

// isCR 判定 \R（CRLF）：\r 或 \n。官方 CRLF=\R 覆盖 \r\n / \n / \r。
func isCR(b byte) bool { return b == '\r' || b == '\n' }

// isWhiteSpace JFlex: WHITE_SPACE=[\ \n\t\f]。注意不含 \r（\r 归 CRLF）。
func isWhiteSpace(b byte) bool {
	return b == ' ' || b == '\n' || b == '\t' || b == '\f'
}

// utf16Len 返回 UTF-8 字节串 s 的 UTF-16 code unit 长度。
func utf16Len(s string) int {
	n := 0
	for i := 0; i < len(s); {
		_, size := decodeRune(s, i)
		if size >= 4 {
			n += 2 // 辅助平面字符在 UTF-16 中占 2 个 code unit
		} else {
			n++
		}
		i += size
	}
	return n
}

// decodeRune 从字节索引 i 解码一个 rune 的码点与宽度，与 tree.runeAt 同语义。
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

// lex 按官方 Simple.flex 的规则与状态机切词。
// 输入为 UTF-8 字符串，输出 token 的偏移统一换算为 UTF-16 code unit。
func lex(src string) []Token {
	var out []Token
	state := StateInitial
	// bytePos 是字节偏移，u16Pos 是与之对应的 UTF-16 偏移；二者同步推进。
	bytePos := 0
	u16Pos := 0

	emit := func(typ ElementType, endByte int) {
		text := src[bytePos:endByte]
		out = append(out, Token{
			Type: typ, StartUTF16: u16Pos,
			EndUTF16: u16Pos + utf16Len(text), Text: text,
		})
		u16Pos += utf16Len(text)
		bytePos = endByte
	}

	for bytePos < len(src) {
		c := src[bytePos]

		// END_OF_LINE_COMMENT = ("#"|"!")[^\r\n]*  → yybegin(YYINITIAL)
		if c == '#' || c == '!' {
			j := bytePos + 1
			for j < len(src) && src[j] != '\r' && src[j] != '\n' {
				j++
			}
			emit(EComment, j)
			state = StateInitial
			continue
		}

		// KEY_CHARACTER+ （含转义 "\ " 作为一个整体）—— 仅在 YYINITIAL 态匹配。
		// WAITING_VALUE 态禁用此规则，值由 VALUE 规则接管（见类型注释）。
		if state == StateInitial && isKeyChar(c) {
			j := bytePos
			for j < len(src) {
				ch := src[j]
				if ch == '\\' && j+1 < len(src) && src[j+1] == ' ' {
					j += 2 // 转义空格整体消费
					continue
				}
				if !isKeyChar(ch) {
					break
				}
				_, size := decodeRune(src, j)
				j += size
			}
			emit(EKey, j)
			state = StateInitial
			continue
		}

		// SEPARATOR = [:=]  → yybegin(WAITING_VALUE)
		if c == ':' || c == '=' {
			emit(ESeparator, bytePos+1)
			state = StateWaitingValue
			continue
		}

		// {CRLF}({CRLF}|{WHITE_SPACE})+  —— 至少一个 CR/LF，后跟更多 CR/LF 或空白 => WHITE_SPACE
		if isCR(c) {
			j := bytePos + 1
			for j < len(src) && (isCR(src[j]) || isWhiteSpace(src[j])) {
				j++
			}
			emit(EWhitespace, j)
			state = StateInitial
			continue
		}

		// {WHITE_SPACE}+ => WAITING_VALUE（官方规则顺序：在 CRLF 之后、VALUE 之前）
		if isWhiteSpace(c) {
			j := bytePos
			for j < len(src) && isWhiteSpace(src[j]) {
				j++
			}
			emit(EWhitespace, j)
			state = StateWaitingValue
			continue
		}

		// {FIRST_VALUE_CHARACTER}{VALUE_CHARACTER}* —— 支持反斜杠转义
		if isFirstValueChar(c) || c == '\\' {
			j := bytePos
			first := true
			for j < len(src) {
				ch := src[j]
				if ch == '\\' && j+1 < len(src) {
					// "\\"{CRLF} | "\\". ：反斜杠总是吃掉下一个字符（含转义 CR/LF）
					j += 2
					first = false
					continue
				}
				if first {
					if !isFirstValueChar(ch) {
						break
					}
					first = false
				} else if !isValueChar(ch) {
					break
				}
				_, size := decodeRune(src, j)
				j += size
			}
			emit(EValue, j)
			state = StateInitial
			continue
		}

		// [^] => BAD_CHARACTER（兜底，逐字节，与 JFlex 一致）
		_, size := decodeRune(src, bytePos)
		emit(EBadCharacter, bytePos+size)
		state = StateInitial
	}

	return out
}

// Lex 是 lex 的导出包装，供 benchmark 与外部工具调用。
func Lex(src string) []Token { return lex(src) }
