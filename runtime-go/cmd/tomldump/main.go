// tomldump 把 Go 移植版 TOML 解析结果 dump 成与 IDEA 侧 TomlParsingDumpTest
// 同格式的文本，用于逐字节对照验证复杂语言移植正确性（Phase 13）。
package main

import (
	"fmt"
	"os"
	"strings"

	"remote-psi/runtime-go/toml"
)

var cases = []string{
	"key = \"value\"",
	"title = \"TOML Example\"\n[owner]\nname = \"Tom\"\nage = 30",
	"[[products]]\nname = \"Hammer\"\n[[products]]\nname = \"Nail\"",
	"point = { x = 1, y = 2 }\nnums = [1, 2, 3]",
	"n = 42\nf = 3.14\nb = true\nd = 1979-05-27T07:32:00Z",
	"# comment\nkey.sub = 'literal'\nmulti = \"\"\"line1\nline2\"\"\"",
	"中文键 = \"😀 emoji\"",
}

func quote(s string) string {
	const hex = "0123456789abcdef"
	var b []byte
	b = append(b, '"')
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case '"': b = append(b, '\\', '"')
		case '\\': b = append(b, '\\', '\\')
		case '\n': b = append(b, '\\', 'n')
		case '\r': b = append(b, '\\', 'r')
		case '\t': b = append(b, '\\', 't')
		default:
			if c < 0x20 { b = append(b, '\\', 'x', hex[c>>4], hex[c&0xf]) } else { b = append(b, c) }
		}
	}
	return string(append(b, '"'))
}

func main() {
	var out strings.Builder
	for _, src := range cases {
		out.WriteString("=== SRC ")
		out.WriteString(quote(src))
		out.WriteString(" ===\n")
		out.WriteString("TREE: ")
		out.WriteString(toml.Parse(src).DumpSEXpr())
		out.WriteString("\n")
		out.WriteString("TOKENS:\n")
		for _, t := range toml.Lex(src) {
			out.WriteString(fmt.Sprintf("%s[%d,%d) %s\n", t.Type, t.StartUTF16, t.EndUTF16, quote(t.Text)))
		}
	}
	if len(os.Args) > 1 {
		if err := os.WriteFile(os.Args[1], []byte(out.String()), 0644); err != nil {
			panic(err)
		}
		return
	}
	fmt.Print(out.String())
}
