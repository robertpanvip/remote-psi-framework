package semantic

import (
	"testing"

	"remote-psi/runtime-go/tree"
)

func buildTable(t *testing.T, src string, docID uint64) *Table {
	t.Helper()
	p := tree.Parse(src)
	tbl, err := Build(p, docID, 1)
	if err != nil {
		t.Fatal(err)
	}
	return tbl
}

func TestProjectResolveAcrossDocuments(t *testing.T) {
	// doc1 定义 add；doc2 的 return add 是引用。nodeId 基于结构路径，
	// 两个文档里的 "add" 节点会碰撞——必须靠 (documentId,nodeId) 区分。
	idx := NewProjectIndex()
	tbl1 := buildTable(t, "func add(a) { return a; }", 1)
	tbl2 := buildTable(t, "func caller() { return add; }", 2)
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)

	// doc2 里的 add 引用
	var refNode uint64
	for _, s := range tbl2.Symbols() {
		if s.Name == "add" && s.Kind == KindReference {
			refNode = s.NodeID
		}
	}
	if refNode == 0 {
		t.Fatal("doc2 add reference not found")
	}
	// 解析应命中 doc1 的定义（跨文档）
	td, tn, ok := idx.Resolve(2, refNode)
	if !ok || td != 1 {
		t.Fatalf("cross-doc resolve = (doc=%d,node=%d,ok=%v), want doc=1", td, tn, ok)
	}
	// doc1 的同名定义节点（nodeId 与 doc2 引用可能相同）不应被误判为引用
	if d, _, ok := idx.Resolve(1, refNode); ok {
		t.Fatalf("doc1 definition at %d must not resolve as reference (got doc %d)", refNode, d)
	}
}

func TestProjectFindUsagesAcrossDocuments(t *testing.T) {
	idx := NewProjectIndex()
	tbl1 := buildTable(t, "func add(a) { return a; }", 1)
	tbl2 := buildTable(t, "func c1() { return add; }", 2)
	tbl3 := buildTable(t, "func c2() { return add; }", 3)
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)
	idx.Put(3, tbl3)

	var defNode uint64
	for _, s := range tbl1.Symbols() {
		if s.Name == "add" && s.Kind == KindDefinition {
			defNode = s.NodeID
		}
	}
	usages := idx.FindUsages(1, defNode)
	if len(usages) != 2 {
		t.Fatalf("want 2 cross-doc usages, got %d: %v", len(usages), usages)
	}
	docs := map[uint64]bool{}
	for _, u := range usages {
		docs[u.DocumentID] = true
		if u.Kind != KindReference {
			t.Fatalf("usage kind = %d, want reference", u.Kind)
		}
	}
	if !docs[2] || !docs[3] {
		t.Fatalf("usages must span docs 2 and 3, got %v", docs)
	}
}

func TestProjectNodeIDCollisionIsolated(t *testing.T) {
	// 同一结构位置的两个文档产生相同 nodeId，但身份键不同。
	src := "func add(a) { return a; }"
	tbl1 := buildTable(t, src, 1)
	tbl2 := buildTable(t, src, 2)
	idx := NewProjectIndex()
	idx.Put(1, tbl1)
	idx.Put(2, tbl2)

	var n1, n2 uint64
	for _, s := range tbl1.Symbols() {
		if s.Name == "add" && s.Kind == KindDefinition {
			n1 = s.NodeID
		}
	}
	for _, s := range tbl2.Symbols() {
		if s.Name == "add" && s.Kind == KindDefinition {
			n2 = s.NodeID
		}
	}
	if n1 != n2 {
		t.Fatalf("expected nodeId collision for identical structure, got %d vs %d", n1, n2)
	}
	// 两个文档的同名定义都应出现在 Lookup 中（身份不同）
	defs := idx.Definitions("add")
	if len(defs) != 2 {
		t.Fatalf("want 2 defs across docs, got %d", len(defs))
	}
	seen := map[uint64]bool{}
	for _, d := range defs {
		if d.NodeID != n1 {
			t.Fatalf("def nodeId %d != expected %d", d.NodeID, n1)
		}
		if seen[d.DocumentID] {
			t.Fatalf("duplicate doc %d in defs", d.DocumentID)
		}
		seen[d.DocumentID] = true
	}
}

func TestProjectGenerationOnReplaceAndRemove(t *testing.T) {
	idx := NewProjectIndex()
	g0 := idx.Generation()
	idx.Put(1, buildTable(t, "func add(a) { return a; }", 1))
	g1 := idx.Generation()
	idx.Put(1, buildTable(t, "func add(a,b) { return a; }", 1)) // 换代
	g2 := idx.Generation()
	idx.Remove(1)
	g3 := idx.Generation()
	if !(g0 < g1 && g1 < g2 && g2 < g3) {
		t.Fatalf("generation must strictly increase: %d %d %d %d", g0, g1, g2, g3)
	}
	// 移除后查询为空
	if len(idx.Lookup("add")) != 0 {
		t.Fatal("lookup after remove must be empty")
	}
	// 重复移除不应再自增
	idx.Remove(1)
	if idx.Generation() != g3 {
		t.Fatal("repeat remove must not bump generation")
	}
}

func TestProjectSnapshotStableAndCarriesGeneration(t *testing.T) {
	idx := NewProjectIndex()
	idx.Put(2, buildTable(t, "func zeta() { return 1; }", 2))
	idx.Put(1, buildTable(t, "func alpha() { return 1; }", 1))
	s1 := idx.Snapshot()
	s2 := idx.Snapshot()
	if s1.Generation != idx.Generation() {
		t.Fatalf("snapshot generation %d != index %d", s1.Generation, idx.Generation())
	}
	if len(s1.Entries) != len(s2.Entries) {
		t.Fatal("snapshot not stable in size")
	}
	// 稳定排序：第一项应属于 doc 1
	if len(s1.Entries) == 0 || s1.Entries[0].DocumentID != 1 {
		t.Fatalf("snapshot must be sorted by documentId, got %v", s1.Entries)
	}
}
