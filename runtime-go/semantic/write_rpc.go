// Package semantic — 写操作 RPC 契约 + 换代流程。
//
// 架构边界（用户锁定 2026-12-08）：
//   - 读操作（byId）：纯整数，走 SPSC 环；结构/语义查询在本地对象树短路。
//   - 写操作（rename/edit）：**绝不进 byId 环**——字符串(newName)和文本编辑不能
//     塞进纯整数协议。写走独立的 RPC 通道（WriteRpcClient），由权威侧应用编辑、
//     产生新 Snapshot，然后整体换代。
//   - 换代以 (snapshotId, documentVersion, generation) 三元组为身份；任何一代的
//     LocalTreeView（结构）+ Table（符号）+ ProjectIndex（跨文档）必须整体替换，
//     旧代引用随即失效，绝不并存混用。
package semantic

import (
	"errors"
	"fmt"
	"sync"
	"sync/atomic"
)

// WriteRequest 是一次写请求的输入。newName 仅 rename 用；edit 用 edits。
// TextEdit 复用 symbol.go 中已有的定义（字段与 document.TextEdit / Kotlin 对齐）。
type WriteRequest struct {
	DocumentID uint64
	SnapshotID uint64 // 请求基于哪一代发起（乐观并发：换代后过期请求被拒绝）
	Version    uint64
	// Rename
	DefNodeID uint64
	NewName   string
	// 直接编辑（preferred when edits != nil）
	Edits []TextEdit
}

// WriteResult 是写操作的返回。Edits 是权威侧实际应用的编辑（供本地镜像）。
// 新 Snapshot 由权威侧发布；调用方拿 NewSnapshotID/NewVersion 后重建视图并换代。
type WriteResult struct {
	Edits          []TextEdit
	NewSnapshotID  uint64
	NewVersion     uint64
	Generation     uint64
	Accepted       bool   // false 表示被乐观并发拒绝（请求基于的 SnapshotID 已过期）
	RejectReason   string
}

// WriteRpcClient 是写操作的 RPC 契约（与 byId 读环完全分离）。
// 实现方必须异步/非 EDT 阻塞；所有结果携带新一代身份，调用方据此换代。
type WriteRpcClient interface {
	Rename(req WriteRequest) (WriteResult, error)
	ApplyEdits(req WriteRequest) (WriteResult, error)
}

// ErrStaleGeneration 表示写请求基于的 SnapshotID 已过期。
var ErrStaleGeneration = errors.New("write request based on stale snapshot generation")

// Generation 是一代完整状态：结构对象树 + 符号表 + 跨文档索引的身份绑定。
// 换代时整体替换，不允许三者来自不同代。
type Generation struct {
	SnapshotID     uint64
	DocumentVersion uint64
	View           *LocalTreeView
	Table          *Table
	Generation     uint64 // 源自 ProjectIndex 的换代号
}

// SnapshotRenewer 管理读视图的换代。绑定是原子的：要么整代可见，要么都不可见，
// 杜绝"新树 + 旧符号表"的撕裂状态。
type SnapshotRenewer struct {
	mu      sync.Mutex
	current atomic.Pointer[Generation]
	// onGeneration 可选：换代后回调（如通知 ByIdClient 重新 BindLocalTree）。
	onGeneration func(*Generation)
}

// NewSnapshotRenewer 构造换代管理器。
func NewSnapshotRenewer(onGeneration func(*Generation)) *SnapshotRenewer {
	return &SnapshotRenewer{onGeneration: onGeneration}
}

