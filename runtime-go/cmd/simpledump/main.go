// simpledump 把 Go 移植版 Simple Language 解析结果 dump 成与 IDEA 侧
// SimpleParsingDumpTest 同格式的文本，用于逐字节对照验证移植正确性。
package main

import (
	"fmt"
	"os"

	"remote-psi/runtime-go/simplelang"
)

var cases = []string{
	"foo=bar",
	"foo=bar\n# comment\nkey: value",
	"standalone",
	`my\ key=value`,
	"中文=😀",
}

func quote(s string) string {
	const hex = "0123456789abcdef"
	b := []byte{'"'}
	for i := 0; i < len(s); i++ {
		c := s[i]
		switch c {
		case '"':
			b = append(b, '\\', '"')
		case '\\':
			b = append(b, '\\', '\\')
		case '\n':
			b = append(b, '\\', 'n')
		case '\r':
			b = append(b, '\\', 'r')
		case '\t':
			b = append(b, '\\', 't')
		default:
			if c < 0x20 {
				b = append(b, '\\', 'x', hex[c>>4], hex[c&0xf])
			} else {
				b = append(b, c)
			}
		}
	}
	return string(append(b, '"'))
}

func main() {
	out := ""
	for _, src := range cases {
		out += "=== SRC " + quote(src) + " ===\n"
		tree := simplelang.Parse(src)
		out += "TREE: " + tree.DumpSEXpr() + "\n"
		out += "TOKENS:\n"
		for _, t := range simplelang.Lex(src) {
			out += fmt.Sprintf("%s[%d,%d) %s\n", t.Type, t.StartUTF16, t.EndUTF16, quote(t.Text))
		}
	}
	if len(os.Args) > 1 {
		if err := os.WriteFile(os.Args[1], []byte(out), 0644); err != nil {
			panic(err)
		}
		return
	}
	fmt.Print(out)
}
