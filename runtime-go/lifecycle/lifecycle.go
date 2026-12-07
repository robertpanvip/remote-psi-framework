// Package lifecycle 管理不可变 Snapshot 的版本与生命周期：
// Lease（ACQUIRE/RELEASE）、会话心跳、超时清理、乱序丢弃、崩溃恢复（孤儿 .tmp 清理）。
//
// 设计要点（与 docs/04-Snapshot生命周期设计.md 一致）：
//   - Go 侧是版本与租约的权威；Kotlin 侧只读当前版本指针并协作式释放租约。
//   - 时间使用逻辑时钟 tick（单调递增），由控制通道显式推进，保证测试确定性；
//     真实部署可把 Tick 换成单调 wall clock，语义不变。
//   - 当前版本永不因 lease=0 被回收；旧版本 lease 归零即回收。
//   - 所有状态受 mu 保护，可被多 Reader 并发访问。
package lifecycle

import (
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
)

const (
	// DefaultLeaseTimeoutTicks 会话心跳超时阈值（逻辑 tick）。
	DefaultLeaseTimeoutTicks int64 = 5
)

// SnapshotMeta 是单个已发布 Snapshot 的可观测状态。
type SnapshotMeta struct {
	SnapshotID uint64 `json:"snapshotId"`
	DocumentID uint64 `json:"documentId"`
	TreeID     uint64 `json:"treeId"`
	Version    uint64 `json:"version"`
	Path       string `json:"path"`
	Leases     int    `json:"leases"`
	IsCurrent  bool   `json:"isCurrent"`
}

// SessionMeta 是会话的可观测状态。
type SessionMeta struct {
	SessionID uint64   `json:"sessionId"`
	LastSeen  int64    `json:"lastSeen"`
	Clock     int64    `json:"clock"`
	Held      []uint64 `json:"held"`
}

type snapshotState struct {
	meta    SnapshotMeta
	holders map[uint64]bool // 持有该快照的 sessionId 集合（避免重复 acquire 计数）
}

type sessionState struct {
	id       uint64
	lastSeen int64
	held     map[uint64]bool // 该会话持有的 snapshotId 集合
}

// Registry 是版本与租约的权威表。
type Registry struct {
	mu           sync.Mutex
	clock        int64
	leaseTimeout int64
	sessions     map[uint64]*sessionState
	snapshots    map[uint64]*snapshotState
	current      map[uint64]uint64 // documentId -> 当前 snapshotId
	maxVersion   map[uint64]uint64 // documentId -> 已见最大 version（乱序丢弃依据）
	reclaimed    []uint64
	discarded    []uint64
}

func NewRegistry(leaseTimeout int64) *Registry {
	if leaseTimeout <= 0 {
		leaseTimeout = DefaultLeaseTimeoutTicks
	}
	return &Registry{
		leaseTimeout: leaseTimeout,
		sessions:     make(map[uint64]*sessionState),
		snapshots:    make(map[uint64]*snapshotState),
		current:      make(map[uint64]uint64),
		maxVersion:   make(map[uint64]uint64),
	}
}

// Tick 推进逻辑时钟并返回新值。
func (r *Registry) Tick() int64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.clock++
	return r.clock
}

// Clock 返回当前逻辑时钟。
func (r *Registry) Clock() int64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.clock
}

// RegisterSession 注册会话（首次）并刷新心跳。
func (r *Registry) RegisterSession(sessionID uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.ensureSessionLocked(sessionID)
}

// Heartbeat 刷新会话心跳（会话不存在则创建）。
func (r *Registry) Heartbeat(sessionID uint64) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.ensureSessionLocked(sessionID)
}

func (r *Registry) ensureSessionLocked(sessionID uint64) {
	s := r.sessions[sessionID]
	if s == nil {
		s = &sessionState{id: sessionID, held: make(map[uint64]bool)}
		r.sessions[sessionID] = s
	}
	s.lastSeen = r.clock
}

// Publish 发布一个新 Snapshot 并设为该 Document 的当前版本。
// 返回 (accepted, error)：乱序 version（<= 已见最大）被拒绝并记入 discarded。
func (r *Registry) Publish(sessionID, docID, treeID, snapID, version uint64, path string) (bool, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.ensureSessionLocked(sessionID) // 发布隐含一次会话活跃

	if prev, ok := r.maxVersion[docID]; ok && version <= prev {
		r.discarded = append(r.discarded, snapID)
		return false, fmt.Errorf("stale version %d <= %d; snapshot %d discarded", version, prev, snapID)
	}
	if _, exists := r.snapshots[snapID]; exists {
		return false, fmt.Errorf("duplicate snapshotId %d", snapID)
	}

	// 旧版本降级为非当前
	if oldID, ok := r.current[docID]; ok {
		if s := r.snapshots[oldID]; s != nil {
			s.meta.IsCurrent = false
		}
	}

	r.snapshots[snapID] = &snapshotState{
		meta: SnapshotMeta{
			SnapshotID: snapID, DocumentID: docID, TreeID: treeID,
			Version: version, Path: path, Leases: 0, IsCurrent: true,
		},
		holders: make(map[uint64]bool),
	}
	r.current[docID] = snapID
	r.maxVersion[docID] = version

	// 发布后，旧版本 lease=0 的可立即回收
	r.reclaimUnreferencedLocked(docID)
	return true, nil
}

