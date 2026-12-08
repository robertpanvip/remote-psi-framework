package semantic

import (
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"remote-psi/runtime-go/shm"
	"remote-psi/runtime-go/snapshot"
)

// buildTestSnapshot 构造 n 个节点的星形树（root + n-1 个孩子），
// nodeId 用稀疏哈希值模拟真实 FNV-1a id（不是 0..n-1 下标）。
func buildTestSnapshot(tb testing.TB, n int) ([]byte, uint64, []uint64) {
	tb.Helper()
	ids := make([]uint64, n)
	for i := range ids {
		ids[i] = uint64(i+1)*0x9E3779B97F4A7C15 ^ 0xA5A5A5A5A5A5A5A5
	}
	nodes := make([]snapshot.LogicalNode, n)
	for i := 0; i < n; i++ {
		pid := uint64(0) // root 无父
		if i > 0 {
			pid = ids[0]
		}
		nodes[i] = snapshot.LogicalNode{
			NodeID: ids[i], TypeID: uint32(2 + i%3), Flags: 0, ParentID: pid,
			Name: "", StartByte: uint32(i), EndByte: uint32(i + 1),
		}
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: 7, DocumentVersion: 1,
		SourceText: strings.Repeat("x", n+1), Nodes: nodes,
		LanguageID: snapshot.LanguageIDToy, ParserVersion: 1,
	})
	if err != nil {
		tb.Fatalf("build snapshot: %v", err)
	}
	return data, ids[0], ids
}

// startLocalServer 在进程内模拟 Java 侧 executor：读请求环 → 查本地视图 → 写响应环。
// 数据来自同一份 Snapshot，保证与被测本地视图完全一致——对比的只是"本地直读 vs 跨进程往返"。
func startLocalServer(tb testing.TB, w *shm.Writer, view *LocalTreeView) func() {
	tb.Helper()
	stop := make(chan struct{})
	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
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
			if err != nil {
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(1, nil))
				continue
			}
			if ids, ok := view.localCall(op, args); ok {
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, ids))
			} else {
				// 语义 op 无本地实现，server 侧以 NULL 占位（一致性测试只用本地 op）。
				_ = w.ByIdResponseRing().TryWrite(reqID, EncodeByIdResponse(0, []uint64{ByIdNull}))
			}
		}
	}()
	return func() { close(stop); wg.Wait() }
}

// TestLocalTreeViewCorrectness 验证本地投影推导的 lastChild/prevSibling 与
// Snapshot 编码的 firstChild/nextSibling 自洽，且 nodeId 边界正确。
func TestLocalTreeViewCorrectness(t *testing.T) {
	data, rootID, ids := buildTestSnapshot(t, 8)
	view, err := NewLocalTreeView(data)
	if err != nil {
		t.Fatalf("new view: %v", err)
	}
	if view.Size() != 8 || view.RootID() != rootID || view.SnapshotID() != 7 {
		t.Fatalf("header: size=%d root=%d snap=%d", view.Size(), view.RootID(), view.SnapshotID())
	}

	// 星形：root 的 firstChild=ids[1]，lastChild=ids[7]
	if got := view.FirstChild(rootID); got != ids[1] {
		t.Fatalf("firstChild(root)=%d want %d", got, ids[1])
	}
	if got := view.LastChild(rootID); got != ids[7] {
		t.Fatalf("lastChild(root)=%d want %d", got, ids[7])
	}
	if got := view.NextSibling(ids[1]); got != ids[2] {
		t.Fatalf("nextSibling(ids[1])=%d want %d", got, ids[2])
	}
	if got := view.PrevSibling(ids[7]); got != ids[6] {
		t.Fatalf("prevSibling(ids[7])=%d want %d", got, ids[6])
	}
	for i := 1; i < len(ids); i++ {
		if got := view.Parent(ids[i]); got != rootID {
			t.Fatalf("parent(ids[%d])=%d want %d", i, got, rootID)
		}
	}
	kids := view.Children(rootID)
	if len(kids) != 7 {
		t.Fatalf("children(root) len=%d want 7", len(kids))
	}
	if got := view.Parent(ByIdNull); got != ByIdNull {
		t.Fatalf("parent(NULL)=%d want NULL", got)
	}
	if !view.Contains(ids[3]) || view.Contains(ByIdNull) {
		t.Fatalf("contains mismatch")
	}
	t.Logf("local tree view: %d nodes, root=%d, firstChild=%d lastChild=%d",
		view.Size(), rootID, view.FirstChild(rootID), view.LastChild(rootID))
}

