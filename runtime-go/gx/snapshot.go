// Package gx 把 gox-core 的统一 GX 核心（gxcore）桥接成本 framework 的
// Snapshot + 语义表，使 .gx 语言走通 byId 本地对象树链路（languageId=6）。
//
// 职责边界（与 simplelang/toml/json adapter 同款）：
//   - 结构层：gxcore.Parse → []snapshot.LogicalNode → snapshot.Build。
//   - 语义层：gxcore.Analyze → semantic.Table（精确边 refToDef/defToRefs）。
//   - 不改 gxcore 的任何行为；不改 framework 的 Snapshot ABI。
//   - nodeId 由 gxcore 用与 framework 相同的 FNV 结构路径算法生成，直接透传。
package gx

import (
	"fmt"

	gxcore "github.com/robertpanvip/gox-core/pkg/gxcore"
	"remote-psi/runtime-go/snapshot"
)

// LanguageIDGX 是 GX 在 ABI v2 Header 中的身份。
// 1=toy、2=tsgo、3=simplelang、4=TOML、5=JSON，这里分配 6。
const LanguageIDGX uint32 = 6

// ParserVersionGX 随 gxcore AST 结构变化递增，用于消费方失效缓存。
const ParserVersionGX uint32 = 1

// BuildSnapshotBytes 把 GX 源码解析成 framework Snapshot 字节。
// 产物可直接喂给 semantic.NewLocalTreeView，走结构 op 本地短路（零 IPC）。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	ast := gxcore.Parse(src)
	if ast == nil || ast.Size() == 0 {
		return nil, fmt.Errorf("gx: empty AST")
	}
	nodes := make([]snapshot.LogicalNode, 0, ast.Size())
	// gxcore.Nodes 已是前序（add 顺序即前序，父先于子）；按顺序转 LogicalNode。
	for i := range ast.Nodes {
		n := &ast.Nodes[i]
		flags := uint32(0)
		if n.Named {
			flags |= 2 // flagNamed，与 framework 约定一致
		}
		if len(n.Children) == 0 {
			// 叶子判定：JSX/模板等复合节点即使无子也非 token 叶子，但 framework
			// 的 flagLeaf 只影响消费提示，这里按"无子即叶"保守标注。
			flags |= 1 // flagLeaf
		}
		parentID := uint64(0)
		if n.Parent >= 0 {
			parentID = uint64(ast.Nodes[n.Parent].ID)
		}
		nodes = append(nodes, snapshot.LogicalNode{
			NodeID: uint64(n.ID), TypeID: uint32(n.Kind), Flags: flags,
			ParentID: parentID, Name: n.Name,
			StartByte: uint32(n.Start), EndByte: uint32(n.End),
			StartUTF16: uint32(n.StartUTF16), EndUTF16: uint32(n.EndUTF16),
			ExplicitUTF16: true,
		})
	}
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID: documentID, DocumentID: documentID, TreeID: documentID,
		SnapshotID: snapshotID, DocumentVersion: version,
		SourceText: src, Nodes: nodes,
		LanguageID: LanguageIDGX, ParserVersion: ParserVersionGX,
	})
	if err != nil {
		return nil, fmt.Errorf("gx: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("gx: snapshot sanity: %w", err)
	}
	return data, nil
}
