package snapshot

import (
	"fmt"
	"hash/fnv"
	"testing"
)

// TestIDIndexEdgeKeys 验证开放寻址表的哨兵与冲突边界：
// key=0 / MaxUint64 不能被当成空槽，高冲突键必须全部可查。
func TestIDIndexEdgeKeys(t *testing.T) {
	tbl := newIDIndex(64)
	var golden2 uint64 = goldenUint64 // 先转变量，避免编译期常量溢出
	golden2 *= 2
	keys := []uint64{0, ^uint64(0), 1, goldenUint64, golden2, 42, 0xdeadbeefcafebabe}
	for i, k := range keys {
		if !tbl.put(k, uint64(i+100)) {
			t.Fatalf("put(%d) rejected new key", k)
		}
		if tbl.put(k, 999) {
			t.Fatalf("put(%d) accepted duplicate", k)
		}
	}
	for i, k := range keys {
		v, ok := tbl.get(k)
		if !ok || v != uint64(i+100) {
			t.Fatalf("get(%d) = (%d,%v), want (%d,true)", k, v, ok, i+100)
		}
	}
	if _, ok := tbl.get(123456789); ok {
		t.Fatal("get(absent) returned ok")
	}
}

// TestIDIndexSparseStress 用真实 FNV 稀疏大数做 puts/gets 压力测试，
// 覆盖线性探测链的均匀性与无死循环。
func TestIDIndexSparseStress(t *testing.T) {
	const n = 4096
	tbl := newIDIndex(n)
	ids := make([]uint64, n)
	for i := 0; i < n; i++ {
		h := fnv.New64a()
		fmt.Fprintf(h, "/file/func:%d", i)
		ids[i] = h.Sum64()
		if !tbl.put(ids[i], uint64(i)) {
			t.Fatalf("put sparse id %d failed", ids[i])
		}
	}
	for i, id := range ids {
		v, ok := tbl.get(id)
		if !ok || v != uint64(i) {
			t.Fatalf("sparse id %d at %d = (%d,%v)", id, i, v, ok)
		}
	}
}

// TestBuildSparseNodeIDs 端到端验证：用真实 FNV 稀疏大 NodeID 建树，
// 解码后 ParentIndex/FirstChildIndex/NextSiblingIndex 必须构成正确链。
// 字节守卫用小整数 id，无法覆盖稀疏键，本测试补这个缺口。
func TestBuildSparseNodeIDs(t *testing.T) {
	ids := make([]uint64, 8)
	for i := range ids {
		h := fnv.New64a()
		fmt.Fprintf(h, "/json-file/2:%d#0", i)
		ids[i] = h.Sum64()
	}
	// 树：0 为根；1、4 是根的子；2、3 是 1 的子；5、6、7 是 4 的子
	nodes := []LogicalNode{
		{NodeID: ids[0], TypeID: 1},
		{NodeID: ids[1], TypeID: 2, ParentID: ids[0], Name: "a"},
		{NodeID: ids[2], TypeID: 3, ParentID: ids[1]},
		{NodeID: ids[3], TypeID: 3, ParentID: ids[1]},
		{NodeID: ids[4], TypeID: 2, ParentID: ids[0], Name: "b"},
		{NodeID: ids[5], TypeID: 3, ParentID: ids[4]},
		{NodeID: ids[6], TypeID: 3, ParentID: ids[4]},
		{NodeID: ids[7], TypeID: 3, ParentID: ids[4]},
	}
	in := &BuilderInput{SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: 1,
		DocumentVersion: 1, SourceText: "abcdefgh", Nodes: nodes}
	data, err := Build(in)
	if err != nil {
		t.Fatal(err)
	}
	h, err := DecodeHeader(data)
	if err != nil {
		t.Fatal(err)
	}
	get := func(i uint64) *NodeRecord {
		off := h.NodeTableOffset + i*uint64(NodeRecordSize)
		r, err := DecodeNode(data[off : off+uint64(NodeRecordSize)])
		if err != nil {
			t.Fatal(err)
		}
		return r
	}
	// 父子链： FirstChild/NextSibling 均为紧凑下标
	checks := []struct {
		idx              uint64
		parent, first, next uint64
	}{
		{1, 0, 2, 4}, // 节点1：父根，首子=2，下一兄弟=4
		{2, 1, InvalidIndex, 3},
		{3, 1, InvalidIndex, InvalidIndex},
		{4, 0, 5, InvalidIndex},
		{5, 4, InvalidIndex, 6},
		{6, 4, InvalidIndex, 7},
		{7, 4, InvalidIndex, InvalidIndex},
	}
	for _, c := range checks {
		r := get(c.idx)
		if r.ParentIndex != c.parent || r.FirstChildIndex != c.first || r.NextSiblingIndex != c.next {
			t.Fatalf("node %d: parent=%d first=%d next=%d, want %d/%d/%d",
				c.idx, r.ParentIndex, r.FirstChildIndex, r.NextSiblingIndex, c.parent, c.first, c.next)
		}
	}
	if root := get(0); root.FirstChildIndex != 1 {
		t.Fatalf("root first child = %d, want 1", root.FirstChildIndex)
	}
}

// TestBuildRejectsDuplicateAndUnknownParent 保留原 map 版的两个错误契约：
// 重复 nodeId 与未知父必须被拒，否则开放寻址表可能静默覆盖。
func TestBuildRejectsDuplicateAndUnknownParent(t *testing.T) {
	dup := &BuilderInput{Nodes: []LogicalNode{
		{NodeID: 1, TypeID: 1},
		{NodeID: 1, TypeID: 2, ParentID: 1},
	}}
	if _, err := Build(dup); err == nil {
		t.Fatal("duplicate nodeId was accepted")
	}
	unknown := &BuilderInput{Nodes: []LogicalNode{
		{NodeID: 1, TypeID: 1},
		{NodeID: 2, TypeID: 2, ParentID: 999},
	}}
	if _, err := Build(unknown); err == nil {
		t.Fatal("unknown parent was accepted")
	}
}
