// Package semantic — Go 侧本地对象树（Snapshot 的物化视图）。
//
// 设计澄清：这不是"第二棵树 / 影子树"。
//   - Snapshot 本身由 Go parser 生成并发布，NodeTable 已含
//     parent / firstChild / nextSibling 的紧凑下标（snapshot.NodeRecord）。
//   - 本包把这份一次性解码的字节**物化成 Go 对象树**：每个节点是 *LocalNode，
//     结构关系用指针直接表达（parent/firstChild/lastChild/nextSibling/prevSibling/children）。
//     语言服务拿到 *LocalNode 后可直接 O(1) 导航，不再做 nodeId→index→数组的二次映射。
//   - 视图一经构造即不可变；换代以 SnapshotID 为准，整体替换引用，绝不并存双写。
//
// 归属边界（与用户锁定架构一致）：
//   - 结构查询（parent/children/sibling/type/range）→ 本地对象树，零 IPC；
//   - 语义查询（resolve/references/isReferenceTo）→ 仍走 ByIdClient 跨进程问 Kotlin，
//     因为 PsiReference 绑定只存在于 Kotlin 的真实 PSI 树里。
package semantic

import (
	"fmt"
	"sync/atomic"

	"remote-psi/runtime-go/snapshot"
)

// LocalNode 是 Snapshot 里一个节点在 Go 进程内的物化对象（只读）。
// 结构关系全部是指针：拿到任一节点即可 O(1) 走到父/子/兄弟，无需回查 view。
// 所有访问器对 nil receiver 安全，便于 node.Parent().Parent() 这类链式调用。
type LocalNode struct {
	// 标量字段（来自 NodeRecord，值语义，构造后不再读共享字节）
	id         uint64
	typeID     uint32
	flags      uint32
	startUTF16 uint32
	endUTF16   uint32
	startByte  uint32
	endByte    uint32
	index      uint64 // 原 Snapshot 紧凑下标，保留供调试/顺序参考

	// 结构指针（对象树核心，O(1) 导航）
	parent      *LocalNode
	firstChild  *LocalNode
	lastChild   *LocalNode
	nextSibling *LocalNode
	prevSibling *LocalNode
	children    []*LocalNode
	childIDs    []uint64 // byId 兼容视图的 id 快照（构造时一次生成，与 children 同序）

	view *LocalTreeView // 回指，供 Text() 按 byte range 切源码
}

// ── 标量访问器（nil 安全）──────────────────────────────────────────────

func (n *LocalNode) ID() uint64         { if n == nil { return ByIdNull }; return n.id }
func (n *LocalNode) TypeID() uint32     { if n == nil { return 0 }; return n.typeID }
func (n *LocalNode) Flags() uint32      { if n == nil { return 0 }; return n.flags }
func (n *LocalNode) StartUTF16() uint32 { if n == nil { return 0 }; return n.startUTF16 }
func (n *LocalNode) EndUTF16() uint32   { if n == nil { return 0 }; return n.endUTF16 }
func (n *LocalNode) StartByte() uint32  { if n == nil { return 0 }; return n.startByte }
func (n *LocalNode) EndByte() uint32    { if n == nil { return 0 }; return n.endByte }
func (n *LocalNode) Index() uint64      { if n == nil { return snapshot.InvalidIndex }; return n.index }

// TextRange 返回 UTF-16 code unit 区间 [start,end)。
func (n *LocalNode) TextRange() (uint32, uint32) {
	if n == nil {
		return 0, 0
	}
	return n.startUTF16, n.endUTF16
}

// TextLength 返回该节点文本的 UTF-16 code unit 长度。
func (n *LocalNode) TextLength() int64 {
	if n == nil {
		return -1
	}
	return int64(n.endUTF16) - int64(n.startUTF16)
}

// Text 返回该节点对应的源码片段（UTF-8 原文，按 Snapshot byte range 切）。
func (n *LocalNode) Text() string {
	if n == nil || n.view == nil {
		return ""
	}
	lo, hi := int(n.startByte), int(n.endByte)
	if lo < 0 || hi > len(n.view.sourceText) || lo > hi {
		return ""
	}
	return string(n.view.sourceText[lo:hi])
}

