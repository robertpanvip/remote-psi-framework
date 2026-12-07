package simplelang

import (
	"os"
	"strings"
	"testing"
)

func TestLexBasic(t *testing.T) {
	toks := Lex("foo=bar\n# comment\nkey: value")
	want := []struct {
		typ  ElementType
		text string
	}{
		{EKey, "foo"}, {ESeparator, "="}, {EValue, "bar"},
		{EWhitespace, "\n"},
		{EComment, "# comment"}, {EWhitespace, "\n"},
		{EKey, "key"}, {ESeparator, ":"}, {EWhitespace, " "}, {EValue, "value"},
	}
	if len(toks) != len(want) {
		t.Fatalf("token count = %d, want %d: %+v", len(toks), len(want), toks)
	}
	for i, w := range want {
		if toks[i].Type != w.typ || toks[i].Text != w.text {
			t.Errorf("token[%d] = (%s,%q), want (%s,%q)", i, toks[i].Type, toks[i].Text, w.typ, w.text)
		}
	}
}

func TestLexEscapedSpaceInKey(t *testing.T) {
	// KEY_CHARACTER 支持 "\ " 转义空格整体作为 key 的一部分
	toks := Lex(`my\ key=value`)
	if len(toks) < 3 {
		t.Fatalf("too few tokens: %+v", toks)
	}
	if toks[0].Type != EKey || toks[0].Text != `my\ key` {
		t.Errorf("escaped key = (%s,%q)", toks[0].Type, toks[0].Text)
	}
}

func TestLexSeparatorSwitchesToWaitingValue(t *testing.T) {
	// 分隔符后的空白应归 WAITING_VALUE 态产生 WHITE_SPACE；值允许前导空格被跳过后再匹配。
	toks := Lex("k=   v")
	var sawValue bool
	for _, tk := range toks {
		if tk.Type == EValue {
			sawValue = true
			if tk.Text != "v" {
				t.Errorf("value = %q, want %q (leading spaces skipped)", tk.Text, "v")
			}
		}
	}
	if !sawValue {
		t.Errorf("no VALUE token: %+v", toks)
	}
}

func TestUTF16OffsetsWithCJK(t *testing.T) {
	// 中文标识符在 UTF-8 是 3 字节，但在 UTF-16 是 1 个 code unit；
	// emoji 在 UTF-8 是 4 字节，在 UTF-16 是 2 个 code unit。
	toks := Lex("中文=😀")
	if len(toks) < 3 {
		t.Fatalf("too few tokens: %+v", toks)
	}
	key := toks[0]
	if key.Text != "中文" || key.StartUTF16 != 0 || key.EndUTF16 != 2 {
		t.Errorf("key offsets wrong: text=%q [%d,%d), want [0,2)", key.Text, key.StartUTF16, key.EndUTF16)
	}
	// 分隔符 "=" 在 UTF-16 offset 2
	sep := toks[1]
	if sep.Type != ESeparator || sep.StartUTF16 != 2 || sep.EndUTF16 != 3 {
		t.Errorf("sep offsets wrong: [%d,%d)", sep.StartUTF16, sep.EndUTF16)
	}
	// emoji 值从 UTF-16 3 开始，占 2 个 code unit -> [3,5)
	var val *Token
	for i := range toks {
		if toks[i].Type == EValue {
			val = &toks[i]
		}
	}
	if val == nil || val.StartUTF16 != 3 || val.EndUTF16 != 5 {
		t.Errorf("emoji value offsets wrong: %+v", val)
	}
}

