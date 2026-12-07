// Package toml 是 JetBrains 官方 TOML 插件（IDEA 2026.2 bundled 插件
// org.toml.lang）lexer/parser 的 Go 移植版，作为「复杂语言 IDEA PSI 移植对照」
// 基准（Phase 13）。相比 Simple Language（Phase 12），TOML 的复杂度体现在：
//   - 上下文双关 token：BARE_KEY_OR_NUMBER / BARE_KEY_OR_BOOLEAN 在 key 位置
//     与 value 位置被 parser remap 成不同 elementType；
//   - 结构化容器：TABLE / ARRAY_TABLE / INLINE_TABLE / ARRAY 的嵌套与区间；
//   - 多种标量：BASIC_STRING / LITERAL_STRING / MULTILINE_* / NUMBER /
//     BOOLEAN / DATE_TIME；
//   - 错误恢复：非法裸键产生 BAD_CHARACTER + ERROR_ELEMENT。
//
// 移植依据：IDEA 2026.2 官方 TOML 插件 lexer/parser 在真实平台的 dump 输出
// （docs/13 与 testdata/idea-dump.txt），逐 token / 逐节点对齐。
package toml

// ElementType 与官方 TOML elementType 的 toString 名称一一对应（字符串便于
// 与 IDEA 侧 dump 逐字节比对）。
type ElementType string

const (
	// 复合节点（PSI composite）
	EFile        ElementType = "FILE"
	EKeyValue    ElementType = "KEY_VALUE"
	EKey         ElementType = "KEY"
	EKeySegment  ElementType = "KEY_SEGMENT"
	ELiteral     ElementType = "LITERAL"
	ETable       ElementType = "TABLE"
	ETableHeader ElementType = "TABLE_HEADER"
	EArrayTable  ElementType = "ARRAY_TABLE"
	EInlineTable ElementType = "INLINE_TABLE"
	EArray       ElementType = "ARRAY"
	EErrorElem   ElementType = "ERROR_ELEMENT"

	// token（官方 TomlElementTypes / TomlTokenType）
	EBareKey           ElementType = "BARE_KEY"
	EBareKeyOrNumber   ElementType = "BARE_KEY_OR_NUMBER"
	EBareKeyOrBoolean  ElementType = "BARE_KEY_OR_BOOLEAN"
	ETrue              ElementType = "BARE_KEY_OR_BOOLEAN" // value 位置 remap 前
	EBasicString       ElementType = "BASIC_STRING"
	ELiteralString     ElementType = "LITERAL_STRING"
	EMultiBasicString  ElementType = "MULTILINE_BASIC_STRING"
	EMultiLiteralStr   ElementType = "MULTILINE_LITERAL_STRING"
	ENumber            ElementType = "NUMBER"
	EBoolean           ElementType = "BOOLEAN"
	EDateTime          ElementType = "DATE_TIME"
	EComment           ElementType = "COMMENT"
	EBadCharacter      ElementType = "BAD_CHARACTER"

	// 平台 token
	EWhitespace ElementType = "WHITE_SPACE"

	// 标点 token 的 elementType toString 即符号本身（实测 dump）
	EEq     ElementType = "="
	ELBrack ElementType = "["
	ERBrack ElementType = "]"
	ELCurly ElementType = "{"
	ERCurly ElementType = "}"
	EComma ElementType = ","
	// DOT 官方 token 的 toString() 为空（对照 dump：树节点打印为 "( [13,14)"，
	// token 序列打印为 "[13,14)"），忠实还原此行为。
	EDot ElementType = ""
)

// Token 是一个词法单元，偏移为 UTF-16 code unit（与 IDEA CharSequence 一致）。
type Token struct {
	Type       ElementType
	StartUTF16 int
	EndUTF16   int
	Text       string
}