// ── 结构访问器（nil 安全，O(1)）────────────────────────────────────────

func (n *LocalNode) Parent() *LocalNode      { if n == nil { return nil }; return n.parent }
func (n *LocalNode) FirstChild() *LocalNode  { if n == nil { return nil }; return n.firstChild }
func (n *LocalNode) LastChild() *LocalNode   { if n == nil { return nil }; return n.lastChild }
func (n *LocalNode) NextSibling() *LocalNode { if n == nil { return nil }; return n.nextSibling }
func (n *LocalNode) PrevSibling() *LocalNode { if n == nil { return nil }; return n.prevSibling }
func (n *LocalNode) Children() []*LocalNode  { if n == nil { return nil }; return n.children }
func (n *LocalNode) ChildCount() int         { if n == nil { return 0 }; return len(n.children) }
func (n *LocalNode) IsLeaf() bool            { return n == nil || len(n.children) == 0 }

// IsAncestorOf 判断 n 是否为 desc 的祖先；strict=true 时排除自身。
func (n *LocalNode) IsAncestorOf(desc *LocalNode, strict bool) bool {
	if n == nil || desc == nil {
		return false
	}
	if strict && n == desc {
		return false
	}
	for cur := desc; cur != nil; cur = cur.parent {
		if cur == n {
			return true
		}
	}
	return false
}

// DepthFrom 返回 n 相对 anc 的 parent 链深度；非后代关系返回 -1。
func (n *LocalNode) DepthFrom(anc *LocalNode) int64 {
	if n == nil || anc == nil {
		return -1
	}
	var d int64
	for cur := n; cur != nil; cur = cur.parent {
		if cur == anc {
			return d
		}
		d++
	}
	return -1
}

// CommonAncestorWith 返回 n 与 other 的最近公共祖先（对象指针）。
func (n *LocalNode) CommonAncestorWith(other *LocalNode) *LocalNode {
	if n == nil || other == nil {
		return nil
	}
	da, db := n.absDepth(), other.absDepth()
	a, b := n, other
	for da > db { a, da = a.parent, da-1 }
	for db > da { b, db = b.parent, db-1 }
	for a != b && a != nil && b != nil {
		a, b = a.parent, b.parent
	}
	if a == b {
		return a
	}
	return nil
}

func (n *LocalNode) absDepth() int {
	d := 0
	for cur := n; cur != nil; cur = cur.parent {
		d++
	}
	return d
}

// DeepestFirst / DeepestLast 沿 firstChild / lastChild 链下钻到最深节点。
func (n *LocalNode) DeepestFirst() *LocalNode {
	for cur := n; cur != nil && cur.firstChild != nil; cur = cur.firstChild {
		n = cur.firstChild
	}
	return n
}

func (n *LocalNode) DeepestLast() *LocalNode {
	for cur := n; cur != nil && cur.lastChild != nil; cur = cur.lastChild {
		n = cur.lastChild
	}
	return n
}

// ── 语义导航：引用 → 定义（基于绑定的 Go 符号表，零 IPC）───────────────

// ReferenceID 返回本节点（若为引用）解析到的定义节点 nodeId；
// 未绑定符号表 / 非引用 / 无匹配时返回 ByIdNull。等价于 PsiReference.resolve()。
func (n *LocalNode) ReferenceID() uint64 {
	if n == nil || n.view == nil {
		return ByIdNull
	}
	return n.view.getReferenceById(n.id)
}

// ReferenceIDs 返回引用本节点（若为定义）的所有引用节点 nodeId；
// 未绑定符号表 / 非定义时返回空切片。等价于 getReferencesById()。
func (n *LocalNode) ReferenceIDs() []uint64 {
	if n == nil || n.view == nil {
		return nil
	}
	return n.view.getReferencesById(n.id)
}

