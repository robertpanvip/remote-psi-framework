package semantic

import (
	"runtime"
	"testing"
	"time"

	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

// buildSemanticView 用同一份 Parse 结果构建对象树 + 符号表，保证 nodeId 一致。
// 源码 "func add(a) { return a; }"：a(param) 是定义，return a 的 a 是引用。
func buildSemanticView(t testing.TB, src string, snapID uint64) (*LocalTreeView, *Table, uint64, uint64) {
	t.Helper()
	parsed := tree.Parse(src)
	tbl, err := Build(parsed, snapID, 1)
	if err != nil {
		t.Fatal(err)
	}
	lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
	for _, n := range parsed.Nodes {
		lnodes = append(lnodes, snapshot.LogicalNode{
			NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
			ParentID: n.ParentID, Name: n.Name, StartByte: n.StartByte, EndByte: n.EndByte,
		})
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: snapID, DocumentVersion: 1,
		SourceText: src, Nodes: lnodes, LanguageID: snapshot.LanguageIDToy, ParserVersion: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	view, err := NewLocalTreeView(data)
	if err != nil {
		t.Fatal(err)
	}
	// 找第一个引用符号，定义由符号表 Resolve 得出（保证二者对应）。
	var refID uint64
	for _, s := range tbl.Symbols() {
		if s.Kind == KindReference {
			refID = s.NodeID
			break
		}
	}
	defID := tbl.Resolve(refID)
	if refID == 0 || defID == 0 {
		t.Fatalf("ref=%d resolved def=%d not found in %q", refID, defID, src)
	}
	return view, tbl, refID, defID
}

// TestLocalNodeReferenceNavigation 验证 LocalNode 对象级引用导航（绑定符号表后）：
// node.ReferenceID / node.ReferenceIDs / node.IsReferenceTo + view 全局 getReferenceById。
func TestLocalNodeReferenceNavigation(t *testing.T) {
	view, tbl, refID, defID := buildSemanticView(t, "func add(a) { return a; }", 7)

	// 未绑定符号表：返回 NULL / 空，不 panic。
	if got := view.Node(refID).ReferenceID(); got != ByIdNull {
		t.Fatalf("unbound ReferenceID=%d want NULL", got)
	}

	// 绑定符号表。
	view.BindSymbols(tbl)
	if !view.HasSymbols() || view.Symbols() != tbl {
		t.Fatal("BindSymbols failed")
	}

	// 引用 → 定义。
	if got := view.getReferenceById(refID); got != defID {
		t.Fatalf("resolve ref=%d got=%d want def=%d", refID, got, defID)
	}
	if got := view.Node(refID).ReferenceID(); got != defID {
		t.Fatalf("node.ReferenceID=%d want %d", got, defID)
	}

	// 定义 → 引用列表。
	refs := view.getReferencesById(defID)
	if len(refs) != 1 || refs[0] != refID {
		t.Fatalf("getReferencesById(def=%d)=%v want [%d]", defID, refs, refID)
	}
	if nodeRefs := view.Node(defID).ReferenceIDs(); len(nodeRefs) != 1 || nodeRefs[0] != refID {
		t.Fatalf("node.ReferenceIDs=%v want [%d]", nodeRefs, refID)
	}

	// isReferenceTo。
	if !view.Node(refID).IsReferenceTo(defID) {
		t.Fatal("ref should be reference to def")
	}
	if view.Node(refID).IsReferenceTo(refID) {
		t.Fatal("ref must not be reference to itself")
	}
}

// TestSemanticOpLocalShortcut 验证语义 op 在 ByIdClient 层本地短路：
// 绑定符号表后 resolve/references/isReferenceTo 走本地，结果与符号表一致；
// 模拟 server 用 Kotlin 等价语义回答，断言本地短路 == 跨进程。
func TestSemanticOpLocalShortcut(t *testing.T) {
	view, tbl, refID, defID := buildSemanticView(t, "func add(a) { return a; }", 7)
	view.BindSymbols(tbl)

	arenaPath := t.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()
	stop := startLocalServer(t, w, view)
	defer stop()

	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	client.BindLocalTree(view) // 绑定对象树 + 符号表，开启本地短路

	// resolve：本地短路应命中符号表。
	resolved, err := client.CallResolve(refID)
	if err != nil {
		t.Fatal(err)
	}
	if resolved != defID {
		t.Fatalf("client resolve=%d want %d", resolved, defID)
	}

	// references：本地短路。
	refs, err := client.CallGetReferences(defID)
	if err != nil {
		t.Fatal(err)
	}
	if len(refs) != 1 || refs[0] != refID {
		t.Fatalf("client references=%v want [%d]", refs, refID)
	}

	// isReferenceTo：本地短路。
	status, viaCall, err := client.Call(OpIsReferenceToById, refID, defID)
	if err != nil || status != 0 || len(viaCall) == 0 || viaCall[0] != 1 {
		t.Fatalf("isReferenceTo status=%d ids=%v err=%v want 0/[1]", status, viaCall, err)
	}
}

// TestSemanticOpFallbackWithoutSymbols 验证未绑定符号表时语义 op 回退跨进程。
func TestSemanticOpFallbackWithoutSymbols(t *testing.T) {
	view, tbl, refID, defID := buildSemanticView(t, "func add(a) { return a; }", 7)
	// 故意只绑定结构视图，不绑定符号表。

	arenaPath := t.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatal(err)
	}
	defer w.Close()

	// 模拟 Kotlin server：返回符号表的 resolve 结果（等价于 IDEA resolve）。
	stop := startSemanticServer(t, w, tbl)
	defer stop()

	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	client.BindLocalTree(view) // 无符号表

	// 应走跨进程，server 用符号表答，仍拿到正确结果。
	resolved, err := client.CallResolve(refID)
	if err != nil {
		t.Fatal(err)
	}
	if resolved != defID {
		t.Fatalf("fallback resolve=%d want %d", resolved, defID)
	}
}

// startSemanticServer 模拟 Kotlin：只回答 3 个语义 op，用 Go 符号表等价实现。
func startSemanticServer(t *testing.T, w *shm.Writer, tbl *Table) func() {
	t.Helper()
	stop := make(chan struct{})
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			select {
			case <-stop:
				return
			default:
			}
			reqID, payload, ok := w.ByIdRequestRing().TryRead()
			if !ok {
				runtime.Gosched()
				continue
			}
			op, args, err := DecodeByIdRequest(payload)
			if err != nil || len(args) == 0 {
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(1, nil))
				continue
			}
			switch op {
			case OpResolveById:
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{tbl.Resolve(args[0])}))
			case OpGetReferencesById:
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, tbl.FindUsages(args[0])))
			case OpIsReferenceToById:
				v := uint64(0)
				if len(args) >= 2 && tbl.Resolve(args[0]) == args[1] && args[1] != 0 {
					v = 1
				}
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{v}))
			default:
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(1, nil))
			}
		}
	}()
	return func() { close(stop); <-done }
}

