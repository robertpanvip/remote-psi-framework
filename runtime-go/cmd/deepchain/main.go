// deepchain 是测试工具：生成一条指定深度的复合节点链 + 末端叶子，
// 用于验证 SnapshotTreeBuilder.toCompact 的迭代遍历不依赖 JVM 调用栈
// （超深嵌套不会 StackOverflow）。
package main

import (
	"flag"
	"fmt"
	"os"

	"remote-psi/runtime-go/snapshot"
)

func main() {
	depth := flag.Int("depth", 10000, "复合节点链深度")
	out := flag.String("out", "", "snapshot 输出目录（required）")
	snap := flag.Uint64("snapshot", 97001, "snapshot id")
	doc := flag.Uint64("document", 97002, "document id")
	flag.Parse()

	if *out == "" {
		fmt.Fprintln(os.Stderr, "-out is required")
		os.Exit(2)
	}

	// 源文本只需一个标识符给末端叶子；深链复合节点用显式 UTF16 偏移。
	src := "x"
	nodes := make([]snapshot.LogicalNode, 0, *depth+1)
	for i := 0; i < *depth; i++ {
		nodes = append(nodes, snapshot.LogicalNode{
			NodeID:        uint64(i + 1),
			TypeID:        2, // 复合
			Flags:         0, // 非叶子
			ParentID:      uint64(i), // 0 = 根
			StartUTF16:    0,
			EndUTF16:      1,
			ExplicitUTF16: true,
		})
	}
	nodes = append(nodes, snapshot.LogicalNode{
		NodeID:        uint64(*depth + 1),
		TypeID:        3, // 叶子 token
		Flags:         snapshot.FlagLeaf,
		ParentID:      uint64(*depth),
		Name:          "x",
		StartByte:     0,
		EndByte:       1,
		ExplicitUTF16: true,
	})

	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: 1, DocumentID: *doc, TreeID: 97003,
		SnapshotID: *snap, DocumentVersion: 1,
		SourceText: src, Nodes: nodes,
		LanguageID: snapshot.LanguageIDToy, ParserVersion: 1,
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "build:", err)
		os.Exit(1)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		fmt.Fprintln(os.Stderr, "sanity:", err)
		os.Exit(1)
	}
	path, err := snapshot.PublishAtomic(*out, *snap, data)
	if err != nil {
		fmt.Fprintln(os.Stderr, "publish:", err)
		os.Exit(1)
	}
	fmt.Printf("depth=%d nodes=%d path=%s\n", *depth, len(nodes), path)
}