// IsReferenceTo 判断本节点是否解析到 targetId（对齐 PsiElement.isReferenceTo）。
func (n *LocalNode) IsReferenceTo(targetID uint64) bool {
	res := n.ReferenceID()
	return res != ByIdNull && res == targetID
}

// ── LocalTreeView：对象树的根容器 + byId 兼容门面 ──────────────────────

// LocalTreeView 是一份 Snapshot 在 Go 进程内的只读对象树。
// 主 API 是 Node(id)/Root() 返回 *LocalNode，语言服务直接操作对象；
// 下方的 byId 兼容门面（Parent(id) 等）保持既有签名，供分流层与跨进程一致性测试使用。
type LocalTreeView struct {
	nodes      []*LocalNode          // index -> node（保序，供 Size/遍历）
	nodeByID   map[uint64]*LocalNode // nodeId -> node（O(1) 入口）
	root       *LocalNode
	sourceText []byte
	snapshotID uint64

	// symbols 是这份 Snapshot 对应的 Go 权威符号表（由语义 server 构建）。
	// 绑定后语义查询（resolve/references/isReferenceTo）可在本地对象树回答，
	// 不再跨进程问 Kotlin。未绑定时 ByIdClient 自动回退跨进程。atomic.Pointer
	// 让绑定/换代与结构视图整体一致。
	symbols atomic.Pointer[Table]
}

// NewLocalTreeView 从一份 Snapshot 字节构造本地对象树。
// 一次性 O(n)：解码节点表 → 物化对象 → 连结构指针 → 推导 lastChild/prevSibling/children。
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
		nodes:      make([]*LocalNode, n),
		nodeByID:   make(map[uint64]*LocalNode, n),
		snapshotID: h.SnapshotID,
	}
	recs := make([]snapshot.NodeRecord, n)

	// 第一遍：解码 → 物化 LocalNode（标量 + index），建 nodeId 索引。
	for i := 0; i < n; i++ {
		off := h.NodeTableOffset + uint64(i)*uint64(snapshot.NodeRecordSize)
		rec, err := snapshot.DecodeNode(data[off : off+uint64(snapshot.NodeRecordSize)])
		if err != nil {
			return nil, fmt.Errorf("local tree: decode node %d: %w", i, err)
		}
		recs[i] = *rec
		nd := &LocalNode{
			id: rec.NodeID, typeID: rec.TypeID, flags: rec.Flags,
			startUTF16: rec.StartUTF16, endUTF16: rec.EndUTF16,
			startByte: rec.StartByte, endByte: rec.EndByte,
			index: uint64(i), view: v,
		}
		if _, dup := v.nodeByID[nd.id]; dup {
			return nil, fmt.Errorf("local tree: duplicate nodeId %d at %d", nd.id, i)
		}
		v.nodes[i] = nd
		v.nodeByID[nd.id] = nd
	}

	// 第二遍：连 parent / firstChild / nextSibling 指针（来自 Snapshot 编码下标）。
	valid := func(x uint64) bool { return x != snapshot.InvalidIndex && x < uint64(n) }
	for i := 0; i < n; i++ {
		nd, rec := v.nodes[i], recs[i]
		if valid(rec.ParentIndex) {
			nd.parent = v.nodes[rec.ParentIndex]
		}
		if valid(rec.FirstChildIndex) {
			nd.firstChild = v.nodes[rec.FirstChildIndex]
		}
		if valid(rec.NextSiblingIndex) {
			nd.nextSibling = v.nodes[rec.NextSiblingIndex]
		}
	}

	// 第三遍：沿 firstChild→nextSibling 链推导 lastChild / prevSibling / children。
	for i := 0; i < n; i++ {
		nd := v.nodes[i]
		var prev *LocalNode
		for c := nd.firstChild; c != nil; c = c.nextSibling {
			nd.children = append(nd.children, c)
			if prev != nil {
				c.prevSibling = prev
			}
			prev = c
		}
		nd.lastChild = prev
		nd.childIDs = make([]uint64, 0, len(nd.children))
		for _, c := range nd.children {
			nd.childIDs = append(nd.childIDs, c.id)
		}
	}

	if h.RootNodeIndex < uint64(n) {
		v.root = v.nodes[h.RootNodeIndex]
	}
	srcEnd := h.SourceTextOffset + h.SourceTextSize
	if h.SourceTextOffset <= uint64(len(data)) && srcEnd <= uint64(len(data)) {
		v.sourceText = data[h.SourceTextOffset:srcEnd]
	}
	return v, nil
}

