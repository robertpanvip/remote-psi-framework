package simplelang

// Go 侧语义层对拍测试：语义规则与 Kotlin SemanticEcosystemTest 完全一致，
// 用同一份源码 foo=bar / bar=foo / baz=qux 逐项复刻断言。
//   - VALUE bar → PROPERTY bar；VALUE foo → PROPERTY foo；VALUE qux → 未解析(null)
//   - FindUsages(bar) = 1；rename(foo→alpha) 影响 1 处 VALUE
//   - 语义高亮 tokens：PROPERTY KEY + VALUE 都有区间与角色

import (
	"strings"
	"testing"

	"remote-psi/runtime-go/semantic"
)

const ecoSrc = "foo=bar\nbar=foo\nbaz=qux\n"

// ecoFixture 构建符号表 + 按名字取节点 id 的辅助。
type ecoFixture struct {
	tbl *semantic.Table
	// defID: KEY 文本 → 定义(PROPERTY) nodeId
	defID map[string]uint64
	// refID: VALUE 文本 → 引用 nodeId
	refID map[string]uint64
}

func newEcoFixture(t *testing.T) *ecoFixture {
	t.Helper()
	tbl, err := BuildSymbols(ecoSrc, 5001, 3)
	if err != nil {
		t.Fatal(err)
	}
	f := &ecoFixture{tbl: tbl, defID: map[string]uint64{}, refID: map[string]uint64{}}
	for _, s := range tbl.Symbols() {
		if s.Kind == semantic.KindDefinition {
			f.defID[s.Name] = s.NodeID
		} else {
			f.refID[s.Name] = s.NodeID
		}
	}
	return f
}

// 1. 跳转（PsiReference.resolve）：VALUE → 同名 PROPERTY；qux 未解析。
func TestSemanticResolve(t *testing.T) {
	f := newEcoFixture(t)
	for _, name := range []string{"bar", "foo"} {
		rid, ok := f.refID[name]
		if !ok {
			t.Fatalf("VALUE %s not found", name)
		}
		got := f.tbl.Resolve(rid)
		want, ok := f.defID[name]
		if !ok {
			t.Fatalf("PROPERTY %s not found", name)
		}
		if got != want {
			t.Fatalf("resolve VALUE %s = %d, want PROPERTY %s nodeId %d", name, got, name, want)
		}
	}
	// qux 无同名 PROPERTY → 未解析（边不存在，Resolve 返回 0）
	if qid, ok := f.refID["qux"]; ok {
		if got := f.tbl.Resolve(qid); got != 0 {
			t.Fatalf("resolve VALUE qux = %d, want 0 (unresolved)", got)
		}
	} else {
		t.Fatal("VALUE qux not found")
	}
}

// 2. 引用关系（FindUsages）：PROPERTY bar 的引用恰好 1 个，且是 VALUE bar。
func TestSemanticFindUsages(t *testing.T) {
	f := newEcoFixture(t)
	barDef := f.defID["bar"]
	refs := f.tbl.FindUsages(barDef)
	if len(refs) != 1 {
		t.Fatalf("findUsages(bar) = %v, want 1 ref", refs)
	}
	if refs[0] != f.refID["bar"] {
		t.Fatalf("findUsages(bar) = [%d], want VALUE bar nodeId %d", refs[0], f.refID["bar"])
	}
	// 未解析的 qux 不出现在任何 def 的引用列表里。
	for name, defID := range f.defID {
		for _, rid := range f.tbl.FindUsages(defID) {
			if rid == f.refID["qux"] {
				t.Fatalf("unresolved VALUE qux appears in findUsages(%s)", name)
			}
		}
	}
}

// 3. 语义高亮（SemanticTokens）：PROPERTY KEY 与 VALUE 都有区间与角色。
func TestSemanticTokens(t *testing.T) {
	f := newEcoFixture(t)
	tokens := f.tbl.SemanticTokens()
	// 3 个 PROPERTY(KEY) + 3 个 VALUE = 6 个符号
	if len(tokens) != 6 {
		t.Fatalf("semantic tokens = %d, want 6", len(tokens))
	}
	var defs, refs int
	for _, tok := range tokens {
		if tok.StartUtf16 >= tok.EndUtf16 {
			t.Fatalf("token %q has empty range [%d,%d)", tok.Name, tok.StartUtf16, tok.EndUtf16)
		}
		switch tok.Role {
		case semantic.RoleParameter:
			defs++
		case semantic.RoleVariable:
			refs++
		default:
			t.Fatalf("token %q has unexpected role %d", tok.Name, tok.Role)
		}
	}
	if defs != 3 || refs != 3 {
		t.Fatalf("roles: defs=%d refs=%d, want 3/3", defs, refs)
	}
}

// 4. Rename（PROPERTY foo → alpha，连同所有 VALUE 引用）：影响 1 处。
func TestSemanticRename(t *testing.T) {
	f := newEcoFixture(t)
	edits, err := f.tbl.Rename(f.defID["foo"], "alpha")
	if err != nil {
		t.Fatal(err)
	}
	// 1 个定义(KEY foo) + 1 个引用(VALUE foo) = 2 个 edit
	if len(edits) != 2 {
		t.Fatalf("rename edits = %d, want 2", len(edits))
	}
	for _, e := range edits {
		if e.Replacement != "alpha" {
			t.Fatalf("rename replacement = %q, want alpha", e.Replacement)
		}
	}
}

// 5. nodeId 与 Snapshot 同源：语义表的定义/引用 nodeId 必须能在快照对象树里找到。
func TestSymbolsBindToLocalTree(t *testing.T) {
	f := newEcoFixture(t)
	data, err := BuildSnapshotBytes(ecoSrc, 5001, 1, 3)
	if err != nil {
		t.Fatal(err)
	}
	view, err := semantic.NewLocalTreeView(data)
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range f.tbl.Symbols() {
		if !view.Contains(s.NodeID) {
			t.Fatalf("symbol %q (nodeId=%d) not in snapshot tree", s.Name, s.NodeID)
		}
	}
	view.BindSymbols(f.tbl)
	if !view.HasSymbols() {
		t.Fatal("BindSymbols failed")
	}
	// 绑定后语义 op 走本地：用 view 的公开查询验证 resolve 命中同一定义。
	rid := f.refID["bar"]
	got := view.Node(rid).ReferenceID()
	if got != f.defID["bar"] {
		t.Fatalf("view resolve VALUE bar = %d, want %d", got, f.defID["bar"])
	}
}

// 辅助：确认源码形状（防止 fixture 被意外改动导致断言失真）。
func TestEcoSourceShape(t *testing.T) {
	if n := len(strings.Split(strings.TrimRight(ecoSrc, "\n"), "\n")); n != 3 {
		t.Fatalf("eco source has %d lines, want 3", n)
	}
}
