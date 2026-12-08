// Package semantic — Go 侧结构投影（本地树视图）。
//
// 设计澄清：这不是"第二棵树 / 影子树"。
//   - Snapshot 本身由 Go parser 生成并发布，NodeTable 已含
//     parent / firstChild / nextSibling 的紧凑下标（snapshot.NodeRecord）。
//   - 本视图只是给这份已有字节加一个 nodeId→index 索引与 O(1) 导航方法，
//     零拷贝、不写共享内存、不经 SPSC 环。
//   - 换代以 SnapshotID 为准：视图一经构造即不可变，换代时整体替换引用，
//     旧视图不会被并存使用（调用方按 SnapshotID() 比对后替换）。
//
// 归属边界（与用户锁定架构一致）：
//   - 结构查询（parent/children/sibling/type/range）→ 本地视图，零 IPC；
//   - 语义查询（resolve/references/isReferenceTo）→ 仍走 ByIdClient 跨进程问 Kotlin，
//     因为 PsiReference 绑定只存在于 Kotlin 的真实 PSI 树里。
package semantic

import (
	"fmt"

	"remote-psi/runtime-go/snapshot"
)

// LocalTreeView 是 Snapshot 在 Go 进程内的只读结构投影。
// 对外 id 全部是 Snapshot NodeRecord.NodeID（稀疏 u64 哈希），
// 内部用紧凑 index 数组做 O(1) 邻接，边界处靠 indexByID 做一次转换。
type LocalTreeView struct {
	nodes       []snapshot.NodeRecord // 紧凑 index -> 节点（值拷贝，解码后不再读共享字节）
	indexByID   map[uint64]uint64     // nodeId -> 紧凑 index
	lastChild   []uint64              // index -> 末子 index（Snapshot 未编码，构造时推导）
	prevSibling []uint64              // index -> 前兄 index（同上）
	children    [][]uint64            // index -> 全部子节点 nodeId（O(1) 返回，只读）
	sourceText  []byte                // UTF-8 源码（textContains 用；字符串类 getName/getText 仍按约定本地读）
	snapshotID  uint64
	rootID      uint64
	rootIndex   uint64
}

// NewLocalTreeView 从一份 Snapshot 字节构造本地结构投影。
// 构造是一次性 O(n)：解码节点表 + 建 nodeId 索引 + 推导 lastChild/prevSibling。
func NewLocalTreeView(data []byte) (*LocalTreeView, error) {
	if len(data) < int(snapshot.HeaderSize) {
		return nil, fmt.Errorf("local tree: data %d < header %d", len(data), snapshot.HeaderSize)
	}
	h, err := snapshot.DecodeHeader(data[:snapshot.HeaderSize])
	if err != nil {
		return nil, fmt.Errorf("local tree: decode header: %w", err)
	}
	n := int(h.NodeTableCount)
	if n == 0 {
		return nil, fmt.Errorf("local tree: empty node table")
	}
	end := h.NodeTableOffset + uint64(n)*uint64(snapshot.NodeRecordSize)
	if end > uint64(len(data)) {
		return nil, fmt.Errorf("local tree: node table %d..%d exceeds %d", h.NodeTableOffset, end, len(data))
	}

	v := &LocalTreeView{
		nodes:       make([]snapshot.NodeRecord, n),
		indexByID:   make(map[uint64]uint64, n),
		lastChild:   make([]uint64, n),
		prevSibling: make([]uint64, n),
		children:    make([][]uint64, n),
		snapshotID:  h.SnapshotID,
	}
	for i := range v.lastChild {
		v.lastChild[i] = snapshot.InvalidIndex
		v.prevSibling[i] = snapshot.InvalidIndex
	}

	for i := 0; i < n; i++ {
		off := h.NodeTableOffset + uint64(i)*uint64(snapshot.NodeRecordSize)
		rec, err := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if err != nil {
			return nil, fmt.Errorf("local tree: decode node %d: %w", i, err)
		}
		v.nodes[i] = *rec
		if _, dup := v.indexByID[rec.NodeID]; dup {
			return nil, fmt.Errorf("local tree: duplicate nodeId %d at %d", rec.NodeID, i)
		}
		v.indexByID[rec.NodeID] = uint64(i)
	}

	// 统计每个父节点的孩子数，一次分配、一次填充，避免 append 反复扩容。
	degree := make([]uint64, n)
	for i := 0; i < n; i++ {
		if p := v.nodes[i].ParentIndex; p != snapshot.InvalidIndex && p < uint64(n) {
			degree[p]++
		}
	}
	for i := 0; i < n; i++ {
		v.children[i] = make([]uint64, 0, degree[i])
	}
	for i := 0; i < n; i++ {
		p := v.nodes[i].ParentIndex
		if p == snapshot.InvalidIndex || p >= uint64(n) {
			continue
		}
		v.prevSibling[i] = v.lastChild[p]
		v.lastChild[p] = uint64(i)
		v.children[p] = append(v.children[p], v.nodes[i].NodeID)
	}

	if h.RootNodeIndex < uint64(n) {
		v.rootIndex = h.RootNodeIndex
		v.rootID = v.nodes[h.RootNodeIndex].NodeID
	}
	// sourceText 只读切片：textContains 在本地按 UTF-16 偏移判定。
	srcEnd := h.SourceTextOffset + h.SourceTextSize
	if h.SourceTextOffset <= uint64(len(data)) && srcEnd <= uint64(len(data)) {
		v.sourceText = data[h.SourceTextOffset:srcEnd]
	}
	return v, nil
}

