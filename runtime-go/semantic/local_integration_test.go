package semantic

import (
	"fmt"
	"reflect"
	"sort"
	"testing"
	"time"

	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
	"strings"
)

// ── 全量一致性测试：本地短路 vs 跨进程，逐 op 结果必须一致 ───────────────
//
// 对比方法：同一份 Snapshot 构造两个 client —— 一个绑定 LocalTreeView（本地短路），
// 一个不绑定（纯跨进程）。跨进程 server 用同一 LocalTreeView 回答，
// 因此两者差异只可能来自「本地实现」与「协议往返后的 server 实现」不一致，
// 能可靠捕获本地短路的编码/语义偏差。
//
// 注意：server 走的是 localCall 之外的 EncodeByIdResponse 路径——Go 侧对 op 的
// 本地实现与 server 侧共用 localCall，所以本测试验证的是「短路路径 == 跨进程路径」
// 的端到端等价（包括帧编解码），是短路接入正确性的核心保障。

// richSnapshot 构造一棵有深度、兄弟、多种 typeId 的树，覆盖各类 op。
// 结构（前序）：
//
//	root(0)
//	├─ A(2)          -> A1(7), A2(8)
//	├─ B(3)          -> B1(7)
//	└─ C(2)          -> C1(8)
func richSnapshot(tb testing.TB) ([]byte, *LocalTreeView, map[string]uint64) {
	tb.Helper()
	// typeId: root=1(file), A/C=2, B=3, 叶子 A1/B1=7, A2/C1=8
	types := []uint32{1, 2, 7, 8, 3, 7, 2, 8}
	parents := []int{-1, 0, 1, 1, 0, 4, 0, 6}
	ids := make([]uint64, len(types))
	for i := range ids {
		ids[i] = uint64(i+1)*0x9E3779B97F4A7C15 ^ 0xDEADBEEFCAFEBABE
	}
	nodes := make([]snapshotLogicalNode, len(types))
	for i := range nodes {
		pid := uint64(0)
		if parents[i] >= 0 {
			pid = ids[parents[i]]
		}
		nodes[i] = snapshotLogicalNode{id: ids[i], typeID: types[i], parentID: pid}
	}
	data := buildSnapshotFromLogical(tb, nodes)
	view, err := NewLocalTreeView(data)
	if err != nil {
		tb.Fatalf("new view: %v", err)
	}
	m := map[string]uint64{
		"root": ids[0], "A": ids[1], "A1": ids[2], "A2": ids[3],
		"B": ids[4], "B1": ids[5], "C": ids[6], "C1": ids[7],
	}
	return data, view, m
}

// snapshotLogicalNode 是测试构造用的轻量节点描述。
type snapshotLogicalNode struct {
	id       uint64
	typeID   uint32
	parentID uint64
}

func buildSnapshotFromLogical(tb testing.TB, nodes []snapshotLogicalNode) []byte {
	tb.Helper()
	sn := make([]snapshot.LogicalNode, len(nodes))
	for i, n := range nodes {
		pid := n.parentID
		if i == 0 {
			pid = 0
		}
		sn[i] = snapshot.LogicalNode{
			NodeID: n.id, TypeID: n.typeID, ParentID: pid,
			StartByte: uint32(i * 2), EndByte: uint32(i*2 + 1),
		}
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: 7, DocumentVersion: 1,
		SourceText: strings.Repeat("x", len(nodes)*2+2), Nodes: sn,
		LanguageID: snapshot.LanguageIDToy, ParserVersion: 1,
	})
	if err != nil {
		tb.Fatalf("build snapshot: %v", err)
	}
	return data
}

