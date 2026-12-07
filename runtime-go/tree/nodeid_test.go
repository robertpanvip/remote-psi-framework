package tree

import (
	"testing"
)

// 验证核心假设：在函数体内插入/删除字符，未受影响的节点 ID 保持稳定。
func TestNodeIDStableOnBodyEdit(t *testing.T) {
	src1 := "func add(a, b) { return a; }"
	src2 := "func add(a, b) {   return a; }" // 仅插入两个空格
	src3 := "func add(a, b) { return a + b; }" // 仅增加表达式

	r1 := Parse(src1)
	r2 := Parse(src2)
	r3 := Parse(src3)

	a := r1.IDSet()
	b := r2.IDSet()
	c := r3.IDSet()

	for id := range a {
		if !b[id] {
			t.Errorf("body whitespace edit changed an existing node ID: %d", id)
		}
		if !c[id] {
			t.Errorf("body expression edit changed an existing node ID: %d", id)
		}
	}

	// 函数名节点必须存在于所有版本
	m1 := r1.NamesByID()
	found := false
	for _, name := range m1 {
		if name == "add" {
			found = true
		}
	}
	if !found {
		t.Fatal("expected function name 'add' present")
	}
}

// 验证：改名会改变函数节点 ID（身份确实绑定在名称上）。
func TestNodeIDChangesOnRename(t *testing.T) {
	r1 := Parse("func add(a) { return a; }")
	r2 := Parse("func sum(a) { return a; }")
	m1, m2 := r1.NamesByID(), r2.NamesByID()
	if id1, ok := findName(m1, "add"); ok {
		if id2, ok := findName(m2, "sum"); ok {
			if id1 == id2 {
				t.Errorf("renamed function kept same ID: %d", id1)
			}
		} else {
			t.Fatal("sum not found")
		}
	}
}

// 验证 UTF-8 多字节（中文/emoji）能被正确词法分析且不影响 ID 稳定性。
func TestUnicodeIdentifiers(t *testing.T) {
	src := "func 加法(甲, 乙) { return 甲; }"
	r := Parse(src)
	names := r.NamesByID()
	found := false
	for _, n := range names {
		if n == "加法" {
			found = true
		}
	}
	if !found {
		t.Fatalf("unicode function name not parsed: %v", names)
	}
	r2 := Parse("func 加法(甲, 乙) {  return 甲; }")
	for id := range r.IDSet() {
		if !r2.IDSet()[id] {
			t.Errorf("unicode case: ID %d changed on whitespace edit", id)
		}
	}
}

func findName(m map[uint64]string, name string) (uint64, bool) {
	for id, n := range m {
		if n == name {
			return id, true
		}
	}
	return 0, false
}
