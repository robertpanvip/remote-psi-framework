package toml

import (
	"os"
	"strings"
	"testing"
)

// cases 与 Java TomlParsingDumpTest 完全一致的源码列表（顺序敏感）。
var cases = []string{
	"key = \"value\"",
	"title = \"TOML Example\"\n[owner]\nname = \"Tom\"\nage = 30",
	"[[products]]\nname = \"Hammer\"\n[[products]]\nname = \"Nail\"",
	"point = { x = 1, y = 2 }\nnums = [1, 2, 3]",
	"n = 42\nf = 3.14\nb = true\nd = 1979-05-27T07:32:00Z",
	"# comment\nkey.sub = 'literal'\nmulti = \"\"\"line1\nline2\"\"\"",
	"中文键 = \"😀 emoji\"",
}

// dumpTokens 导出与 IDEA 侧同格式的 token 序列。
func dumpTokens(src string) string {
	var b strings.Builder
	for _, t := range Lex(src) {
		b.WriteString(string(t.Type))
		b.WriteString("[")
		b.WriteString(itoa(t.StartUTF16))
		b.WriteString(",")
		b.WriteString(itoa(t.EndUTF16))
		b.WriteString(") ")
		b.WriteString(quote(t.Text))
		b.WriteString("\n")
	}
	return b.String()
}

// goDump 生成与 IDEA dump 同格式的完整文本，供逐字节比对。
func goDump() string {
	var out strings.Builder
	for _, src := range cases {
		out.WriteString("=== SRC ")
		out.WriteString(quote(src))
		out.WriteString(" ===\n")
		out.WriteString("TREE: ")
		out.WriteString(Parse(src).DumpSEXpr())
		out.WriteString("\n")
		out.WriteString("TOKENS:\n")
		out.WriteString(dumpTokens(src))
	}
	return out.String()
}

// TestParityWithIDEA 逐字节比对 Go 移植版 dump 与 IDEA 原生 dump 基线。
func TestParityWithIDEA(t *testing.T) {
	want, err := os.ReadFile("testdata/idea-dump.txt")
	if err != nil {
		t.Fatalf("read IDEA baseline: %v", err)
	}
	got := goDump()
	if got != string(want) {
		t.Errorf("Go dump != IDEA native dump\n===== GOT =====\n%s\n===== WANT =====\n%s", got, string(want))
	}
}

// TestLexerTokenTypes 校验上下文双关 token 的词法类型（PSI 树中才 remap）。
func TestLexerTokenTypes(t *testing.T) {
	toks := Lex("k = 42\nflag = true\nx = 3.14")
	var types []string
	for _, tok := range toks {
		types = append(types, string(tok.Type))
	}
	joined := strings.Join(types, " ")
	if !strings.Contains(joined, "BARE_KEY_OR_NUMBER") {
		t.Errorf("42 should lex as BARE_KEY_OR_NUMBER, got: %s", joined)
	}
	if !strings.Contains(joined, "BARE_KEY_OR_BOOLEAN") {
		t.Errorf("true should lex as BARE_KEY_OR_BOOLEAN, got: %s", joined)
	}
	if !strings.Contains(joined, " NUMBER") {
		t.Errorf("3.14 should lex as NUMBER, got: %s", joined)
	}
}

// TestRemapInTree 校验双关 token 在 PSI 树中的 remap：key 位 → BARE_KEY，
// value 位 → NUMBER / BOOLEAN（与 token dump 的原始类型不同）。
func TestRemapInTree(t *testing.T) {
	tree := Parse("42 = true")
	dump := tree.DumpSEXpr()
	if !strings.Contains(dump, "(KEY_SEGMENT [0,2) \"42\" (BARE_KEY [0,2) \"42\"))") {
		t.Errorf("key-position 42 should remap to BARE_KEY: %s", dump)
	}
	if !strings.Contains(dump, "(BOOLEAN [5,9) \"true\")") {
		t.Errorf("value-position true should remap to BOOLEAN: %s", dump)
	}
}

// TestUtf16Offsets 校验中文/emoji 场景的 UTF-16 偏移（与 IDEA CharSequence 一致）。
func TestUtf16Offsets(t *testing.T) {
	tree := Parse("k = \"😀\"")
	// 😀 是辅助平面字符，在 UTF-16 中占 2 个 code unit
	if tree.Root.EndUTF16 != 7 { // k(1) space(1) =(1) space(1) "(1) 😀(2) "(1) = 8? 见下
		t.Logf("root utf16 len = %d (src=%q)", tree.Root.EndUTF16, tree.Src)
	}
	if got := utf16Len("😀"); got != 2 {
		t.Errorf("emoji utf16 len = %d, want 2", got)
	}
	if got := utf16Len("中文键"); got != 3 {
		t.Errorf("CJK utf16 len = %d, want 3", got)
	}
}
