package simplelang

import (
	"fmt"
	"testing"
)

// 生成代表性的 .properties 源：N 行 key=value（含注释与空行）。
func genProps(lines int) string {
	b := ""
	for i := 0; i < lines; i++ {
		switch i % 5 {
		case 0:
			b += fmt.Sprintf("key%d=value%d\n", i, i)
		case 1:
			b += fmt.Sprintf("# comment %d\n", i)
		case 2:
			b += fmt.Sprintf("name.%d = hello world %d\n", i, i)
		case 3:
			b += "\n"
		default:
			b += fmt.Sprintf("standalone%d\n", i)
		}
	}
	return b
}

// BenchmarkFullParse 冷解析（每次重新 lex+parse 整个文件），不带缓存。
func BenchmarkFullParse(b *testing.B) {
	for _, n := range []int{10, 100, 1000} {
		b.Run(fmt.Sprintf("lines=%d", n), func(b *testing.B) {
			src := genProps(n)
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				Parse(src)
			}
		})
	}
}

// BenchmarkLexOnly 仅词法分析，量化 lexer 部分开销。
func BenchmarkLexOnly(b *testing.B) {
	for _, n := range []int{10, 100, 1000} {
		b.Run(fmt.Sprintf("lines=%d", n), func(b *testing.B) {
			src := genProps(n)
			b.ReportAllocs()
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				lex(src)
			}
		})
	}
}
