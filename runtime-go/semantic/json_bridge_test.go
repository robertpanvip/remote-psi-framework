package semantic_test

// JSON（第四门移植语言，docs/22，languageId=5）接入本地对象树链路的独立测试。
// 验证：① 能建对象树；② 结构 op 本地短路零 IPC 且 == 对象树直读；
// ③ nodeId 结构路径稳定（跨 snapshotId 重解析不变）。
// 只增不改：新文件，复用 language_bridge_test.go 的 langCase/allNodes，不碰任何现有测试。

import (
	"testing"
	"time"

	"remote-psi/runtime-go/json"
	"remote-psi/runtime-go/semantic"
	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
)

const jsonSrc = "{\"name\": \"Tom\", \"age\": 30, \"addr\": {\"city\": \"BJ\"}, \"tags\": [1, 2, 3]}\n"

func jsonCase() langCase {
	return langCase{
		name:       "json",
		build:      json.BuildSnapshotBytes,
		src:        jsonSrc,
		wantLangID: json.LanguageIDJSON,
		minNodes:   20,
	}
}

func TestJSONSnapshotBuildsLocalTreeView(t *testing.T) {
	lc := jsonCase()
	data, err := lc.build(lc.src, 100, 7, 1)
	if err != nil {
		t.Fatalf("build snapshot: %v", err)
	}
	view, err := semantic.NewLocalTreeView(data)
	if err != nil {
		t.Fatalf("new local tree view: %v", err)
	}
	if view.Size() < lc.minNodes {
		t.Fatalf("node count %d < %d", view.Size(), lc.minNodes)
	}
	nodes := allNodes(view.Root())
	if len(nodes) != view.Size() {
		t.Fatalf("reached %d via pointer walk, view has %d", len(nodes), view.Size())
	}
	rootID := view.RootID()
	for _, n := range nodes {
		cur := n
		for steps := 0; cur != nil && steps <= view.Size(); steps++ {
			if cur.ID() == rootID {
				break
			}
			cur = cur.Parent()
		}
		if cur == nil || cur.ID() != rootID {
			t.Fatalf("node %d does not reach root %d", n.ID(), rootID)
		}
	}
}

func TestJSONNodeIDStable(t *testing.T) {
	lc := jsonCase()
	data1, err := lc.build(lc.src, 1, 7, 1)
	if err != nil {
		t.Fatal(err)
	}
	data2, err := lc.build(lc.src, 2, 7, 1)
	if err != nil {
		t.Fatal(err)
	}
	v1, _ := semantic.NewLocalTreeView(data1)
	v2, _ := semantic.NewLocalTreeView(data2)
	if v1.Size() != v2.Size() {
		t.Fatalf("size drift: %d vs %d", v1.Size(), v2.Size())
	}
	for _, n := range allNodes(v1.Root()) {
		other := v2.Node(n.ID())
		if other == nil {
			t.Fatalf("id %d not stable across rebuild", n.ID())
		}
		if other.TypeID() != n.TypeID() {
			t.Fatalf("id %d type drift: %d vs %d", n.ID(), n.TypeID(), other.TypeID())
		}
		s1, e1 := n.TextRange()
		s2, e2 := other.TextRange()
		if s1 != s2 || e1 != e2 {
			t.Fatalf("id %d range drift", n.ID())
		}
	}
}

func TestJSONStructOpsLocalShortcut(t *testing.T) {
	lc := jsonCase()
	data, err := lc.build(lc.src, 200, 7, 1)
	if err != nil {
		t.Fatal(err)
	}
	view, err := semantic.NewLocalTreeView(data)
	if err != nil {
		t.Fatal(err)
	}

	w, err := shm.CreateArenaWithById(t.TempDir()+"/arena", 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	client, err := semantic.NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 150*time.Millisecond)
	if err != nil {
		t.Fatal(err)
	}
	client.BindLocalTree(view)

	root := view.Root()
	first := root.FirstChild()
	if first == nil {
		t.Fatal("root has no child")
	}
	deep := first.FirstChild()
	if deep == nil {
		deep = first
	}

	// getParent 短路 == 对象树 Parent().ID()
	st, ids, err := client.Call(semantic.OpGetParentById, deep.ID())
	if err != nil {
		t.Fatalf("getParent shortcut hit IPC (unexpected): %v", err)
	}
	if st != 0 || len(ids) == 0 || ids[0] != deep.Parent().ID() {
		t.Fatalf("getParent st=%v ids=%v want parent=%d", st, ids, deep.Parent().ID())
	}

	// getChildren(root) 短路 == 对象树 Children id 序列
	_, ids, err = client.Call(semantic.OpGetChildrenById, root.ID())
	if err != nil {
		t.Fatalf("getChildren shortcut hit IPC: %v", err)
	}
	wantIDs := view.Children(root.ID())
	if len(ids) != len(wantIDs) {
		t.Fatalf("children len %d want %d", len(ids), len(wantIDs))
	}
	for i := range ids {
		if ids[i] != wantIDs[i] {
			t.Fatalf("children[%d]=%d want %d", i, ids[i], wantIDs[i])
		}
	}

	// elementType 短路 == 对象树 TypeID
	_, ids, err = client.Call(semantic.OpGetElementTypeById, deep.ID())
	if err != nil {
		t.Fatalf("elementType shortcut hit IPC: %v", err)
	}
	if len(ids) == 0 || ids[0] != uint64(deep.TypeID()) {
		t.Fatalf("elementType=%v want %d", ids, deep.TypeID())
	}

	// languageId 断言：Snapshot Header 里的语言身份确为 5。
	hdr, err := snapshot.DecodeHeader(data)
	if err != nil {
		t.Fatalf("read languageId: %v", err)
	}
	if hdr.LanguageID != lc.wantLangID {
		t.Fatalf("languageId=%d want %d", hdr.LanguageID, lc.wantLangID)
	}
}
