package document

import (
	"fmt"
	"strings"
	"testing"
	"unicode/utf16"
)

func TestApplyTextEditsAscii(t *testing.T) {
	src := "func add(a, b) { return a; }"
	// 在 "return a;" 后插入 " + b"（offset 以 UTF-16 计，ASCII 与字节一致）
	end := uint32(len("func add(a, b) { return a"))
	out, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: end, EndUtf16: end, Replacement: " + b"}})
	if err != nil { t.Fatal(err) }
	want := "func add(a, b) { return a + b; }"
	if out != want { t.Fatalf("got %q want %q", out, want) }
}

func TestApplyTextEditsChinese(t *testing.T) {
	src := "func 加法(甲, 乙) { return 甲; }"
	// 把函数名 "加法" 改为 "求和"：中文每个 1 UTF-16 code unit
	out, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 5, EndUtf16: 7, Replacement: "求和"}})
	if err != nil { t.Fatal(err) }
	want := "func 求和(甲, 乙) { return 甲; }"
	if out != want { t.Fatalf("got %q want %q", out, want) }
}

func TestApplyTextEditsEmojiSurrogatePair(t *testing.T) {
	// 😀 = U+1F600，UTF-16 占 2 code unit，UTF-8 占 4 字节
	src := "a😀b"
	if got := Utf16Length(src); got != 4 { t.Fatalf("utf16 len = %d want 4", got) }
	// 在 emoji 之后（offset 3）插入 "X"
	out, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 3, EndUtf16: 3, Replacement: "X"}})
	if err != nil { t.Fatal(err) }
	if out != "a😀Xb" { t.Fatalf("got %q want %q", out, "a😀Xb") }
	// 替换整个 emoji（offset 1..3）
	out, err = ApplyTextEdits(src, []TextEdit{{StartUtf16: 1, EndUtf16: 3, Replacement: "❤"}})
	if err != nil { t.Fatal(err) }
	if out != "a❤b" { t.Fatalf("got %q want %q", out, "a❤b") }
	// 切分 surrogate pair（offset 2）必须被拒绝
	_, err = ApplyTextEdits(src, []TextEdit{{StartUtf16: 2, EndUtf16: 2, Replacement: "X"}})
	if err == nil { t.Fatal("splitting surrogate pair must be rejected") }
}

func TestApplyTextEditsMultipleAndUndo(t *testing.T) {
	src := "func add(a, b) { return a; }"
	// 两个不重叠编辑：改名 add->sum，插入表达式
	edits := []TextEdit{
		{StartUtf16: 5, EndUtf16: 8, Replacement: "sum"},
		{StartUtf16: uint32(len("func sum(a, b) { return a")), EndUtf16: uint32(len("func sum(a, b) { return a")), Replacement: " + b"},
	}
	out, err := ApplyTextEdits(src, edits)
	if err != nil { t.Fatal(err) }
	want := "func sum(a, b) { return a + b; }"
	if out != want { t.Fatalf("got %q want %q", out, want) }
	// 撤销：把想加的 " + b" 去掉，把 sum 改回 add（在当前文档上的偏移）
	undo := []TextEdit{
		{StartUtf16: uint32(len("func sum(a, b) { return a")), EndUtf16: uint32(len("func sum(a, b) { return a + b")), Replacement: ""},
		{StartUtf16: 5, EndUtf16: 8, Replacement: "add"},
	}
	back, err := ApplyTextEdits(out, undo)
	if err != nil { t.Fatal(err) }
	if back != src { t.Fatalf("undo got %q want %q", back, src) }
}

func TestApplyTextEditsRejects(t *testing.T) {
	src := "func add(a) { return a; }"
	// 越界
	if _, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 999, EndUtf16: 999, Replacement: "x"}}); err == nil {
		t.Fatal("out-of-range offset must be rejected")
	}
	// 重叠
	if _, err := ApplyTextEdits(src, []TextEdit{
		{StartUtf16: 0, EndUtf16: 5, Replacement: "x"},
		{StartUtf16: 3, EndUtf16: 8, Replacement: "y"},
	}); err == nil {
		t.Fatal("overlapping edits must be rejected")
	}
	// end < start
	if _, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 5, EndUtf16: 3, Replacement: "x"}}); err == nil {
		t.Fatal("end<start must be rejected")
	}
}