// SnapshotID 是视图绑定的换代号；换代时调用方比对本值并整体替换视图。
func (v *LocalTreeView) SnapshotID() uint64 { return v.snapshotID }

// RootID 返回根节点 nodeId。
func (v *LocalTreeView) RootID() uint64 { return v.rootID }

// Size 返回节点数。
func (v *LocalTreeView) Size() int { return len(v.nodes) }

func (v *LocalTreeView) nodeID(idx uint64) uint64 {
	if idx == snapshot.InvalidIndex || idx >= uint64(len(v.nodes)) {
		return ByIdNull
	}
	return v.nodes[idx].NodeID
}

// Parent(id) 对应 getParentById(id)，O(1) 本地数组读，零 IPC。
func (v *LocalTreeView) Parent(id uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.nodeID(v.nodes[i].ParentIndex)
}

// FirstChild(id) 对应 getFirstChildById(id)，O(1)。
func (v *LocalTreeView) FirstChild(id uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.nodeID(v.nodes[i].FirstChildIndex)
}

// LastChild(id) 对应 getLastChildById(id)，O(1)（构造时推导）。
func (v *LocalTreeView) LastChild(id uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.nodeID(v.lastChild[i])
}

// NextSibling(id) 对应 getNextSiblingById(id)，O(1)。
func (v *LocalTreeView) NextSibling(id uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.nodeID(v.nodes[i].NextSiblingIndex)
}

// PrevSibling(id) 对应 getPrevSiblingById(id)，O(1)（构造时推导）。
func (v *LocalTreeView) PrevSibling(id uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.nodeID(v.prevSibling[i])
}

// Children(id) 对应 getChildrenById(id)，O(1) 返回只读切片（内部数组，调用方不得修改）。
func (v *LocalTreeView) Children(id uint64) []uint64 {
	i, ok := v.indexByID[id]
	if !ok {
		return nil
	}
	return v.children[i]
}

// ElementType(id) 对应 getElementTypeIdById(id)，O(1)。
func (v *LocalTreeView) ElementType(id uint64) uint32 {
	i, ok := v.indexByID[id]
	if !ok {
		return 0
	}
	return v.nodes[i].TypeID
}

// TextRange(id) 对应 getTextRangeById(id)，O(1)（UTF-16 code unit 偏移）。
func (v *LocalTreeView) TextRange(id uint64) (uint32, uint32) {
	i, ok := v.indexByID[id]
	if !ok {
		return 0, 0
	}
	return v.nodes[i].StartUTF16, v.nodes[i].EndUTF16
}

// Contains(id) 判断 nodeId 是否在视图中。
func (v *LocalTreeView) Contains(id uint64) bool {
	_, ok := v.indexByID[id]
	return ok
}
