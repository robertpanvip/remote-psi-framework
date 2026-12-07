package toml

import (
	"fmt"
	"strings"
	"testing"
)

// genTOML 生成 N 行 TOML 文档（表头+多种标量+数组，复杂度高于 Simple Language）。
func genTOML(n int) string {
	var b strings.Builder
	b.WriteString("[server]\n")
	for i := 0; i < n; i++ {
		fmt.Fprintf(&b, "key%d = \"value%d\"\n", i, i)
	}
	b.WriteString("[database]\n")
	for i := 0; i < n; i++ {
		fmt.Fprintf(&b, "port%d = %d\n", i, 8000+i)
	}
	return b.String()
}

func benchCases() []struct{ name, src string } {
	return []struct{ name, src string }{
		{"10", genTOML(5)},
		{"100", genTOML(50)},
		{"1000", genTOML(500)},
	}
}

func BenchmarkFullParse(b *testing.B) {
	for _, c := range benchCases() {
		b.Run(c.name, func(b *testing.B) {
			b.ReportAllocs()
			for i := 0; i < b.N; i++ { Parse(c.src) }
		})
	}
}

func BenchmarkLexOnly(b *testing.B) {
	for _, c := range benchCases() {
		b.Run(c.name, func(b *testing.B) {
			b.ReportAllocs()
			for i := 0; i < b.N; i++ { Lex(c.src) }
		})
	}
}
