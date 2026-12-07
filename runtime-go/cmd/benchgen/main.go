// benchgen 生成 PSI 查询 Benchmark 用的合成 Snapshot（整改 P1-4）。
//
// 两种树形态：
//   - fanout：根节点（nodeId=1）+ N 个叶子兄弟（高 fanout 场景）
//   - chain：深度为 N 的单链（深层嵌套场景）；nodeId j 覆盖前 j 段文本，
//     父区间 ⊇ 子区间，仅链尾叶子带 FLAG_LEAF
//
// 规模由 -n 控制（1k / 10k / 100k）。叶子文本在 sourceText 中均摊分布，
// 保证 findElementAt 可测。
package main

import (
	"flag"
	"fmt"
	"os"

	"remote-psi/runtime-go/snapshot"
)

func main() {
	shape := flag.String("shape", "fanout", "tree shape: fanout | chain")
	n := flag.Int("n", 1000, "node count")
	out := flag.String("out", "", "snapshot dir (required)")
	snap := flag.Uint64("snapshot", 7001, "snapshot id")
	flag.Parse()

	if *out == "" {
		fmt.Fprintln(os.Stderr, "-out is required")
		os.Exit(2)
	}
	if *n < 1 {
		fmt.Fprintln(os.Stderr, "-n must be >= 1")
		os.Exit(2)
	}

	// sourceText：每段 8 字节，形如 "v000000 v000001 ..."。
	var src []byte
	var nodes []snapshot.LogicalNode
	makeNode := func(id uint64, typeID uint32, flags uint32, parent uint64, sB, eB uint32) snapshot.LogicalNode {
		return snapshot.LogicalNode{
			NodeID: id, TypeID: typeID, Flags: flags, ParentID: parent,
			StartByte: sB, EndByte: eB,
		}
	}
	segText := func(i int) []byte {
		return []byte(fmt.Sprintf("v%06d ", i))
	}
	for i := 0; i < *n; i++ {
		src = append(src, segText(i)...)
	}
	total := uint32(len(src))

	if *shape == "fanout" {
		// 根 nodeId=1 覆盖全部文本；叶子 nodeId 2..n+1，各覆盖一段。
		// 区间为半开 [start, end)，与 NodeRecord 协议一致。
		nodes = append(nodes, makeNode(1, 2, 0, 0, 0, total))
		for i := 0; i < *n; i++ {
			s := uint32(i * 8)
			nodes = append(nodes, makeNode(uint64(i+2), 2, 1, 1, s, s+8))
		}
	} else {
		// chain：spine（nodeId 1..d，parent 链，区间 [0,total)）+ 其余节点作为
		// 均匀挂在 spine 各级的叶子（段区间 [i*8, i*8+8)）。
		// 深度封顶 4000（< Validator 的 MAX_TREE_DEPTH=4096），n 超出部分体现在
		// 同级叶子数量上——真实语法树深度有界，深链代价由 getParent(hops=depth) 体现。
		const maxSpine = 4000
		d := *n / 2
		if d > maxSpine {
			d = maxSpine
		}
		for j := 1; j <= d; j++ {
			parent := uint64(0)
			if j > 1 {
				parent = uint64(j - 1)
			}
			nodes = append(nodes, makeNode(uint64(j), 2, 0, parent, 0, total))
		}
		nextID := uint64(d + 1)
		for i := d; i < *n; i++ {
			s := uint32(i * 8)
			nodes = append(nodes, makeNode(nextID, 2, 1, uint64(i%d)+1, s, s+8))
			nextID++
		}
	}

	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: 7, DocumentID: 700, TreeID: 7001,
		SnapshotID: *snap, DocumentVersion: 1,
		SourceText: string(src), Nodes: nodes,
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "build:", err)
		os.Exit(1)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		fmt.Fprintln(os.Stderr, "sanity:", err)
		os.Exit(1)
	}
	if _, err := snapshot.PublishAtomic(*out, *snap, data); err != nil {
		fmt.Fprintln(os.Stderr, "publish:", err)
		os.Exit(1)
	}
	fmt.Printf("generated %s n=%d -> %s/snapshot-%d.bin (%d bytes)\n",
		*shape, *n, *out, *snap, len(data))
}