// Install 原子安装新一代。构造 Generation 时应把 View.BindSymbols(Table) 一并设好，
// 保证一次 Install 后结构查询与语义查询看到同一代数据。
func (r *SnapshotRenewer) Install(g *Generation) error {
	if g == nil || g.View == nil {
		return fmt.Errorf("renewer: nil generation/view")
	}
	if g.Table != nil {
		g.View.BindSymbols(g.Table)
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	r.current.Store(g)
	if r.onGeneration != nil {
		r.onGeneration(g)
	}
	return nil
}

// Current 返回当前代（可能为 nil）。
func (r *SnapshotRenewer) Current() *Generation { return r.current.Load() }

// ApplyWrite 是把一次写结果落地的便捷方法：校验新一代身份、构造并 Install 新代。
// newView/newTable 由调用方用新 Snapshot 构建（权威侧 reparse 后投影）。
func (r *SnapshotRenewer) ApplyWrite(res WriteResult, newView *LocalTreeView, newTable *Table, projectGen uint64) error {
	if !res.Accepted {
		if res.RejectReason != "" {
			return fmt.Errorf("write rejected: %s", res.RejectReason)
		}
		return ErrStaleGeneration
	}
	cur := r.current.Load()
	if cur != nil && res.NewSnapshotID == 0 {
		return fmt.Errorf("write result missing new snapshot id")
	}
	if newView == nil || newView.SnapshotID() != res.NewSnapshotID {
		return fmt.Errorf("new view snapshotID %d != result %d",
			newView.SnapshotID(), res.NewSnapshotID)
	}
	return r.Install(&Generation{
		SnapshotID: res.NewSnapshotID, DocumentVersion: res.NewVersion,
		View: newView, Table: newTable, Generation: projectGen,
	})
}

// ── 契约的默认实现：NOOP（保证零阻塞、可跑通）───────────────────────────

// NoopWriteRpcClient 是 WriteRpcClient 的空实现：不应用任何编辑，返回拒绝。
// 真实控制通道接入前用它占位，保证写路径不会误入 byId 读环。
type NoopWriteRpcClient struct{}

func (NoopWriteRpcClient) Rename(req WriteRequest) (WriteResult, error) {
	return WriteResult{Accepted: false, RejectReason: "no WriteRpcClient wired"}, nil
}

func (NoopWriteRpcClient) ApplyEdits(req WriteRequest) (WriteResult, error) {
	return WriteResult{Accepted: false, RejectReason: "no WriteRpcClient wired"}, nil
}

// LocalWriteRpcClient 是用 Go 权威符号表在本地生成 TextEdit 的契约实现。
// 它不直接改文档（写仍由权威侧发布新 Snapshot），只产出"应应用的编辑"，
// 供上层经真实通道提交；这样写逻辑在 Go 侧可单测，且不碰 byId 读环。
type LocalWriteRpcClient struct {
	tableFor func(docID, snapshotID uint64) *Table
}

// NewLocalWriteRpcClient 基于一个按 (docId,snapshotId) 取符号表的函数构造。
func NewLocalWriteRpcClient(tableFor func(docID, snapshotID uint64) *Table) *LocalWriteRpcClient {
	return &LocalWriteRpcClient{tableFor: tableFor}
}

func (c *LocalWriteRpcClient) Rename(req WriteRequest) (WriteResult, error) {
	t := c.tableFor(req.DocumentID, req.SnapshotID)
	if t == nil {
		return WriteResult{Accepted: false, RejectReason: "no symbol table for generation"}, nil
	}
	edits, err := t.Rename(req.DefNodeID, req.NewName)
	if err != nil {
		return WriteResult{}, err
	}
	// 本地实现不自行发布 Snapshot：交给上层通道，故此处返回未接受、仅携带 edits。
	return WriteResult{Edits: edits, Accepted: false, RejectReason: "edits produced; submit via control channel"}, nil
}

func (c *LocalWriteRpcClient) ApplyEdits(req WriteRequest) (WriteResult, error) {
	if len(req.Edits) == 0 {
		return WriteResult{Accepted: false, RejectReason: "empty edits"}, nil
	}
	return WriteResult{Edits: req.Edits, Accepted: false, RejectReason: "edits produced; submit via control channel"}, nil
}