// TestLocalViewMatchesByIdClient 证明本地投影与跨进程 executor 返回同一结果，
// 即结构查询可以从跨进程安全下沉到本地。
func TestLocalViewMatchesByIdClient(t *testing.T) {
	data, rootID, ids := buildTestSnapshot(t, 8)
	view, err := NewLocalTreeView(data)
	if err != nil {
		t.Fatalf("new view: %v", err)
	}
	arenaPath := t.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		t.Fatalf("arena: %v", err)
	}
	defer w.Close()
	stop := startLocalServer(t, w, view)
	defer stop()
	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 2*time.Second)
	if err != nil {
		t.Fatalf("client: %v", err)
	}

	parent, err := client.CallParent(ids[3])
	if err != nil {
		t.Fatalf("call parent: %v", err)
	}
	if parent != view.Parent(ids[3]) || parent != rootID {
		t.Fatalf("parent mismatch: client=%d local=%d want=%d", parent, view.Parent(ids[3]), rootID)
	}
	kids, err := client.CallChildren(rootID)
	if err != nil {
		t.Fatalf("call children: %v", err)
	}
	localKids := view.Children(rootID)
	if len(kids) != len(localKids) {
		t.Fatalf("children len: client=%d local=%d", len(kids), len(localKids))
	}
	for i := range kids {
		if kids[i] != localKids[i] {
			t.Fatalf("children[%d]: client=%d local=%d", i, kids[i], localKids[i])
		}
	}
}

// ── 基准：本地结构投影 vs 跨进程往返 ───────────────────────────────────

var benchSink uint64

func BenchmarkLocalTreeParent(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchSink = view.Parent(ids[1+(i%63)])
	}
}

// BenchmarkLocalNodeParent 直接走对象树指针导航（语言服务的典型用法）：
// 先 Node(id) 取一次对象，之后 node.Parent().ID() 全部是指针读，无 map 查找。
func BenchmarkLocalNodeParent(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchSink = view.Node(ids[1+(i%63)]).Parent().ID()
	}
}

// BenchmarkLocalNodePtrNavigation 语言服务的真实用法：一次性把节点指针取到 slice，
// 之后 node.Parent() 全是纯指针读，零 map 查找（对比门面每次 id→index 查表）。
func BenchmarkLocalNodePtrNavigation(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	ptrs := make([]*LocalNode, 63)
	for i := range ptrs {
		ptrs[i] = view.Node(ids[1+i])
	}
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		benchSink = ptrs[i%63].Parent().ID()
	}
}

// BenchmarkLocalNodeWalkChildren 纯对象指针遍历子树，不产生 []uint64 分配。
func BenchmarkLocalNodeWalkChildren(b *testing.B) {
	data, rootID, _ := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	root := view.Node(rootID)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		var sum uint64
		for _, c := range root.Children() {
			sum += c.ID()
		}
		benchSink = sum
	}
}

func BenchmarkByIdClientParent(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	arenaPath := b.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		b.Fatal(err)
	}
	defer w.Close()
	stop := startLocalServer(b, w, view)
	defer stop()
	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 5*time.Second)
	if err != nil {
		b.Fatal(err)
	}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		parent, err := client.CallParent(ids[1+(i%63)])
		if err != nil {
			b.Fatal(err)
		}
		benchSink = parent
	}
}

func BenchmarkLocalTreeChildren(b *testing.B) {
	data, rootID, _ := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	var sink []uint64
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		sink = view.Children(rootID)
	}
	benchSink = uint64(len(sink))
}

// BenchmarkClientCallParentLocal / Remote：走公开 ByIdClient.Call API 的端到端对比。
// Local 绑定视图本地短路；Remote 不绑定走环。两者数据同源。
func BenchmarkClientCallParentLocal(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	arenaPath := b.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		b.Fatal(err)
	}
	defer w.Close()
	stop := startLocalServer(b, w, view)
	defer stop()
	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 5*time.Second)
	if err != nil {
		b.Fatal(err)
	}
	client.BindLocalTree(view)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_, got, err := client.Call(OpGetParentById, ids[1+(i%63)])
		if err != nil {
			b.Fatal(err)
		}
		benchSink = got[0]
	}
}

func BenchmarkClientCallParentRemote(b *testing.B) {
	data, _, ids := buildTestSnapshot(b, 64)
	view, err := NewLocalTreeView(data)
	if err != nil {
		b.Fatal(err)
	}
	arenaPath := b.TempDir() + "/arena"
	w, err := shm.CreateArenaWithById(arenaPath, 2, 1<<16, 1<<14)
	if err != nil {
		b.Fatal(err)
	}
	defer w.Close()
	stop := startLocalServer(b, w, view)
	defer stop()
	client, err := NewByIdClient(w.ByIdRequestRing(), w.ByIdResponseRing(), 5*time.Second)
	if err != nil {
		b.Fatal(err)
	}
	// 不绑定视图 → 强制跨进程
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		_, got, err := client.Call(OpGetParentById, ids[1+(i%63)])
		if err != nil {
			b.Fatal(err)
		}
		benchSink = got[0]
	}
}
