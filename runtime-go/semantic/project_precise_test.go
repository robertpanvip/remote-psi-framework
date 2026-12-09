package semantic

import (
	"testing"

	"remote-psi/runtime-go/tree"
)

// findSymbolNode 找指定文档符号表里第一个 name+kind 匹配的 nodeId。
func findSymbolNode(tbl *Table, name string, kind int) uint64 {
	for _, s := range tbl.Symbols() {
		if s.Name == name && s.Kind == kind {
			return s.NodeID
		}
	}
	return 0
}

// TestProjectResolvePrefersLocalExactEdge 是本轮核心回归：
// 一个引用的名字恰好与另一个文档的定义同名，但本文档已把它精确绑定到本函数参数，
// Resolve 必须返回本文档精确边，绝不被跨文档同名定义覆盖。
func TestProjectResolvePrefersLocalExactEdge(t *testing.T) {
	idx := NewProjectIndex()
	// doc1: 函数 foo 有参数 add，return add 在本文档内精确绑定到参数 add。
	tbl1 := buildTable(t, "func foo(add) { return add; }", 1)
	// doc2: 顶层函数 add（定义）在另一个文档。
	tbl2 := buildTable(t, "func add(x) { return x; }", 2)
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)

	localRef := findSymbolNode(tbl1, "add", KindReference)
	localParam := findSymbolNode(tbl1, "add", KindDefinition)
	if localRef == 0 || localParam == 0 {
		t.Fatal("doc1 local add ref/param not found")
	}
	// 确认本文档确实有精确边。
	if got := tbl1.Resolve(localRef); got != localParam {
		t.Fatalf("precondition: local exact edge %d != param %d", got, localParam)
	}

	// 跨文档 Resolve：必须命中 doc1 的参数，不是 doc2 的同名函数。
	doc, node, ok := idx.Resolve(1, localRef)
	if !ok {
		t.Fatal("resolve should succeed")
	}
	if doc != 1 || node != localParam {
		t.Fatalf("resolve = (doc=%d,node=%d), want local (doc=1,node=%d) — must NOT fall back to cross-doc same-name", doc, node, localParam)
	}
}

// TestProjectFindUsagesExcludesExactBoundElsewhere 验证 FindUsages 不串入
// 已精确绑定到别的定义的同名引用。
func TestProjectFindUsagesExcludesExactBoundElsewhere(t *testing.T) {
	idx := NewProjectIndex()
	// doc1: 定义函数 target。
	tbl1 := buildTable(t, "func target(x) { return x; }", 1)
	// doc2: 函数 wrapper 有参数 target，return target 在本文档内精确绑定到参数 target，
	// 不应被算作 doc1 函数 target 的 usage。
	tbl2 := buildTable(t, "func wrapper(target) { return target; }", 2)
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)

	def1 := findSymbolNode(tbl1, "target", KindDefinition)
	usages := idx.FindUsages(1, def1)
	for _, u := range usages {
		if u.DocumentID == 2 {
			t.Fatalf("doc2's return target is locally bound to its param, must NOT be a usage of doc1's function; got %+v", u)
		}
	}
}

// TestProjectUnresolvedStillFallsBackByName 确认本文档未解析的引用仍按名字跨文档兜底
// （保护原有跨文档能力，不因精确优先而失效）。
func TestProjectUnresolvedStillFallsBackByName(t *testing.T) {
	idx := NewProjectIndex()
	tbl1 := buildTable(t, "func add(a) { return a; }", 1)
	tbl2 := buildTable(t, "func caller() { return add; }", 2)
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)

	// doc2 的 return add 在本文档未解析（函数名是 caller，无参数 add）。
	ref := findSymbolNode(tbl2, "add", KindReference)
	if ref == 0 || tbl2.Resolve(ref) != 0 {
		t.Fatal("precondition: doc2 add ref must be unresolved locally")
	}
	doc, node, ok := idx.Resolve(2, ref)
	if !ok || doc != 1 {
		t.Fatalf("unresolved ref should fall back to cross-doc def, got (doc=%d,node=%d,ok=%v)", doc, node, ok)
	}
	def1 := findSymbolNode(tbl1, "add", KindDefinition)
	if node != def1 {
		t.Fatalf("fallback node %d != doc1 def %d", node, def1)
	}
}

// TestProjectTreeParseStillParity 保证改造未影响 parser/nodeId（防线测试）。
func TestProjectTreeParseStillParity(t *testing.T) {
	p := tree.Parse("func foo(a) { return a; } func bar(a) { return a; }")
	tbl, err := Build(p, 9, 1)
	if err != nil {
		t.Fatal(err)
	}
	params := nodesByNameOrdered(p, "a", tree.TypeParam)
	refs := nodesByNameOrdered(p, "a", tree.TypeIdentifier)
	if len(params) != 2 || len(refs) != 2 {
		t.Fatalf("parser parity broken: params=%d refs=%d", len(params), len(refs))
	}
	if tbl.Resolve(refs[0]) != params[0] || tbl.Resolve(refs[1]) != params[1] {
		t.Fatal("scoped binding regressed under project index")
	}
}
