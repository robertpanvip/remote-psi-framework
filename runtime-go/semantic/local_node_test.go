package semantic

import (
	"testing"
)

// TestLocalNodeObjectTree 验证语言服务可直接操作 *LocalNode 对象树：
// 结构指针（parent/children/sibling）与对象级导航方法与 byId 门面结果一致。
// 这是"Go 侧维护一棵对象树"的核心语义保障。
func TestLocalNodeObjectTree(t *testing.T) {
	_, view, ids := richSnapshot(t)
	rootID := ids["root"]
	A, A1 := ids["A"], ids["A1"]
	B, B1 := ids["B"], ids["B1"]
	C := ids["C"]

	root := view.Root()
	if root == nil || root.ID() != rootID {
		t.Fatalf("root object mismatch: %v want %d", root, rootID)
	}

	// View.Node(id) 与门面 Contains 一致；不存在返回 nil。
	if view.Node(ByIdNull) != nil {
		t.Fatal("Node(NULL) should be nil")
	}
	if n := view.Node(A); n == nil || n.ID() != A {
		t.Fatalf("Node(A) mismatch: %v", n)
	}

	// 父指针：A1.Parent() == A，且等价于门面 Parent(A1)。
	aNode := view.Node(A1)
	if p := aNode.Parent(); p == nil || p.ID() != A || p.ID() != view.Parent(A1) {
		t.Fatalf("A1.Parent=%v facade=%d want %d", p, view.Parent(A1), A)
	}

	// 子指针：root.Children() 顺序与门面 Children(root) 一致。
	facadeKids := view.Children(rootID)
	objKids := root.Children()
	if len(objKids) != len(facadeKids) {
		t.Fatalf("children len obj=%d facade=%d", len(objKids), len(facadeKids))
	}
	for i, c := range objKids {
		if c.ID() != facadeKids[i] {
			t.Fatalf("children[%d] obj=%d facade=%d", i, c.ID(), facadeKids[i])
		}
		if c.Parent() != root {
			t.Fatalf("child[%d].Parent is not root (pointer identity)", i)
		}
	}

	// firstChild/lastChild 指针。
	if fc := root.FirstChild(); fc == nil || fc.ID() != A {
		t.Fatalf("root.FirstChild=%v want A", fc)
	}
	if lc := root.LastChild(); lc == nil || lc.ID() != C {
		t.Fatalf("root.LastChild=%v want C", lc)
	}

	// sibling 指针链：A.next=B, B.next=C, C.prev=B。
	if ns := view.Node(A).NextSibling(); ns == nil || ns.ID() != B {
		t.Fatalf("A.NextSibling=%v want B", ns)
	}
	if ps := view.Node(C).PrevSibling(); ps == nil || ps.ID() != B {
		t.Fatalf("C.PrevSibling=%v want B", ps)
	}

	// 对象级祖先/深度/LCA 与门面一致。
	if !view.Node(A).IsAncestorOf(view.Node(A1), true) {
		t.Fatal("A should be strict ancestor of A1")
	}
	if view.Node(A).IsAncestorOf(view.Node(A), true) {
		t.Fatal("strict ancestor must exclude self")
	}
	if d := view.Node(B1).DepthFrom(root); d != 2 {
		t.Fatalf("B1.DepthFrom(root)=%d want 2", d)
	}
	if lca := view.Node(A1).CommonAncestorWith(view.Node(B1)); lca == nil || lca.ID() != rootID {
		t.Fatalf("LCA(A1,B1)=%v want root", lca)
	}

	// DeepestFirst/Last：前序下钻 root→A→A1（A1 为叶子），并与门面一致。
	if got := root.DeepestFirst().ID(); got != A1 || got != view.Node(A1).ID() {
		t.Fatalf("root.DeepestFirst=%d want A1=%d", got, A1)
	}

	// IsLeaf / ChildCount。
	if !view.Node(A1).IsLeaf() || view.Node(A1).ChildCount() != 0 {
		t.Fatal("A1 should be leaf")
	}
	if view.Node(A).IsLeaf() || view.Node(A).ChildCount() != 2 {
		t.Fatal("A should have 2 children")
	}

	// 标量访问器与门面一致。
	if view.Node(A).TypeID() != view.ElementType(A) {
		t.Fatal("TypeID mismatch")
	}
	s, e := view.Node(A).TextRange()
	fs, fe := view.TextRange(A)
	if s != fs || e != fe {
		t.Fatalf("TextRange obj=(%d,%d) facade=(%d,%d)", s, e, fs, fe)
	}
	if view.Node(A).TextLength() != int64(e-s) {
		t.Fatal("TextLength mismatch")
	}
}

// TestLocalNodeNilSafety 验证所有访问器对 nil receiver 安全，
// 支撑 node.Parent().Parent() 这类链式调用不 panic。
func TestLocalNodeNilSafety(t *testing.T) {
	var n *LocalNode
	if n.Parent() != nil || n.FirstChild() != nil || n.LastChild() != nil ||
		n.NextSibling() != nil || n.PrevSibling() != nil || n.Children() != nil {
		t.Fatal("nil structural accessors must return nil")
	}
	if n.ID() != ByIdNull || n.TypeID() != 0 || n.TextLength() != -1 {
		t.Fatal("nil scalar accessors must return zero/null sentinels")
	}
	if n.IsLeaf() != true || n.ChildCount() != 0 || n.Text() != "" {
		t.Fatal("nil node must behave as empty leaf")
	}
	if n.IsAncestorOf(n, false) || n.DepthFrom(n) != -1 || n.CommonAncestorWith(n) != nil {
		t.Fatal("nil ancestor ops must be safe")
	}
	// 链式调用不 panic：root.Parent() 为 nil，再 .Parent() 仍安全。
	_, view, ids := richSnapshot(t)
	if got := view.Node(ids["root"]).Parent().Parent(); got != nil {
		t.Fatalf("chained nil parent should be nil, got %v", got)
	}
}