// Acquire 为会话增加一个快照租约（同一会话重复 acquire 幂等）。
func (r *Registry) Acquire(sessionID, snapID uint64) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.ensureSessionLocked(sessionID)
	s := r.snapshots[snapID]
	if s == nil {
		return fmt.Errorf("unknown snapshot %d", snapID)
	}
	if s.holders[sessionID] {
		return nil
	}
	s.holders[sessionID] = true
	s.meta.Leases++
	r.sessions[sessionID].held[snapID] = true
	return nil
}

// Release 释放会话对快照的租约；租约归零且非当前版本时立即回收。
func (r *Registry) Release(sessionID, snapID uint64) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.snapshots[snapID]
	if s == nil || !s.holders[sessionID] {
		return nil // 已回收或未持有：幂等
	}
	delete(s.holders, sessionID)
	s.meta.Leases--
	if sess := r.sessions[sessionID]; sess != nil {
		delete(sess.held, snapID)
	}
	if s.meta.Leases <= 0 && !s.meta.IsCurrent {
		r.reclaimLocked(snapID)
	}
	return nil
}

// ReclaimExpired 清理心跳超时的会话：释放其全部租约并回收满足条件的快照。
// 返回被清理的 sessionId 列表。
func (r *Registry) ReclaimExpired() []uint64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	var expired []uint64
	for id, s := range r.sessions {
		if r.clock-s.lastSeen > r.leaseTimeout {
			expired = append(expired, id)
		}
	}
	sort.Slice(expired, func(i, j int) bool { return expired[i] < expired[j] })
	for _, sid := range expired {
		sess := r.sessions[sid]
		for snapID := range sess.held {
			if snap := r.snapshots[snapID]; snap != nil && snap.holders[sid] {
				delete(snap.holders, sid)
				snap.meta.Leases--
				if snap.meta.Leases <= 0 && !snap.meta.IsCurrent {
					r.reclaimLocked(snapID)
				}
			}
		}
		delete(r.sessions, sid)
	}
	return expired
}

func (r *Registry) reclaimLocked(snapID uint64) {
	if _, ok := r.snapshots[snapID]; !ok {
		return
	}
	for _, sess := range r.sessions {
		delete(sess.held, snapID)
	}
	delete(r.snapshots, snapID)
	r.reclaimed = append(r.reclaimed, snapID)
}

func (r *Registry) reclaimUnreferencedLocked(docID uint64) {
	cur := r.current[docID]
	for id, s := range r.snapshots {
		if s.meta.DocumentID == docID && id != cur && s.meta.Leases <= 0 {
			r.reclaimLocked(id)
		}
	}
}

// IsCurrent 判断快照是否仍为当前版本。
func (r *Registry) IsCurrent(snapID uint64) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.snapshots[snapID]
	return s != nil && s.meta.IsCurrent
}

// ShouldDiscard 判断一个携带 version 的迟到语义结果是否应被丢弃。
func (r *Registry) ShouldDiscard(docID, version uint64) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	max, ok := r.maxVersion[docID]
	return ok && version < max
}

// CurrentSnapshot 返回文档当前 snapshotId。
func (r *Registry) CurrentSnapshot(docID uint64) (uint64, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	id, ok := r.current[docID]
	return id, ok
}

// SnapshotMetaOf 返回单个快照状态快照（不存在返回 false）。
func (r *Registry) SnapshotMetaOf(snapID uint64) (SnapshotMeta, bool) {
	r.mu.Lock()
	defer r.mu.Unlock()
	s := r.snapshots[snapID]
	if s == nil {
		return SnapshotMeta{}, false
	}
	return s.meta, true
}

// SnapshotsView 返回全部存活快照（按 snapshotId 排序），用于测试可观测性。
func (r *Registry) SnapshotsView() []SnapshotMeta {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]SnapshotMeta, 0, len(r.snapshots))
	for _, s := range r.snapshots {
		out = append(out, s.meta)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].SnapshotID < out[j].SnapshotID })
	return out
}

// SessionsView 返回全部活跃会话（按 sessionId 排序）。
func (r *Registry) SessionsView() []SessionMeta {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]SessionMeta, 0, len(r.sessions))
	for _, s := range r.sessions {
		held := make([]uint64, 0, len(s.held))
		for id := range s.held {
			held = append(held, id)
		}
		sort.Slice(held, func(i, j int) bool { return held[i] < held[j] })
		out = append(out, SessionMeta{SessionID: s.id, LastSeen: s.lastSeen, Clock: r.clock, Held: held})
	}
	sort.Slice(out, func(i, j int) bool { return out[i].SessionID < out[j].SessionID })
	return out
}

func (r *Registry) Reclaimed() []uint64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]uint64(nil), r.reclaimed...)
}

func (r *Registry) Discarded() []uint64 {
	r.mu.Lock()
	defer r.mu.Unlock()
	return append([]uint64(nil), r.discarded...)
}

// CleanupOrphans 删除目录中残留的 .tmp 半成品快照（发布中途崩溃的孤儿）。
// 已发布的 .bin 一律保留，确保 Kotlin 侧崩溃后仍可读。
func CleanupOrphans(dir string) ([]string, error) {
	entries, err := os.ReadDir(dir)
	if err != nil {
		if os.IsNotExist(err) {
			return nil, nil
		}
		return nil, err
	}
	var removed []string
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".tmp") {
			continue
		}
		p := filepath.Join(dir, e.Name())
		if err := os.Remove(p); err != nil {
			return nil, err
		}
		removed = append(removed, p)
	}
	sort.Strings(removed)
	return removed, nil
}