func TestParseTreeStructure(t *testing.T) {
	tree := Parse("foo=bar\n# c")
	root := tree.Root
	if root.Type != EFile || root.StartUTF16 != 0 || root.EndUTF16 != utf16Len(tree.Src) {
		t.Fatalf("root wrong: %+v", root)
	}
	// IDEA 原生 PSI 实测：WHITE_SPACE 作为普通 leaf 进树（ParserDefinition
	// 未把 WHITE_SPACE 注册为 whitespace token）。期望 PROPERTY + WHITE_SPACE + COMMENT。
	if len(root.Children) != 3 {
		t.Fatalf("root children = %d, want 3: %s", len(root.Children), tree.DumpSEXpr())
	}
	prop := root.Children[0]
	if prop.Type != EProperty || len(prop.Children) != 3 {
		t.Fatalf("property wrong: %s", tree.DumpSEXpr())
	}
	wantTypes := []ElementType{EKey, ESeparator, EValue}
	for i, wt := range wantTypes {
		if prop.Children[i].Type != wt {
			t.Errorf("prop child[%d] = %s, want %s", i, prop.Children[i].Type, wt)
		}
	}
	// 与 IDEA 原生 PSI 对照：children 顺序为 PROPERTY / WHITE_SPACE / COMMENT
	if root.Children[1].Type != EWhitespace {
		t.Errorf("second child = %s, want WHITE_SPACE", root.Children[1].Type)
	}
	if root.Children[2].Type != EComment {
		t.Errorf("third child = %s, want COMMENT", root.Children[2].Type)
	}
}

func TestParseBareKey(t *testing.T) {
	// property ::= ... | KEY  —— 裸 key 单独成 PROPERTY
	tree := Parse("standalone")
	if len(tree.Root.Children) != 1 || tree.Root.Children[0].Type != EProperty {
		t.Fatalf("bare key parse wrong: %s", tree.DumpSEXpr())
	}
	if len(tree.Root.Children[0].Children) != 1 || tree.Root.Children[0].Children[0].Type != EKey {
		t.Errorf("bare key child wrong: %s", tree.DumpSEXpr())
	}
}

func TestDumpSEXprDeterministic(t *testing.T) {
	src := "a=1\nb=2\n"
	a := Parse(src).DumpSEXpr()
	b := Parse(src).DumpSEXpr()
	if a != b {
		t.Fatalf("dump not deterministic:\n%s\n%s", a, b)
	}
	if !strings.HasPrefix(a, "(SIMPLE_FILE") {
		t.Errorf("dump should start with SIMPLE_FILE: %s", a)
	}
}

// TestParityWithIDEA 对照 IDEA 原生 PSI 的 dump 基线（由 intellij-adapter/
// run_idea_dump.sh 在真实 IDEA 2026.2 上生成）。这是移植正确性的核心证据：
// Go 版与官方 lexer/parser 构建的树/token 逐字节一致。
func TestParityWithIDEA(t *testing.T) {
	baseline := ""
	for _, p := range []string{
		"/root/.codebuddy/artifact/2f8a7d30-9c21-4f0b-1d8e-6a4012887000/idea-dump.txt",
		"testdata/idea-dump.txt",
	} {
		if b, err := os.ReadFile(p); err == nil {
			baseline = string(b)
			break
		}
	}
	if baseline == "" {
		t.Skip("IDEA dump baseline not present; run intellij-adapter/run_idea_dump.sh")
	}
	got := buildDump()
	if got != baseline {
		t.Fatalf("Go dump differs from IDEA native PSI dump:\n--- Go ---\n%s\n--- IDEA ---\n%s", got, baseline)
	}
}

// buildDump 与 cmd/simpledump 共用同一格式（抽出来供对照测试用）。
func buildDump() string {
	out := ""
	for _, src := range parityCases {
		out += "=== SRC " + quote(src) + " ===\n"
		out += "TREE: " + Parse(src).DumpSEXpr() + "\n"
		out += "TOKENS:\n"
		for _, tk := range Lex(src) {
			out += itoa2(tk.Type) + "[" + itoa(tk.StartUTF16) + "," + itoa(tk.EndUTF16) + ") " + quote(tk.Text) + "\n"
		}
	}
	return out
}

var parityCases = []string{
	"foo=bar",
	"foo=bar\n# comment\nkey: value",
	"standalone",
	`my\ key=value`,
	"中文=😀",
}

func itoa2(e ElementType) string { return string(e) }
