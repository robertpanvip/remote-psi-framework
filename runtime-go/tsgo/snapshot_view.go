package tsgo

// 本文件提供纯函数 BuildSnapshotBytes：把 TS token 树直接编码成 Snapshot 字节，
// 供 semantic.NewLocalTreeView 构造本地对象树（结构 op 零 IPC）使用。
//
// 与 Service.OpenDocument 的区别：OpenDocument 还会 PublishAtomic 落盘并拉起 LSP；
// 这里只做内存编码，不触碰现有 service 行为。两者共用同一份 token 树与编码口径。

import (
	"fmt"

	"remote-psi/runtime-go/snapshot"
)

// BuildSnapshotBytes 把 TypeScript 源码的 token 级 PSI 树编码成 Snapshot 字节。
// 真实 AST/语义仍在 tsc/tsgo 子进程；这里只投影 token 级结构（docs 三层边界）。
func BuildSnapshotBytes(src string, snapshotID, documentID, version uint64) ([]byte, error) {
	if src == "" {
		return nil, fmt.Errorf("tsgo: empty source")
	}
	parsed := ParseTokens(src)
	nodes := tsToLogical(parsed.Nodes)
	data, err := snapshot.Build(&snapshot.BuilderInput{
		SessionID:      documentID,
		DocumentID:     documentID,
		TreeID:         documentID,
		SnapshotID:     snapshotID,
		DocumentVersion: version,
		SourceText:     src,
		Nodes:          toSnapshotNodes(nodes),
		LanguageID:     LanguageIDTSGo,
		ParserVersion:  ParserVersionTSGo,
	})
	if err != nil {
		return nil, fmt.Errorf("tsgo: build snapshot: %w", err)
	}
	if err := snapshot.SanityCheck(data); err != nil {
		return nil, fmt.Errorf("tsgo: sanity check: %w", err)
	}
	return data, nil
}
