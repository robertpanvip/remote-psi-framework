// Package json 是 JetBrains 官方 JSON 插件（IDEA 2026.2 bundled 插件
// com.intellij.modules.json）lexer/parser 的 Go 移植版，作为「复杂语言 IDEA PSI
// 移植对照」基准（Phase 14）。相比 TOML（单层表+标量），JSON 的复杂度体现在：
//   - 嵌套容器：OBJECT / ARRAY 递归嵌套；
//   - 复合 PROPERTY 节点包住 key + ':' + value；
//   - 字符串双关：引号串是 STRING_LITERAL > DOUBLE_QUOTED_STRING 两层；
//     裸 key（{key:1}）是 REFERENCE_EXPRESSION > IDENTIFIER；
//   - 注释 token（LINE_COMMENT / BLOCK_COMMENT）与 WHITE_SPACE 直接进 AST；
//   - 错误恢复：ERROR_ELEMENT（零宽或含 token）。
//
// 移植依据：IDEA 2026.2 官方 JSON 插件 lexer/parser 在真实平台的 dump 输出
// （docs/22 与 testdata/idea-dump.txt），逐 token / 逐节点对齐。
package json

// ElementType 与官方 JSON elementType 的 toString 名称一一对应（字符串便于
// 与 IDEA 侧 dump 逐字节比对）。
type ElementType string

const (
	// 复合节点（PSI composite）
	EFile        ElementType = "FILE"
	EObject      ElementType = "OBJECT"
	EArray       ElementType = "ARRAY"
	EProperty    ElementType = "PROPERTY"
	EStringLit   ElementType = "STRING_LITERAL"
	ENumberLit   ElementType = "NUMBER_LITERAL"
	EBoolLit     ElementType = "BOOLEAN_LITERAL"
	ENullLit     ElementType = "NULL_LITERAL"
	EReference   ElementType = "REFERENCE_EXPRESSION"
	EErrorElem   ElementType = "ERROR_ELEMENT"

	// token（官方 JsonElementTypes token 部分）
	EDoubleStr    ElementType = "DOUBLE_QUOTED_STRING"
	ESingleStr    ElementType = "SINGLE_QUOTED_STRING"
	ENumber       ElementType = "NUMBER"
	EIdentifier   ElementType = "IDENTIFIER"
	ETrue         ElementType = "true"
	EFalse        ElementType = "false"
	ENull         ElementType = "null"
	ELineComment  ElementType = "LINE_COMMENT"
	EBlockComment ElementType = "BLOCK_COMMENT"
	EWhitespace   ElementType = "WHITE_SPACE"

	// 标点 token 的 elementType toString 即符号本身（实测 dump）
	ELCurly ElementType = "{"
	ERCurly ElementType = "}"
	ELBrack ElementType = "["
	ERBrack ElementType = "]"
	EColon  ElementType = ":"
	EComma  ElementType = ","
)

// Token 是一个词法单元。偏移同时提供 UTF-16 code unit（与 IDEA dump 对齐）与
// UTF-8 字节（snapshot 桥接用）；Text 为原文切片。
type Token struct {
	Type       ElementType
	StartU16   int
	EndU16     int
	StartByte  int
	EndByte    int
	Text       string
}

// utf16Len 返回一段 UTF-8 文本的 UTF-16 code unit 长度。
func utf16Len(s string) int {
	n := 0
	for i := 0; i < len(s); {
		c := s[i]
		switch {
		case c < 0x80:
			n++
			i++
		case c&0xE0 == 0xC0 && i+1 < len(s):
			n++
			i += 2
		case c&0xF0 == 0xE0 && i+2 < len(s):
			n++
			i += 3
		default: // 4 字节 = surrogate pair
			n += 2
			i += 4
		}
	}
	return n
}

func isIdentStart(c byte) bool {
	return c == '_' || c == '$' || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c >= 0x80
}
func isIdentPart(c byte) bool {
	return isIdentStart(c) || (c >= '0' && c <= '9')
}
func isWs(c byte) bool {
	return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f'
}

// lex 对 JSON 源码做词法分析，偏移按 UTF-16 code unit 与 UTF-8 字节双重记录。
func lex(src string) []Token {
	out := make([]Token, 0, len(src)/2+8)
	u16 := 0
	// emit 用原文切片推导两种偏移，避免重复计算。
	emit := func(typ ElementType, bs, be int) {
		text := src[bs:be]
		out = append(out, Token{typ, u16, u16 + utf16Len(text), bs, be, text})
		u16 += utf16Len(text)
	}
	for i := 0; i < len(src); {
		c := src[i]
		// 空白
		if isWs(c) {
			j := i + 1
			for j < len(src) && isWs(src[j]) {
				j++
			}
			emit(EWhitespace, i, j)
			i = j
			continue
		}
		// 行注释 // 与块注释 /* */
		if c == '/' && i+1 < len(src) {
			if src[i+1] == '/' {
				j := i + 2
				for j < len(src) && src[j] != '\n' && src[j] != '\r' {
					j++
				}
				emit(ELineComment, i, j)
				i = j
				continue
			}
			if src[i+1] == '*' {
				j := i + 2
				for j+1 < len(src) && !(src[j] == '*' && src[j+1] == '/') {
					j++
				}
				if j+1 < len(src) {
					j += 2
				} else {
					j = len(src)
				}
				emit(EBlockComment, i, j)
				i = j
				continue
			}
		}
		// 双引号 / 单引号字符串（含转义）
		if c == '"' || c == '\'' {
			quote := c
			j := i + 1
			for j < len(src) {
				if src[j] == '\\' && j+1 < len(src) {
					j += 2
					continue
				}
				if src[j] == quote {
					j++
					break
				}
				j++
			}
			typ := EDoubleStr
			if quote == '\'' {
				typ = ESingleStr
			}
			emit(typ, i, j)
			i = j
			continue
		}
		// 数字：负号、整数、小数、指数
		if (c >= '0' && c <= '9') || (c == '-' && i+1 < len(src) && src[i+1] >= '0' && src[i+1] <= '9') {
			j := i + 1
			for j < len(src) {
				d := src[j]
				if (d >= '0' && d <= '9') || d == '.' || d == 'e' || d == 'E' || d == '+' || d == '-' {
					j++
				} else {
					break
				}
			}
			emit(ENumber, i, j)
			i = j
			continue
		}
		// 标识符（含 true/false/null 关键字）
		if isIdentStart(c) {
			j := i + 1
			for j < len(src) && isIdentPart(src[j]) {
				j++
			}
			text := src[i:j]
			typ := EIdentifier
			switch text {
			case "true":
				typ = ETrue
			case "false":
				typ = EFalse
			case "null":
				typ = ENull
			}
			emit(typ, i, j)
			i = j
			continue
		}
		// 标点
		var typ ElementType
		switch c {
		case '{':
			typ = ELCurly
		case '}':
			typ = ERCurly
		case '[':
			typ = ELBrack
		case ']':
			typ = ERBrack
		case ':':
			typ = EColon
		case ',':
			typ = EComma
		default:
			typ = EIdentifier // 未知字符兜底（个别非法用例可能与官方 BAD_CHARACTER 有差异）
		}
		emit(typ, i, i+1)
		i++
	}
	return out
}

// DumpTokens 导出与 IDEA 侧完全同格式的 token 序列（parity 对照用）。
func DumpTokens(src string) string {
	return dumpTokens(lex(src))
}