// TestWriteRpcGeneration 验证写操作契约 + 换代：
// 写不进 byId 环；LocalWriteRpcClient 产出 TextEdit；SnapshotRenewer 整代替换。
func TestWriteRpcGeneration(t *testing.T) {
	view1, tbl1, refID, defID := buildSemanticView(t, "func add(a) { return a; }", 7)
	view1.BindSymbols(tbl1)

	var installed *Generation
	renewer := NewSnapshotRenewer(func(g *Generation) { installed = g })
	if err := renewer.Install(&Generation{
		SnapshotID: 7, DocumentVersion: 1, View: view1, Table: tbl1, Generation: 1,
	}); err != nil {
		t.Fatal(err)
	}
	if renewer.Current().View != view1 || !renewer.Current().View.HasSymbols() {
		t.Fatal("generation 1 not installed with symbols")
	}
	if installed == nil {
		t.Fatal("onGeneration callback not fired")
	}

	// 写：rename def a -> b，产出 edits（不进 byId 环）。
	writer := NewLocalWriteRpcClient(func(docID, snapID uint64) *Table {
		if snapID == 7 {
			return tbl1
		}
		return nil
	})
	res, err := writer.Rename(WriteRequest{
		DocumentID: 1, SnapshotID: 7, Version: 1, DefNodeID: defID, NewName: "b",
	})
	if err != nil {
		t.Fatal(err)
	}
	// 定义 + 1 个引用 = 2 处编辑。
	if len(res.Edits) != 2 {
		t.Fatalf("rename edits=%d want 2", len(res.Edits))
	}
	for _, e := range res.Edits {
		if e.Replacement != "b" {
			t.Fatalf("edit replacement=%q want b", e.Replacement)
		}
	}

	// 换代：用新 Snapshot 的视图整代替换（源码改名 a→b，add 保留）。
	src2 := "func add(b) { return b; }"
	view2, tbl2, _, _ := buildSemanticView(t, src2, 8)
	res2 := WriteResult{Accepted: true, NewSnapshotID: 8, NewVersion: 2}
	if err := renewer.ApplyWrite(res2, view2, tbl2, 2); err != nil {
		t.Fatal(err)
	}
	cur := renewer.Current()
	if cur.View != view2 || cur.Table != tbl2 || cur.SnapshotID != 8 || cur.Generation != 2 {
		t.Fatalf("generation not fully replaced: %+v", cur)
	}
	if !cur.View.HasSymbols() || cur.View.Symbols() != tbl2 {
		t.Fatal("new generation must bind new symbols")
	}

	// 陈旧写请求（基于旧 SnapshotID=7）应被拒绝。
	stale := WriteResult{Accepted: false, RejectReason: "stale"}
	if err := renewer.ApplyWrite(stale, view1, tbl1, 3); err == nil {
		t.Fatal("stale write must be rejected")
	}
	if renewer.Current().SnapshotID != 8 {
		t.Fatal("rejected write must not change generation")
	}
	_ = refID
}

// BenchmarkResolveLocal 语义查询本地化后的性能：符号表 O(1) map 查找，零 IPC。
func BenchmarkResolveLocal(b *testing.B) {
	view, tbl, refID, _ := buildSemanticView(b, "func add(a) { return a; }", 7)
	view.BindSymbols(tbl)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchSink = view.getReferenceById(refID)
	}
}

// BenchmarkNodeReferenceID 对象级 referenceId() 导航（含一次 Node(id) 查表）。
func BenchmarkNodeReferenceID(b *testing.B) {
	view, tbl, refID, _ := buildSemanticView(b, "func add(a) { return a; }", 7)
	view.BindSymbols(tbl)
	node := view.Node(refID)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchSink = node.ReferenceID()
	}
}