func TestUtf16LengthMatchesEncode(t *testing.T) {
	cases := []string{"", "abc", "加法", "😀", "a😀b", "func 加法(甲) { return 😀; }"}
	for _, s := range cases {
		want := len(utf16.Encode([]rune(s))) // code unit 数
		if got := Utf16Length(s); got != want {
			t.Fatalf("Utf16Length(%q)=%d want %d", s, got, want)
		}
	}
}

// ASCII fast path（buildLayout 不建全表）下仍须严格拒绝越界偏移。
func TestApplyTextEditsAsciiFastPathBounds(t *testing.T) {
	src := "abcdefghij" // 纯 ASCII，走 fast path
	if _, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 11, EndUtf16: 11, Replacement: "x"}}); err == nil {
		t.Fatal("ascii fast path must reject out-of-range offset")
	}
	// 合法边界仍正常工作
	out, err := ApplyTextEdits(src, []TextEdit{{StartUtf16: 2, EndUtf16: 4, Replacement: "XY"}})
	if err != nil { t.Fatal(err) }
	if out != "abXYefghij" { t.Fatalf("got %q", out) }
}

// ByteToUtf16 往返：ASCII fast path 与多字节路径都要正确。
func TestByteToUtf16RoundTrip(t *testing.T) {
	cases := []string{"plain ascii", "func 加法(甲)", "a😀b", "混合abc中文😀end"}
	for _, s := range cases {
		lay := buildLayout(s)
		// 每个 rune 起始字节都是合法边界，逐一测 byte→u16→byte 往返。
		for bo := 0; bo < len(s); {
			u16, err := ByteToUtf16(s, bo)
			if err != nil { t.Fatalf("ByteToUtf16(%q, %d): %v", s, bo, err) }
			back, err := lay.byteOffset(u16)
			if err != nil || back != bo {
				t.Fatalf("roundtrip %q byte=%d u16=%d back=%d err=%v", s, bo, u16, back, err)
			}
			_, size := decodeRuneAt(s, bo)
			bo += size
		}
		// 文件末尾（len）也是合法边界。
		u16, err := ByteToUtf16(s, len(s))
		if err != nil { t.Fatalf("ByteToUtf16(%q, len): %v", s, err) }
		if int(u16) != Utf16Length(s) { t.Fatalf("%q: len u16=%d want %d", s, u16, Utf16Length(s)) }
	}
}

// ── 基准：模拟 rename 写路径（大文档 + 多编辑） ──────────────────────────

func benchRenameDoc(nLines, editsPerLine int) (string, []TextEdit) {
	var b strings.Builder
	for i := 0; i < nLines; i++ {
		fmt.Fprintf(&b, "const v%04d = oldName; // line %04d\n", i, i)
	}
	src := b.String()
	edits := make([]TextEdit, 0, editsPerLine)
	// 每行编辑一个 oldName → newName（ASCII，offset = 字节偏移）。
	for i := 0; i < editsPerLine; i++ {
		line := (i * nLines) / editsPerLine // 均匀分布在文档中
		off := strings.Index(src[line*(len(src)/nLines):], "oldName") + line*(len(src)/nLines)
		edits = append(edits, TextEdit{StartUtf16: uint32(off), EndUtf16: uint32(off + len("oldName")), Replacement: "newName"})
	}
	return src, edits
}

var benchOut string

func BenchmarkApplyTextEditsSingle(b *testing.B) {
	src, edits := benchRenameDoc(2000, 1)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchOut, _ = ApplyTextEdits(src, edits)
	}
}

func BenchmarkApplyTextEditsMany(b *testing.B) {
	// 2000 行文档、1000 处 rename 编辑——rename 引用的典型规模。
	src, edits := benchRenameDoc(2000, 1000)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchOut, _ = ApplyTextEdits(src, edits)
	}
}
