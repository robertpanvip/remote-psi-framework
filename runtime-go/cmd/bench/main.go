// bench 测量 Snapshot 构建/写入与节点规模的关系，为性能报告提供真实数据。
package main

import (
	"fmt"
	"strings"
	"time"

	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

func main() {
	sizes := []int{10_000, 100_000, 500_000}
	for _, n := range sizes {
		// 构造 n 个函数声明的源码
		var b strings.Builder
		for i := 0; i < n; i++ {
			fmt.Fprintf(&b, "func fn%d(a, b) { return a; }\n", i)
		}
		src := b.String()

		t0 := time.Now()
		parsed := tree.Parse(src)
		t1 := time.Now()

		lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
		for _, nd := range parsed.Nodes {
			lnodes = append(lnodes, snapshot.LogicalNode{
				NodeID: nd.NodeID, TypeID: nd.TypeID, Flags: nd.Flags,
				ParentID: nd.ParentID, Name: nd.Name,
				StartByte: nd.StartByte, EndByte: nd.EndByte,
			})
		}
		data, err := snapshot.Build(&snapshot.BuilderInput{
			SessionID: 1, DocumentID: 1, TreeID: 1, SnapshotID: 1,
			DocumentVersion: 1, SourceText: src, Nodes: lnodes,
		})
		if err != nil {
			panic(err)
		}
		t2 := time.Now()

		// 模拟读取：遍历所有节点并读 nodeId + nameOffset
		sink := uint64(0)
		for i := uint64(0); i < uint64(len(parsed.Nodes)); i++ {
			off := uint64(snapshot.HeaderSize) + i*uint64(snapshot.NodeRecordSize)
			rec, _ := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
			sink += rec.NodeID
		}
		t3 := time.Now()

		fmt.Printf("nodes=%-8d sourceBytes=%-10d snapshotBytes=%-10d parse=%-8v build=%-8v scan=%-8v sink=%d\n",
			len(parsed.Nodes), len(src), len(data), t1.Sub(t0), t2.Sub(t1), t3.Sub(t2), sink%1000)
	}
}