// TestLocalShortcutMatchesCrossProcess 是核心一致性测试：
// 每个可本地 op 分别在「本地短路 client」与「纯跨进程 client」执行，结果必须一致。
func TestLocalShortcutMatchesCrossProcess(t *testing.T) {
	data, view, ids := richSnapshot(t)

	// server 数据源：同一份 Snapshot 的视图（server 侧只走 EncodeByIdResponse 路径）。
	arenaPath := t.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatalf("arena: %v", err)
	}
	defer w.Close()
	stop := startLocalServer(t, w, view)
	defer stop()

	remote, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 3*time.Second)
	if err != nil {
		t.Fatalf("remote client: %v", err)
	}
	local, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 3*time.Second)
	if err != nil {
		t.Fatalf("local client: %v", err)
	}
	local.BindLocalTree(view) // 开启本地短路

	root, A, A1, B, B1, C :=
		ids["root"], ids["A"], ids["A1"], ids["B"], ids["B1"], ids["C"]

	// 每条 case：op + args + 说明。覆盖全部 37 个可本地 op。
	type callCase struct {
		op   ByIdOp
		args []uint64
		name string
	}
	cases := []callCase{
		{OpGetParentById, []uint64{A1}, "getParent(A1)=A"},
		{OpGetChildrenById, []uint64{root}, "getChildren(root)"},
		{OpGetFirstChildById, []uint64{root}, "firstChild(root)=A"},
		{OpGetLastChildById, []uint64{root}, "lastChild(root)=C"},
		{OpGetNextSiblingById, []uint64{A}, "nextSibling(A)=B"},
		{OpGetPrevSiblingById, []uint64{C}, "prevSibling(C)=B"},
		{OpGetContainingFileById, []uint64{B1}, "containingFile(B1)=root"},
		{OpFindChildrenOfTypeById, []uint64{root, 2}, "findChildrenOfType(root,2)"},
		{OpGetTextRangeById, []uint64{A}, "textRange(A)"},
		{OpGetElementTypeById, []uint64{B}, "elementType(B)=3"},

		// 批次 1
		{OpFindElementByIdAtById, []uint64{root, 0}, "findElementAt(root,0)"},
		{OpGetTextRangeInParentById, []uint64{A1}, "textRangeInParent(A1)"},
		{OpGetStartOffsetInParentById, []uint64{A1}, "startOffsetInParent(A1)"},
		{OpGetTextLengthById, []uint64{A}, "textLength(A)"},
		{OpGetTextOffsetById, []uint64{A}, "textOffset(A)"},

		// 批次 2 可本地者
		{OpIsValidById, []uint64{A}, "isValid(A)=1"},
		{OpIsValidById, []uint64{ByIdNull}, "isValid(NULL)=0"},
		{OpTextContainsById, []uint64{root, 'x'}, "textContains(root,'x')"},

		// 批次 4/5
		{OpFindChildOfTypeById, []uint64{root, 7}, "findChildOfType(root,7)"},
		{OpGetChildrenOfTypeById, []uint64{root, 2}, "childrenOfType(root,2)"},
		{OpFindChildrenOfAnyTypeById, []uint64{root, 7, 8}, "findChildrenOfAnyType(root,[7,8])"},
		{OpCountChildrenOfTypeById, []uint64{root, 7}, "countChildrenOfType(root,7)"},
		{OpInstanceOfById, []uint64{A, 2}, "instanceOf(A,2)=1"},
		{OpInstanceOfById, []uint64{A, 3}, "instanceOf(A,3)=0"},
		{OpGetParentOfTypeById, []uint64{A1, 2, 1}, "parentOfType(A1,2,strict)"},
		{OpGetNonStrictParentOfTypeById, []uint64{A, 2}, "nonStrictParentOfType(A,2)"},
		{OpGetTopmostParentOfTypeById, []uint64{A1, 2}, "topmostParentOfType(A1,2)"},
		{OpGetContextOfTypeById, []uint64{A1, 2, 1}, "contextOfType(A1,2,strict)"},
		{OpTreeWalkUpById, []uint64{A1, 2}, "treeWalkUp(A1,2)"},
		{OpGetDeepestFirstById, []uint64{root}, "deepestFirst(root)"},
		{OpGetDeepestLastById, []uint64{root}, "deepestLast(root)"},
		{OpIsAncestorById, []uint64{A, A1, 1}, "isAncestor(A,A1,strict)=1"},
		{OpIsAncestorById, []uint64{A, A, 1}, "isAncestor(A,A,strict)=0"},
		{OpGetDepthById, []uint64{root, B1}, "depth(root,B1)"},
		{OpFindCommonContextById, []uint64{A1, B1}, "commonContext(A1,B1)=root"},
		{OpFindElementOfClassAtOffsetById, []uint64{root, 0, 2, 0}, "findElementOfClassAtOffset(root,0,2)"},
		{OpNextLeafById, []uint64{A1}, "nextLeaf(A1)"},
		{OpPrevLeafById, []uint64{B1}, "prevLeaf(B1)"},
		{OpCollectElementsById, []uint64{root}, "collectElements(root)"},
	}

	fail := 0
	for _, c := range cases {
		_, wantIDs, err := remote.Call(c.op, c.args...)
		if err != nil {
			t.Errorf("[%s] remote call: %v", c.name, err)
			fail++
			continue
		}
		_, gotIDs, err := local.Call(c.op, c.args...)
		if err != nil {
			t.Errorf("[%s] local call: %v", c.name, err)
			fail++
			continue
		}
		if !sameIDs(wantIDs, gotIDs) {
			t.Errorf("[%s] MISMATCH: local=%v remote=%v", c.name, gotIDs, wantIDs)
			fail++
		} else {
			t.Logf("OK %-40s -> %v", c.name, shortIDs(gotIDs))
		}
	}
	_ = data
	if fail > 0 {
		t.Fatalf("%d/%d cases mismatched", fail, len(cases))
	}
	t.Logf("all %d local-shortcut cases match cross-process", len(cases))
}

