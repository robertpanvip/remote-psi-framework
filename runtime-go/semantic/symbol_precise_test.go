package semantic

import (
	"sort"
	"strings"
	"testing"

	"remote-psi/runtime-go/tree"
)

// nodesByNameOrdered 返回指定类型+名称的节点 nodeId，按源码字节偏移升序。
// 用于多函数场景下区分"第 1 个 a / 第 2 个 a"。
func nodesByNameOrdered(p *tree.ParseResult, name string, typeID uint32) []uint64 {
	type hit struct {
		id  uint64
		pos uint32
	}
	var hits []hit
	for _, n := range p.Nodes {
		if n.Name == name && n.TypeID == typeID {
			hits = append(hits, hit{n.NodeID, n.StartByte})
		}
	}
	sort.Slice(hits, func(i, j int) bool { return hits[i].pos < hits[j].pos })
	out := make([]uint64, len(hits))
	for i, h := range hits {
		out[i] = h.id
	}
	return out
}

// TestResolveScopedNotByName 是本轮核心回归：两个函数各有参数 a，
// 各自的 return a 必须绑定到【所属函数】的 a。按名字全局取 defs[0] 会串到第一个 a。
func TestResolveScopedNotByName(t *testing.T) {
	src := "func foo(a) { return a; } func bar(a) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil {
		t.Fatal(err)
	}

	params := nodesByNameOrdered(p, "a", tree.TypeParam)
	refs := nodesByNameOrdered(p, "a", tree.TypeIdentifier)
	if len(params) != 2 || len(refs) != 2 {
		t.Fatalf("want 2 params + 2 refs, got params=%d refs=%d", len(params), len(refs))
	}
	fooA, barA := params[0], params[1]
	fooRef, barRef := refs[0], refs[1]

	if got := tbl.Resolve(fooRef); got != fooA {
		t.Fatalf("foo's return a resolved to %d, want foo's param %d (NOT bar's %d)", got, fooA, barA)
	}
	if got := tbl.Resolve(barRef); got != barA {
		t.Fatalf("bar's return a resolved to %d, want bar's param %d (NOT foo's %d)", got, barA, fooA)
	}
	if fooA == barA {
		t.Fatal("two functions' param a must have distinct nodeId")
	}

	// FindUsages 同样按精确边：每个参数的 usages 只含自己函数内的引用。
	if u := tbl.FindUsages(fooA); len(u) != 1 || u[0] != fooRef {
		t.Fatalf("foo param usages=%v want [%d]", u, fooRef)
	}
	if u := tbl.FindUsages(barA); len(u) != 1 || u[0] != barRef {
		t.Fatalf("bar param usages=%v want [%d]", u, barRef)
	}
}

// TestRenameScopedNotByName 验证 Rename 只改绑定到本定义的引用，
// 同名但属于其他函数的引用不受影响（按名字实现会把两处引用都改掉）。
func TestRenameScopedNotByName(t *testing.T) {
	src := "func foo(a) { return a; } func bar(a) { return a; }"
	p := tree.Parse(src)
	tbl, err := Build(p, 1, 1)
	if err != nil {
		t.Fatal(err)
	}
	params := nodesByNameOrdered(p, "a", tree.TypeParam)
	fooA := params[0]

	edits, err := tbl.Rename(fooA, "x")
	if err != nil {
		t.Fatal(err)
	}
	if len(edits) != 2 {
		t.Fatalf("rename foo's a: want 2 edits (def+ref), got %d: %+v", len(edits), edits)
	}
	out := applyEdits(t, src, edits)
	want := "func foo(x) { return x; } func bar(a) { return a; }"
	if out != want {
		t.Fatalf("scoped rename result %q want %q", out, want)
	}
	// bar 段必须原封不动
	if !strings.Contains(out, "func bar(a) { return a; }") {
		t.Fatalf("bar's a must be untouched, got %q", out)
	}
}

// TestResolveUnresolvedAndFunctionFallback 覆盖两种边界：
// 未定义名称 → 0；return 后是函数名 → 绑定到函数自身（同作用域回退）。
func TestResolveUnresolvedAndFunctionFallback(t *testing.T) {
	// 未解析：参数列表无 ghost，函数名也不是 ghost。
	p1 := tree.Parse("func foo(a) { return ghost; }")
	tbl1, _ := Build(p1, 1, 1)
	ghost := findNodeByName(p1, "ghost", tree.TypeIdentifier)
	if ghost == 0 {
		t.Fatal("ghost identifier node not found")
	}
	if got := tbl1.Resolve(ghost); got != 0 {
		t.Fatalf("unresolved ghost got %d, want 0", got)
	}

	// 函数回退：return foo 绑定到函数 foo 自身。
	p2 := tree.Parse("func foo() { return foo; }")
	tbl2, _ := Build(p2, 2, 1)
	ref := findNodeByName(p2, "foo", tree.TypeIdentifier)
	fn := findNodeByName(p2, "foo", tree.TypeFunction)
	if ref == 0 || fn == 0 {
		t.Fatal("foo ref/fn node not found")
	}
	if got := tbl2.Resolve(ref); got != fn {
		t.Fatalf("return foo resolved to %d, want function %d", got, fn)
	}
}
