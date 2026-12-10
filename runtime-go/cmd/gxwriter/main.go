// gxwriter 是阶段 4 平台测试的「GX 语言服务」进程：
// 用 gxcore.Parse 解析 GX 源码 → 构建 languageId=6 的 Snapshot → 原子发布 →
// 输出 gxcore AST 期望值 JSON（供 Java 平台测试对拍原生 PSI 树）。
//
// 与 gowriter 的区别：typeId 直接使用 gxcore.NodeKind（GX 命名空间），
// 且区间来自 gxcore AST 的 UTF-8/UTF-16 偏移（权威，非 tree.Parse 近似）。
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"strings"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/gx"
	"remote-psi/runtime-go/snapshot"
)

type expectedNode struct {
	NodeID        uint64 `json:"nodeId"`
	TypeID        uint32 `json:"typeId"`
	TypeName      string `json:"typeName"`
	Name          string `json:"name"`
	Flags         uint32 `json:"flags"`
	ParentID      uint64 `json:"parentId"`
	StartU16      uint32 `json:"startUtf16"`
	EndU16        uint32 `json:"endUtf16"`
	StartB        uint32 `json:"startByte"`
	EndB          uint32 `json:"endByte"`
	IsDeclaration bool   `json:"isDeclaration"`
	Named         bool   `json:"named"`
}

type expectation struct {
	DocumentID uint64         `json:"documentId"`
	SnapshotID uint64         `json:"snapshotId"`
	Version    uint64         `json:"version"`
	LanguageID uint32         `json:"languageId"`
	ParserVer  uint32         `json:"parserVersion"`
	RootID     uint64         `json:"rootNodeId"`
	Snapshot   string         `json:"snapshotPath"`
	Nodes      []expectedNode `json:"nodes"`
}

func main() {
	src := flag.String("src", "package main\nfunc add(a int, b int) int { return a; }", "GX source text")
	srcFile := flag.String("srcfile", "", "read source from file (overrides -src)")
	out := flag.String("out", "", "snapshot output dir (required)")
	doc := flag.Uint64("document", 6001, "document id")
	snap := flag.Uint64("snapshot", 60001, "snapshot id")
	ver := flag.Uint64("version", 1, "document version")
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
		*src = strings.TrimRight(string(b), "\n")
	}

	ast := gxcore.Parse(*src)
	if ast == nil || ast.Size() == 0 {
		fmt.Fprintln(os.Stderr, "empty GX AST")
		os.Exit(1)
	}
	data, err := gx.BuildSnapshotBytes(*src, *snap, *doc, *ver)
	if err != nil {
		fmt.Fprintln(os.Stderr, "build snapshot:", err)
		os.Exit(1)
	}
	if err := os.MkdirAll(*out, 0o755); err != nil {
		fmt.Fprintln(os.Stderr, "mkdir:", err)
		os.Exit(1)
	}
	path, err := snapshot.PublishAtomic(*out, *snap, data)
	if err != nil {
		fmt.Fprintln(os.Stderr, "publish:", err)
		os.Exit(1)
	}
	hdr, err := snapshot.DecodeHeader(data)
	if err != nil {
		fmt.Fprintln(os.Stderr, "decode header:", err)
		os.Exit(1)
	}

	exp := expectation{
		DocumentID: *doc, SnapshotID: *snap, Version: *ver,
		LanguageID: hdr.LanguageID, ParserVer: hdr.ParserVersion,
		RootID: uint64(ast.Nodes[0].ID), Snapshot: path,
	}
	for i := range ast.Nodes {
		n := &ast.Nodes[i]
		flags := uint32(0)
		if n.Named {
			flags |= 2
		}
		if len(n.Children) == 0 {
			flags |= 1
		}
		parentID := uint64(0)
		if n.Parent >= 0 {
			parentID = uint64(ast.Nodes[n.Parent].ID)
		}
		exp.Nodes = append(exp.Nodes, expectedNode{
			NodeID: uint64(n.ID), TypeID: uint32(n.Kind), TypeName: n.Kind.String(),
			Name: n.Name, Flags: flags, ParentID: parentID,
			StartU16: uint32(n.StartUTF16), EndU16: uint32(n.EndUTF16),
			StartB: uint32(n.Start), EndB: uint32(n.End),
			IsDeclaration: n.IsDeclaration, Named: n.Named,
		})
	}
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	if err := enc.Encode(exp); err != nil {
		fmt.Fprintln(os.Stderr, "json:", err)
		os.Exit(1)
	}
}
