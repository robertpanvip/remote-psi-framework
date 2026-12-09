package snapshot

import (
	"crypto/sha256"
	"fmt"
	"testing"
)

// TestBuildByteExactGuard 锁定 Build 输出的字节级快照。
// Build 的产物经 PublishAtomic 落盘后被 Kotlin 侧 mmap 直读——任何字节布局漂移
// （字段顺序、偏移、UTF-16 推导、兄弟链）都会破坏跨进程读。优化 records/EncodeNode
// 分配时必须保证本测试逐字节不变。
func TestBuildByteExactGuard(t *testing.T) {
	in := &BuilderInput{
		SessionID: 7, DocumentID: 100, TreeID: 1001, SnapshotID: 5001,
		DocumentVersion: 3, LanguageID: 1, ParserVersion: 2,
		SourceText: "func 加法(甲, 乙) { return 甲; }\nfunc f() { return 1; }",
		Nodes: []LogicalNode{
			{NodeID: 100, TypeID: 1, StartByte: 0, EndByte: 48},
			{NodeID: 200, TypeID: 2, ParentID: 100, Name: "加法", StartByte: 0, EndByte: 28},
			{NodeID: 300, TypeID: 3, ParentID: 200, StartByte: 8, EndByte: 17},
			{NodeID: 301, TypeID: 4, ParentID: 300, Name: "甲", StartByte: 9, EndByte: 12},
			{NodeID: 302, TypeID: 4, ParentID: 300, Name: "乙", StartByte: 14, EndByte: 17},
			{NodeID: 400, TypeID: 5, ParentID: 200, StartByte: 19, EndByte: 28},
			{NodeID: 401, TypeID: 6, ParentID: 400, StartByte: 21, EndByte: 27},
			{NodeID: 500, TypeID: 2, ParentID: 100, Name: "f", StartByte: 29, EndByte: 48},
			{NodeID: 600, TypeID: 5, ParentID: 500, StartByte: 36, EndByte: 48},
			{NodeID: 601, TypeID: 8, ParentID: 600, Name: "1", StartByte: 44, EndByte: 45},
		},
	}
	data, err := Build(in)
	if err != nil {
		t.Fatal(err)
	}
	const wantLen = 850
	const wantSHA = "183846f613a9d67b661d1c9af85394a2b3f554662a621c29dde11d5fb6666e31"
	if len(data) != wantLen {
		t.Fatalf("len=%d want %d", len(data), wantLen)
	}
	got := fmt.Sprintf("%x", sha256.Sum256(data))
	if got != wantSHA {
		t.Fatalf("Build bytes changed: sha256=%s want %s", got, wantSHA)
	}
}

var buildSink []byte

func benchBuildInput(n int) *BuilderInput {
	nodes := make([]LogicalNode, 0, n+1)
	nodes = append(nodes, LogicalNode{NodeID: 1, TypeID: 1, StartByte: 0}) // File
	for i := 0; i < n; i++ {
		base := uint64(1000 + i*10)
		fnName := fmt.Sprintf("fn%d", i)
		nodes = append(nodes,
			LogicalNode{NodeID: base, TypeID: 2, ParentID: 1, Name: fnName},     // Function
			LogicalNode{NodeID: base + 1, TypeID: 3, ParentID: base},            // ParamList
			LogicalNode{NodeID: base + 2, TypeID: 4, ParentID: base + 1, Name: "a"}, // Param
			LogicalNode{NodeID: base + 3, TypeID: 5, ParentID: base},            // Block
			LogicalNode{NodeID: base + 4, TypeID: 6, ParentID: base + 3},        // Return
		)
	}
	return &BuilderInput{
		SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: 1,
		DocumentVersion: 1, SourceText: string(make([]byte, n*28)),
		Nodes: nodes,
	}
}

func BenchmarkBuild(b *testing.B) {
	for _, n := range []int{100, 1000, 10000} {
		in := benchBuildInput(n)
		b.Run(fmt.Sprintf("funcs=%d", n), func(b *testing.B) {
			b.ReportAllocs()
			var data []byte
			for i := 0; i < b.N; i++ {
				data, _ = Build(in)
			}
			buildSink = data
		})
	}
}