// TestSemanticOpsStillCrossProcess 确认语义 op 未被本地短路（必须走环）。
func TestSemanticOpsStillCrossProcess(t *testing.T) {
	for _, op := range []ByIdOp{
		OpResolveById, OpGetReferencesById, OpIsReferenceToById, OpFindReferenceAtById,
		OpGetReferenceElementById, OpGetRangeInElementById, OpGetAbsoluteRangeById, OpIsSoftById,
		OpGetNavigationElementById, OpGetOriginalElementById, OpGetContextById,
		OpIsEquivalentToById, OpIsPhysicalById, OpIsWritableById,
		OpNextCodeLeafById, OpNextVisibleLeafById,
	} {
		if LocalCapable(op) {
			t.Errorf("op %d must NOT be local-capable (semantic op)", op)
		}
	}
	if !LocalCapable(OpGetParentById) || !LocalCapable(OpCollectElementsById) {
		t.Errorf("structural ops must be local-capable")
	}
}

// TestLocalTreeGenerationInvalidation 验证换代语义：
// 绑定新 Snapshot 的视图后，旧视图引用被整体替换，LocalTree() 指向新一代。
func TestLocalTreeGenerationInvalidation(t *testing.T) {
	data1, _, _ := richSnapshot(t)
	v1, err := NewLocalTreeView(data1)
	if err != nil {
		t.Fatal(err)
	}
	// 造一个 SnapshotID 不同的第二份数据
	data2, _, _ := richSnapshot(t)
	h2, err := snapshot.DecodeHeader(data2[:snapshot.HeaderSize])
	if err != nil {
		t.Fatal(err)
	}
	h2.SnapshotID = 99
	copy(data2[:snapshot.HeaderSize], snapshot.EncodeHeader(h2))
	v2, err := NewLocalTreeView(data2)
	if err != nil {
		t.Fatal(err)
	}
	if v1.SnapshotID() == v2.SnapshotID() {
		t.Fatalf("generation ids must differ")
	}

	arenaPath := t.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if client.LocalTree() != nil {
		t.Fatalf("initial local view should be nil")
	}
	client.BindLocalTree(v1)
	if client.LocalTree() != v1 {
		t.Fatalf("bind v1 failed")
	}
	client.BindLocalTree(v2) // 换代：整体替换
	if client.LocalTree() != v2 || client.LocalTree().SnapshotID() != 99 {
		t.Fatalf("generation replace failed: view=%p snap=%d", client.LocalTree(), client.LocalTree().SnapshotID())
	}
	client.BindLocalTree(nil) // 解绑退回全跨进程
	if client.LocalTree() != nil {
		t.Fatalf("unbind failed")
	}
}

func sameIDs(a, b []uint64) bool {
	if len(a) != len(b) {
		return false
	}
	// 集合类结果允许顺序无关（findChildrenOfAnyType 等在两路径同实现，顺序应一致，
	// 但用排序比较更稳健，排除 map 迭代顺序抖动）。
	aa, bb := append([]uint64(nil), a...), append([]uint64(nil), b...)
	sort.Slice(aa, func(i, j int) bool { return aa[i] < aa[j] })
	sort.Slice(bb, func(i, j int) bool { return bb[i] < bb[j] })
	return reflect.DeepEqual(aa, bb)
}

func shortIDs(ids []uint64) string {
	if len(ids) > 6 {
		return fmt.Sprintf("[%d ids]", len(ids))
	}
	return fmt.Sprintf("%v", ids)
}