func isBareKeyChar(b byte) bool {
	return b == '_' || b == '-' ||
		(b >= 'a' && b <= 'z') || (b >= 'A' && b <= 'Z') || (b >= '0' && b <= '9')
}
func isDigit(b byte) bool { return b >= '0' && b <= '9' }
func isWS(b byte) bool    { return b == ' ' || b == '\t' || b == '\n' || b == '\r' }

// utf16Len / decodeRune 与 simplelang 同语义：UTF-8 字节串 → UTF-16 code unit 数。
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

// matchDateTime 尝试从 pos 匹配 TOML 日期/时间字面量，返回结束字节位置；不匹配返回 -1。
// 官方 lexer 把 DATE_TIME 作为单一 token（含可选的 T/空格、小数秒、Z/±HH:MM 偏移）。
func matchDateTime(src string, pos int) int {
	p := pos
	// date: YYYY-MM-DD
	for n := 0; n < 4; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	if p >= len(src) || src[p] != '-' { return -1 }; p++
	for n := 0; n < 2; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	if p >= len(src) || src[p] != '-' { return -1 }; p++
	for n := 0; n < 2; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	// 到此至少是 local date
	if p >= len(src) { return p }
	sep := src[p]
	if sep != 'T' && sep != 't' && sep != ' ' { return p }
	p++
	// time: HH:MM:SS
	for n := 0; n < 2; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	if p >= len(src) || src[p] != ':' { return -1 }; p++
	for n := 0; n < 2; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	if p >= len(src) || src[p] != ':' { return -1 }; p++
	for n := 0; n < 2; n++ {
		if p >= len(src) || !isDigit(src[p]) { return -1 }
		p++
	}
	// 可选小数秒
	if p < len(src) && src[p] == '.' {
		p++
		start := p
		for p < len(src) && isDigit(src[p]) { p++ }
		if p == start { return -1 }
	}
	// 可选 Z / ±HH:MM
	if p < len(src) && (src[p] == 'Z' || src[p] == 'z') {
		p++
	} else if p < len(src) && (src[p] == '+' || src[p] == '-') {
		p++
		for n := 0; n < 2; n++ {
			if p >= len(src) || !isDigit(src[p]) { return -1 }
			p++
		}
		if p >= len(src) || src[p] != ':' { return -1 }; p++
		for n := 0; n < 2; n++ {
			if p >= len(src) || !isDigit(src[p]) { return -1 }
			p++
		}
	}
	return p
}

// matchNumber 匹配数值字面量。返回 (end, ambiguous, ok)：
// ambiguous=true 表示纯数字串（官方 token 为 BARE_KEY_OR_NUMBER）；
// ok=false 表示不匹配。
func matchNumber(src string, pos int) (int, bool, bool) {
	p := pos
	for p < len(src) && isDigit(src[p]) { p++ }
	if p == pos { return 0, false, false }
	// 小数 / 指数 → 明确 NUMBER（含 '.' 不可能是裸键）
	if p < len(src) && src[p] == '.' && p+1 < len(src) && isDigit(src[p+1]) {
		p++
		for p < len(src) && isDigit(src[p]) { p++ }
		return p, false, true
	}
	if p < len(src) && (src[p] == 'e' || src[p] == 'E') {
		q := p + 1
		if q < len(src) && (src[q] == '+' || src[q] == '-') { q++ }
		if q < len(src) && isDigit(src[q]) {
			for q < len(src) && isDigit(src[q]) { q++ }
			return q, false, true
		}
	}
	return p, true, true // 纯数字串 → BARE_KEY_OR_NUMBER
}

