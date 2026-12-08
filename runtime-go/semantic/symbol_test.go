package semantic

import (
	"strings"
	"testing"
	"unicode/utf16"

	"remote-psi/runtime-go/document"
	"remote-psi/runtime-go/tree"
)

func findNodeByName(p *tree.ParseResult, name string, typeID uint32) uint64 {
	for _, n := range p.Nodes {
		if n.Name == name && n.TypeID == typeID {
			return n.NodeID
		}
	}
	return 0
}

func TestResolveReference(t *testing.T) {
	src := "func add(a, b) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	refID := findNodeByName(p, "a", tree.TypeIdentifier)
	paramID := findNodeByName(p, "a", tree.TypeParam)
	if refID == 0 || paramID == 0 { t.Fatal("ref/param node not found") }

	got := tbl.Resolve(refID)
	if got != paramID {
		t.Fatalf("resolve ref %d = %d, want param %d", refID, got, paramID)
	}
	// 未定义名称解析为 0
	unknown := findNodeByName(p, "b", tree.TypeIdentifier)
	if unknown != 0 { t.Fatal("no identifier 'b' expected in return") }
}

func TestFindUsages(t *testing.T) {
	src := "func add(a, b) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	paramA := findNodeByName(p, "a", tree.TypeParam)
	usages := tbl.FindUsages(paramA)
	if len(usages) != 1 {
		t.Fatalf("expected 1 usage of param a, got %d: %v", len(usages), usages)
	}
	refA := findNodeByName(p, "a", tree.TypeIdentifier)
	if usages[0] != refA {
		t.Fatalf("usage %d != ref %d", usages[0], refA)
	}
}

func TestRenameFunctionProducesPreciseTextEdits(t *testing.T) {
	src := "func add(a, b) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	fnID := findNodeByName(p, "add", tree.TypeFunction)
	edits, err := tbl.Rename(fnID, "sum")
	if err != nil { t.Fatal(err) }
	// 函数定义 1 处（名称精确范围，非整个函数体）
	if len(edits) != 1 { t.Fatalf("expected 1 edit for function rename, got %d", len(edits)) }
	// 把 UTF-16 区间转回源码验证只覆盖 "add"
	sub := utf16Slice(src, edits[0].StartUtf16, edits[0].EndUtf16)
	if sub != "add" { t.Fatalf("function rename edit covers %q, want \"add\"", sub) }
	// 应用编辑后结果正确
	out := applyEdits(t, src, edits)
	want := "func sum(a, b) { return a; }"
	if out != want { t.Fatalf("rename result %q want %q", out, want) }
}

func TestRenameParameter(t *testing.T) {
	src := "func add(a, b) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	paramA := findNodeByName(p, "a", tree.TypeParam)
	edits, err := tbl.Rename(paramA, "x")
	if err != nil { t.Fatal(err) }
	// 定义 1 处 + 引用 1 处
	if len(edits) != 2 { t.Fatalf("expected 2 edits, got %d: %v", len(edits), edits) }
	out := applyEdits(t, src, edits)
	want := "func add(x, b) { return x; }"
	if out != want { t.Fatalf("rename result %q want %q", out, want) }
}

func TestResolveAndRenameChinese(t *testing.T) {
	src := "func 加法(甲, 乙) { return 甲; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	refID := findNodeByName(p, "甲", tree.TypeIdentifier)
	paramID := findNodeByName(p, "甲", tree.TypeParam)
	if tbl.Resolve(refID) != paramID { t.Fatal("chinese resolve failed") }

	edits, err := tbl.Rename(findNodeByName(p, "加法", tree.TypeFunction), "求和")
	if err != nil { t.Fatal(err) }
	out := applyEdits(t, src, edits)
	want := "func 求和(甲, 乙) { return 甲; }"
	if out != want { t.Fatalf("chinese rename %q want %q", out, want) }
}

// utf16Slice 按 UTF-16 code unit 区间取子串（测试辅助）。
func utf16Slice(src string, start, end uint32) string {
	u := []uint16{}
	for _, r := range src {
		if r > 0xFFFF {
			u = append(u, 0xD800+uint16((r-0x10000)>>10), 0xDC00+uint16((r-0x10000)&0x3FF))
		} else {
			u = append(u, uint16(r))
		}
	}
	return string(utf16.Decode(u[start:end]))
}

func applyEdits(t *testing.T, src string, edits []TextEdit) string {
	t.Helper()
	des := make([]document.TextEdit, 0, len(edits))
	for _, e := range edits {
		des = append(des, document.TextEdit{StartUtf16: e.StartUtf16, EndUtf16: e.EndUtf16, Replacement: e.Replacement})
	}
	out, err := document.ApplyTextEdits(src, des)
	if err != nil { t.Fatal(err) }
	return out
}

func TestSemanticTokensRolesAndRanges(t *testing.T) {
	src := "func add(a, b) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }

	tokens := tbl.SemanticTokens()
	// 符号：函数 add、参数 a、参数 b、引用 a（return 后）= 4 个
	if len(tokens) != 4 {
		t.Fatalf("expected 4 semantic tokens, got %d: %+v", len(tokens), tokens)
	}
	byName := map[string]SemanticToken{}
	for _, tk := range tokens { byName[tk.Name] = tk }

	fn := byName["add"]
	if fn.Role != RoleFunction { t.Fatalf("add role = %d, want RoleFunction", fn.Role) }
	if utf16Slice(src, fn.StartUtf16, fn.EndUtf16) != "add" {
		t.Fatalf("function token range = %q", utf16Slice(src, fn.StartUtf16, fn.EndUtf16))
	}
	// 参数 a 与引用 a 同名：应产生两个 token，一个 PARAMETER 一个 VARIABLE。
	var paramA, refA *SemanticToken
	for i := range tokens {
		if tokens[i].Name != "a" { continue }
		if tokens[i].Role == RoleParameter { paramA = &tokens[i] }
		if tokens[i].Role == RoleVariable { refA = &tokens[i] }
	}
	if paramA == nil || refA == nil {
		t.Fatalf("expected both PARAMETER and VARIABLE token for 'a', got %+v", tokens)
	}
	if refA.StartUtf16 <= paramA.StartUtf16 {
		t.Fatal("variable 'a' should be after parameter 'a' in source")
	}
}

func TestSemanticTokensChinese(t *testing.T) {
	src := "func 加法(甲) { return 甲; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil { t.Fatal(err) }
	tokens := tbl.SemanticTokens()
	if len(tokens) != 3 {
		t.Fatalf("expected 3 tokens (fn/param/ref), got %d: %+v", len(tokens), tokens)
	}
	for _, tk := range tokens {
		want := map[int]string{RoleFunction: "加法", RoleParameter: "甲", RoleVariable: "甲"}[tk.Role]
		got := utf16Slice(src, tk.StartUtf16, tk.EndUtf16)
		if got != want { t.Fatalf("role %d text %q want %q", tk.Role, got, want) }
	}
}

func TestNoSpuriousEdits(t *testing.T) {
	src := "func add(a) { return a; }"
	p := tree.Parse(src)
	tbl, _ := Build(p, 1, 1)
	// 重命名一个不存在的定义应报错
	if _, err := tbl.Rename(999999, "x"); err == nil || !strings.Contains(err.Error(), "not found") {
		t.Fatalf("expected not found error, got %v", err)
	}
}
