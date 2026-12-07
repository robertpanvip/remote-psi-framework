// gowriter 是跨进程集成测试中的"语言服务"进程：
// 解析源码 -> 构建不可变 Snapshot -> 原子发布 -> 输出期望值 JSON（供 Java 比对）。
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"strings"
	"unicode/utf16"

	"remote-psi/runtime-go/snapshot"
	"remote-psi/runtime-go/tree"
)

type expectedNode struct {
	NodeID   uint64 `json:"nodeId"`
	TypeID   uint32 `json:"typeId"`
	Name     string `json:"name"`
	Flags    uint32 `json:"flags"`
	ParentID uint64 `json:"parentId"`
	StartU16 uint32 `json:"startUtf16"`
	EndU16   uint32 `json:"endUtf16"`
	StartB   uint32 `json:"startByte"`
	EndB     uint32 `json:"endByte"`
}

type expectation struct {
	SessionID  uint64         `json:"sessionId"`
	DocumentID uint64         `json:"documentId"`
	TreeID     uint64         `json:"treeId"`
	SnapshotID uint64         `json:"snapshotId"`
	Version    uint64         `json:"version"`
	LanguageID uint32         `json:"languageId"`
	ParserVer  uint32         `json:"parserVersion"`
	SourceLen  uint32         `json:"sourceLenBytes"`
	SourceU16  uint32         `json:"sourceUtf16Length"`
	RootID     uint64         `json:"rootNodeId"`
	Nodes      []expectedNode `json:"nodes"`
	Snapshot   string         `json:"snapshotPath"`
}

func main() {
	src := flag.String("src", "func add(a, b) { return a; }", "source text (UTF-8)")
	srcFile := flag.String("srcfile", "", "read source text from file (overrides -src)")
	out := flag.String("out", "", "snapshot output path (required)")
	sid := flag.Uint64("session", 1, "session id")
	doc := flag.Uint64("document", 100, "document id")
	tid := flag.Uint64("tree", 1001, "tree id")
	snap := flag.Uint64("snapshot", 5001, "snapshot id")
	ver := flag.Uint64("version", 1, "document version")
	lang := flag.Uint("language", 1, "language id (typeId namespace)")
	pver := flag.Uint("parser-version", 1, "parser version")
	flag.Parse()

	if *out == "" {
		fmt.Fprintln(os.Stderr, "-out is required")
		os.Exit(2)
	}
	if *srcFile != "" {
		b, err := os.ReadFile(*srcFile)
		if err != nil {
			fmt.Fprintln(os.Stderr, "read srcfile:", err)
			os.Exit(1)
		}
		*src = strings.TrimRight(string(b), "\n") // 去掉末尾换行，避免多余空白 token
	}

	parsed := tree.Parse(*src)
	// 把 tree.LogicalNodeLite 转成 snapshot.LogicalNode
	lnodes := make([]snapshot.LogicalNode, 0, len(parsed.Nodes))
	for _, n := range parsed.Nodes {
		lnodes = append(lnodes, snapshot.LogicalNode{
			NodeID: n.NodeID, TypeID: n.TypeID, Flags: n.Flags,
			ParentID: n.ParentID, Name: n.Name,
			StartByte: n.StartByte, EndByte: n.EndByte,
		})
	}

	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: *sid, DocumentID: *doc, TreeID: *tid,
		SnapshotID: *snap, DocumentVersion: *ver,
		SourceText: *src, Nodes: lnodes,
		LanguageID: uint32(*lang), ParserVersion: uint32(*pver),
	})
	if err != nil {
		fmt.Fprintln(os.Stderr, "build:", err)
		os.Exit(1)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		fmt.Fprintln(os.Stderr, "sanity:", err)
		os.Exit(1)
	}

	// 写到临时路径再原子 rename（模拟真实发布流程）
	dir := *out
	if err := os.MkdirAll(dir, 0o755); err != nil {
		fmt.Fprintln(os.Stderr, "mkdir:", err)
		os.Exit(1)
	}
	finalPath, err := snapshot.PublishAtomic(dir, *snap, data)
	if err != nil {
		fmt.Fprintln(os.Stderr, "publish:", err)
		os.Exit(1)
	}

	// 从实际写入的二进制读取 UTF16/flags，确保期望值与文件内容一致（权威）
	hdr, err := snapshot.DecodeHeader(data)
	if err != nil {
		fmt.Fprintln(os.Stderr, "decode header:", err)
		os.Exit(1)
	}
	exp := expectation{
		SessionID: *sid, DocumentID: *doc, TreeID: *tid,
		SnapshotID: *snap, Version: *ver,
		LanguageID: hdr.LanguageID, ParserVer: hdr.ParserVersion,
		SourceLen: uint32(len([]byte(*src))),
		SourceU16: uint32(len(utf16.Encode([]rune(*src)))),
		RootID: parsed.Nodes[0].NodeID,
		Snapshot: finalPath,
	}
	for i := uint64(0); i < hdr.NodeTableCount; i++ {
		off := hdr.NodeTableOffset + i*uint64(snapshot.NodeRecordSize)
		rec, derr := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if derr != nil {
			fmt.Fprintln(os.Stderr, "decode node:", derr)
			os.Exit(1)
		}
		// name 从 string table 读取
		name := ""
		if rec.NameLength > 0 {
			no := hdr.StringTableOffset + uint64(rec.NameOffset)
			name = string(data[no : no+uint64(rec.NameLength)])
		}
		// parentId 从 parentIndex 反查（根节点为 0）
		parentID := uint64(0)
		if rec.ParentIndex != snapshot.InvalidIndex {
			poff := hdr.NodeTableOffset + rec.ParentIndex*uint64(snapshot.NodeRecordSize)
			pre, _ := snapshot.DecodeNode(data[poff : poff+uint64(snapshot.NodeRecordSize)])
			parentID = pre.NodeID
		}
		exp.Nodes = append(exp.Nodes, expectedNode{
			NodeID: rec.NodeID, TypeID: rec.TypeID, Name: name,
			Flags: rec.Flags, ParentID: parentID,
			StartU16: rec.StartUTF16, EndU16: rec.EndUTF16,
			StartB: rec.StartByte, EndB: rec.EndByte,
		})
	}
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	if err := enc.Encode(exp); err != nil {
		fmt.Fprintln(os.Stderr, "json:", err)
		os.Exit(1)
	}
}