// ── 主 API：直接拿对象 ─────────────────────────────────────────────────

func (v *LocalTreeView) SnapshotID() uint64 { return v.snapshotID }
func (v *LocalTreeView) RootID() uint64     { return v.root.ID() }
func (v *LocalTreeView) Size() int          { return len(v.nodes) }

// Node 由 nodeId 取对象；不存在返回 nil。这是语言服务操作树的入口。
func (v *LocalTreeView) Node(id uint64) *LocalNode { return v.nodeByID[id] }

// Root 返回根对象。
func (v *LocalTreeView) Root() *LocalNode { return v.root }

// Contains 判断 nodeId 是否在视图中。
func (v *LocalTreeView) Contains(id uint64) bool { _, ok := v.nodeByID[id]; return ok }

// ── 符号表绑定 + 全局语义查询 ──────────────────────────────────────────

// BindSymbols 绑定这份 Snapshot 对应的 Go 符号表，开启语义查询本地化。
// 传 nil 解绑（语义 op 回退跨进程问 Kotlin）。换代时用新 Snapshot 的符号表
// 整体替换——与结构视图绑定同步，保证 generation 一致。
func (v *LocalTreeView) BindSymbols(t *Table) {
	if t == nil {
		v.symbols.Store(nil)
	} else {
		v.symbols.Store(t)
	}
}

// Symbols 返回当前绑定的符号表（可能为 nil）。
func (v *LocalTreeView) Symbols() *Table { return v.symbols.Load() }

// HasSymbols 报告是否已绑定符号表（供 ByIdClient 动态分流判定）。
func (v *LocalTreeView) HasSymbols() bool { return v.symbols.Load() != nil }

// getReferenceById 全局语义查询：引用节点 id → 定义节点 id（PsiReference.resolve）。
// 底层是 Go 权威符号表 Table.Resolve（玩具语言按名字解析），零 IPC。
// 未绑定符号表或非引用节点返回 ByIdNull。
func (v *LocalTreeView) getReferenceById(id uint64) uint64 {
	t := v.symbols.Load()
	if t == nil {
		return ByIdNull
	}
	resolved := t.Resolve(id)
	if resolved == 0 {
		return ByIdNull
	}
	return resolved
}

// getReferencesById 全局语义查询：定义节点 id → 引用节点 id[]（getReferences/findUsages）。
func (v *LocalTreeView) getReferencesById(id uint64) []uint64 {
	t := v.symbols.Load()
	if t == nil {
		return nil
	}
	return t.FindUsages(id)
}

// ── byId 兼容门面（签名不变，内部改走对象指针）─────────────────────────

func (v *LocalTreeView) Parent(id uint64) uint64      { return v.Node(id).Parent().ID() }
func (v *LocalTreeView) FirstChild(id uint64) uint64  { return v.Node(id).FirstChild().ID() }
func (v *LocalTreeView) LastChild(id uint64) uint64   { return v.Node(id).LastChild().ID() }
func (v *LocalTreeView) NextSibling(id uint64) uint64 { return v.Node(id).NextSibling().ID() }
func (v *LocalTreeView) PrevSibling(id uint64) uint64 { return v.Node(id).PrevSibling().ID() }
func (v *LocalTreeView) ElementType(id uint64) uint32 { return v.Node(id).TypeID() }

func (v *LocalTreeView) Children(id uint64) []uint64 {
	n := v.Node(id)
	if n == nil {
		return nil
	}
	return n.childIDs
}

func (v *LocalTreeView) TextRange(id uint64) (uint32, uint32) { return v.Node(id).TextRange() }