// lex 按官方 TOML 词法规则切词。返回 token 序列（偏移为 UTF-16）。
func lex(src string) []Token {
	var out []Token
	bytePos, u16Pos := 0, 0
	emit := func(typ ElementType, endByte int) {
		text := src[bytePos:endByte]
		out = append(out, Token{typ, u16Pos, u16Pos + utf16Len(text), text})
		u16Pos += utf16Len(text)
		bytePos = endByte
	}

	for bytePos < len(src) {
		c := src[bytePos]

		// WHITE_SPACE = [ \t\n\r]+
		if isWS(c) {
			j := bytePos + 1
			for j < len(src) && isWS(src[j]) { j++ }
			emit(EWhitespace, j)
			continue
		}

		// COMMENT = '#' 到行尾
		if c == '#' {
			j := bytePos + 1
			for j < len(src) && src[j] != '\n' && src[j] != '\r' { j++ }
			emit(EComment, j)
			continue
		}

		// 多行字符串优先（""" / '''）
		if c == '"' && bytePos+2 < len(src) && src[bytePos+1] == '"' && src[bytePos+2] == '"' {
			j := skipMultiline(src, bytePos+3, '"')
			emit(EMultiBasicString, j)
			continue
		}
		if c == '\'' && bytePos+2 < len(src) && src[bytePos+1] == '\'' && src[bytePos+2] == '\'' {
			j := skipMultiline(src, bytePos+3, '\'')
			emit(EMultiLiteralStr, j)
			continue
		}
		// 单行字符串
		if c == '"' {
			j := skipQuoted(src, bytePos+1, '"', true)
			emit(EBasicString, j)
			continue
		}
		if c == '\'' {
			j := skipQuoted(src, bytePos+1, '\'', false)
			emit(ELiteralString, j)
			continue
		}

		// DATE_TIME 优先于裸键（否则 ':' 会被切成 BAD_CHARACTER）
		if dt := matchDateTime(src, bytePos); dt > bytePos {
			emit(EDateTime, dt)
			continue
		}

		// 数值：纯数字 → BARE_KEY_OR_NUMBER；含小数点/指数 → NUMBER
		if isDigit(c) {
			end, ambiguous, ok := matchNumber(src, bytePos)
			if ok {
				if ambiguous { emit(EBareKeyOrNumber, end) } else { emit(ENumber, end) }
				continue
			}
		}

		// 裸键 / true|false 双关 token
		if isBareKeyChar(c) {
			j := bytePos + 1
			for j < len(src) && isBareKeyChar(src[j]) { j++ }
			text := src[bytePos:j]
			if text == "true" || text == "false" {
				emit(EBareKeyOrBoolean, j)
			} else {
				emit(EBareKey, j)
			}
			continue
		}

		// 标点
		switch c {
		case '=': emit(EEq, bytePos+1); continue
		case '[': emit(ELBrack, bytePos+1); continue
		case ']': emit(ERBrack, bytePos+1); continue
		case '{': emit(ELCurly, bytePos+1); continue
		case '}': emit(ERCurly, bytePos+1); continue
		case ',': emit(EComma, bytePos+1); continue
		case '.': emit(EDot, bytePos+1); continue
		}

		// 兜底：BAD_CHARACTER（逐 rune，与官方 JFlex 一致）
		_, size := decodeRune(src, bytePos)
		emit(EBadCharacter, bytePos+size)
	}
	return out
}

// skipQuoted 跳过单行引号串，返回闭合引号后的字节位置。basic=true 时处理反斜杠转义。
func skipQuoted(src string, from int, quote byte, basic bool) int {
	j := from
	for j < len(src) {
		ch := src[j]
		if basic && ch == '\\' && j+1 < len(src) {
			j += 2
			continue
		}
		if ch == quote { return j + 1 }
		if ch == '\n' || ch == '\r' { return j } // 未闭合，就近截断
		_, size := decodeRune(src, j)
		j += size
	}
	return j
}

// skipMultiline 跳过多行引号串，返回三引号闭合后的字节位置。
func skipMultiline(src string, from int, quote byte) int {
	j := from
	for j+2 < len(src) {
		if src[j] == quote && src[j+1] == quote && src[j+2] == quote {
			return j + 3
		}
		_, size := decodeRune(src, j)
		j += size
	}
	return len(src)
}

// Lex 导出包装，供 benchmark 与外部工具调用。
func Lex(src string) []Token { return lex(src) }
