// Package semantic — byId op 的本地/跨进程分流决策。
//
// 分流出处来自 PsiByIdService.kt 逐方法审计（docs/17 §12、docs/21）：
//   - 本地可答（op 1–8 结构 + 13/14 标量 + 批次 1/4/5 中纯树遍历）共 37 个：
//     答案完全由一个不可变 Snapshot 决定，无需 Kotlin 真实 PSI。
//   - 必须跨进程（15 个）：依赖 PsiReference 绑定/IDEA 环境状态，Snapshot 无此信息：
//     resolve/getReferences/isReferenceTo/findReferenceAt/首个引用属性(9/10/11/16/29-32)、
//     navigationElement/originalElement/isEquivalentTo/isPhysical/isWritable(21/22/24/26/27)、
//     nextCodeLeaf/nextVisibleLeaf(51/52)（依赖 IDE 空白/注释过滤规则）。
//   - OpBatch(12) 是传输层，子命令逐条再分流。
package semantic

// 负值常量：Kotlin 侧 intArrayOf(-1,-1).toLong() 写入 u64 = ^uint64(0)。
const negOneU64 = ^uint64(0)

// LocalCapable 报告某 op 是否可由本地 Snapshot 投影回答。
// 返回 false 的 op 必须走 ByIdClient 的跨进程路径。
func LocalCapable(op ByIdOp) bool {
	switch op {
	// 结构导航（Snapshot NodeRecord 直接编码 parent/firstChild/nextSibling）
	case OpGetParentById, OpGetChildrenById, OpGetFirstChildById, OpGetLastChildById,
		OpGetNextSiblingById, OpGetPrevSiblingById, OpGetContainingFileById,
		OpFindChildrenOfTypeById, OpGetTextRangeById, OpGetElementTypeById:
		return true
	// 批次 1：标量导航（range/offset/length，纯 Snapshot 字段）
	case OpFindElementByIdAtById, OpGetTextRangeInParentById, OpGetStartOffsetInParentById,
		OpGetTextLengthById, OpGetTextOffsetById:
		return true
	// 批次 2 中可本地者：isValid（原生树恒 true）、textContains（读 sourceText）
	case OpIsValidById, OpTextContainsById:
		return true
	// 批次 4/5：PsiTreeUtil 纯结构遍历（按 typeId 过滤，Snapshot 有 TypeID）
	case OpFindChildOfTypeById, OpGetChildrenOfTypeById, OpFindChildrenOfAnyTypeById,
		OpCountChildrenOfTypeById, OpInstanceOfById, OpGetParentOfTypeById,
		OpGetNonStrictParentOfTypeById, OpGetTopmostParentOfTypeById, OpGetContextOfTypeById,
		OpTreeWalkUpById, OpGetDeepestFirstById, OpGetDeepestLastById, OpIsAncestorById,
		OpGetDepthById, OpFindCommonContextById, OpFindElementOfClassAtOffsetById,
		OpNextLeafById, OpPrevLeafById, OpCollectElementsById:
		return true
	}
	return false
}

// localCall 在本地视图上执行一个可本地 op，返回与 EncodeByIdResponse 一致的 ids 序列。
// 调用前必须已通过 LocalCapable(op) 判定；未知 op 返回 ok=false 强制回退跨进程。
func (v *LocalTreeView) localCall(op ByIdOp, args []uint64) (ids []uint64, ok bool) {
	arg := func(i int) uint64 {
		if i < len(args) {
			return args[i]
		}
		return ByIdNull
	}
	nullID := []uint64{ByIdNull}
	empty := []uint64{}

	switch op {
	case OpGetParentById:
		return []uint64{v.Parent(arg(0))}, true
	case OpGetChildrenById:
		return v.Children(arg(0)), true
	case OpGetFirstChildById:
		return []uint64{v.FirstChild(arg(0))}, true
	case OpGetLastChildById:
		return []uint64{v.LastChild(arg(0))}, true
	case OpGetNextSiblingById:
		return []uint64{v.NextSibling(arg(0))}, true
	case OpGetPrevSiblingById:
		return []uint64{v.PrevSibling(arg(0))}, true
	case OpGetContainingFileById:
		// 生产 Snapshot 一棵树一个文件根，任何节点的 containingFile 即根。
		if !v.Contains(arg(0)) {
			return nullID, true
		}
		return []uint64{v.rootID}, true
	case OpFindChildrenOfTypeById:
		return v.findChildrenOfType(arg(0), arg(1), false), true
	case OpGetTextRangeById:
		if !v.Contains(arg(0)) {
			return []uint64{negOneU64, negOneU64}, true // -1,-1
		}
		s, e := v.TextRange(arg(0))
		return []uint64{uint64(s), uint64(e)}, true
	case OpGetElementTypeById:
		if !v.Contains(arg(0)) {
			return nullID, true
		}
		return []uint64{uint64(v.ElementType(arg(0)))}, true

	// ── 批次 1：标量导航 ────────────────────────────────────────────────
	case OpFindElementByIdAtById:
		return []uint64{v.findElementByIdAt(arg(0), arg(1))}, true
	case OpGetTextRangeInParentById:
		r := v.textRangeInParent(arg(0))
		return r, true
	case OpGetStartOffsetInParentById:
		return []uint64{uint64(v.startOffsetInParent(arg(0)))}, true
	case OpGetTextLengthById:
		return []uint64{uint64(v.textLength(arg(0)))}, true
	case OpGetTextOffsetById:
		return []uint64{uint64(v.textOffset(arg(0)))}, true

	// ── 批次 2 可本地者 ─────────────────────────────────────────────────
	case OpIsValidById:
		if v.Contains(arg(0)) {
			return []uint64{1}, true
		}
		return []uint64{0}, true
	case OpTextContainsById:
		return []uint64{v.textContains(arg(0), arg(1))}, true

	// ── 批次 4/5：PsiTreeUtil 纯结构 ────────────────────────────────────
	case OpFindChildOfTypeById:
		r := v.findChildrenOfType(arg(0), arg(1), true)
		if len(r) == 0 {
			return nullID, true
		}
		return []uint64{r[0]}, true
	case OpGetChildrenOfTypeById:
		return v.findChildrenOfType(arg(0), arg(1), false), true
	case OpFindChildrenOfAnyTypeById:
		if len(args) < 2 {
			return empty, true
		}
		set := make(map[uint64]bool, len(args)-1)
		for _, t := range args[1:] {
			set[t] = true
		}
		return v.findChildrenOfAnyType(arg(0), set), true
	case OpCountChildrenOfTypeById:
		return []uint64{uint64(len(v.findChildrenOfType(arg(0), arg(1), false)))}, true
	case OpInstanceOfById:
		if !v.Contains(arg(0)) {
			return []uint64{0}, true
		}
		if uint64(v.ElementType(arg(0))) == arg(1) {
			return []uint64{1}, true
		}
		return []uint64{0}, true
	case OpGetParentOfTypeById, OpGetContextOfTypeById:
		return []uint64{v.parentOfType(arg(0), arg(1), arg(2) != 0)}, true
	case OpGetNonStrictParentOfTypeById:
		return []uint64{v.parentOfType(arg(0), arg(1), false)}, true
	case OpGetTopmostParentOfTypeById:
		return []uint64{v.topmostParentOfType(arg(0), arg(1))}, true
	case OpTreeWalkUpById:
		return v.treeWalkUp(arg(0), arg(1)), true
	case OpGetDeepestFirstById:
		return []uint64{v.deepestFirst(arg(0))}, true
	case OpGetDeepestLastById:
		return []uint64{v.deepestLast(arg(0))}, true
	case OpIsAncestorById:
		if v.isAncestor(arg(0), arg(1), arg(2) != 0) {
			return []uint64{1}, true
		}
		return []uint64{0}, true
	case OpGetDepthById:
		return []uint64{uint64(v.depth(arg(0), arg(1)))}, true
	case OpFindCommonContextById:
		return []uint64{v.commonAncestor(arg(0), arg(1))}, true
	case OpFindElementOfClassAtOffsetById:
		return []uint64{v.findElementOfClassAtOffset(arg(0), arg(1), arg(2), arg(3) != 0)}, true
	case OpNextLeafById:
		return []uint64{v.nextLeaf(arg(0))}, true
	case OpPrevLeafById:
		return []uint64{v.prevLeaf(arg(0))}, true
	case OpCollectElementsById:
		return v.collectElements(arg(0)), true
	}
	return nil, false
}

// ── 本地实现：全部按 PsiByIdService.kt 语义逐条对齐 ─────────────────────

// findChildrenOfType：递归后代中 typeId 匹配者；firstOnly=true 只取第一个，无匹配 NULL_ID。
// Kotlin 用 collectDescendants（前序递归）+ typeIdOf 过滤，顺序一致。
func (v *LocalTreeView) findChildrenOfType(id, typeID uint64, firstOnly bool) []uint64 {
	var out []uint64
	var walk func(uint64)
	walk = func(idx uint64) {
		for _, c := range v.children[idx] {
			ci, ok := v.indexByID[c]
			if !ok {
				continue
			}
			if uint64(v.nodes[ci].TypeID) == typeID {
				out = append(out, c)
				if firstOnly {
					return
				}
			}
			walk(ci)
			if firstOnly && len(out) > 0 {
				return
			}
		}
	}
	i, ok := v.indexByID[id]
	if ok {
		walk(i)
	}
	return out
}

func (v *LocalTreeView) findChildrenOfAnyType(id uint64, set map[uint64]bool) []uint64 {
	var out []uint64
	var walk func(uint64)
	walk = func(idx uint64) {
		for _, c := range v.children[idx] {
			ci, ok := v.indexByID[c]
			if !ok {
				continue
			}
			if set[uint64(v.nodes[ci].TypeID)] {
				out = append(out, c)
			}
			walk(ci)
		}
	}
	if i, ok := v.indexByID[id]; ok {
		walk(i)
	}
	return out
}

// findElementByIdAt：Kotlin `e.findElementAt(offset)` —— offset 相对该元素起点，
// 返回该偏移处覆盖它的最深后代（含自身）；越界返回 NULL。
func (v *LocalTreeView) findElementByIdAt(id, offset uint64) uint64 {
	start, end := v.TextRange(id)
	abs := uint64(start) + offset // offset 相对元素起点
	if start == 0 && end == 0 && !v.Contains(id) {
		return ByIdNull
	}
	if abs < uint64(start) || abs >= uint64(end) {
		return ByIdNull
	}
	// 从该元素子树下钻（不是全树根），对齐 PSI findElementAt 的“在该元素内”语义。
	idx, ok := v.indexByID[id]
	if !ok {
		return ByIdNull
	}
	return v.deepestCovering(idx, abs)
}

func (v *LocalTreeView) deepestCovering(idx uint64, abs uint64) uint64 {
	best := idx
	for {
		fc := v.nodes[best].FirstChildIndex
		if fc == snapshotInvalid {
			break
		}
		next := snapshotInvalid
		for c := fc; c != snapshotInvalid && c < uint64(len(v.nodes)); c = v.nodes[c].NextSiblingIndex {
			if abs >= uint64(v.nodes[c].StartUTF16) && abs < uint64(v.nodes[c].EndUTF16) {
				next = c
				break
			}
		}
		if next == snapshotInvalid {
			break
		}
		best = next
	}
	return v.nodeID(best)
}

func (v *LocalTreeView) startOffsetInParent(id uint64) int64 {
	i, ok := v.indexByID[id]
	if !ok {
		return -1
	}
	p := v.nodes[i].ParentIndex
	if p == snapshotInvalid {
		return int64(v.nodes[i].StartUTF16)
	}
	return int64(v.nodes[i].StartUTF16) - int64(v.nodes[p].StartUTF16)
}

func (v *LocalTreeView) textRangeInParent(id uint64) []uint64 {
	start := v.startOffsetInParent(id)
	if start < 0 {
		return []uint64{negOneU64, negOneU64}
	}
	return []uint64{uint64(start), uint64(start) + uint64(v.textLength(id))}
}

func (v *LocalTreeView) textLength(id uint64) int64 {
	i, ok := v.indexByID[id]
	if !ok {
		return -1
	}
	return int64(v.nodes[i].EndUTF16) - int64(v.nodes[i].StartUTF16)
}

func (v *LocalTreeView) textOffset(id uint64) int64 {
	i, ok := v.indexByID[id]
	if !ok {
		return -1
	}
	return int64(v.nodes[i].StartUTF16)
}

// textContains：Kotlin 以 UTF-16 字符(ch)在元素文本内查找；本地按 rune 扫源码片段。
func (v *LocalTreeView) textContains(id, ch uint64) uint64 {
	i, ok := v.indexByID[id]
	if !ok || ch > 0x10FFFF {
		return 0
	}
	r := rune(ch)
	lo, hi := int(v.nodes[i].StartByte), int(v.nodes[i].EndByte)
	if lo < 0 || hi > len(v.sourceText) || lo > hi {
		return 0
	}
	for _, rr := range string(v.sourceText[lo:hi]) {
		if rr == r {
			return 1
		}
	}
	return 0
}

func (v *LocalTreeView) parentOfType(id, typeID uint64, strict bool) uint64 {
	cur := id
	if strict {
		cur = v.Parent(id)
	}
	for cur != ByIdNull {
		if v.ElementType(cur) == uint32(typeID) {
			return cur
		}
		cur = v.Parent(cur)
	}
	return ByIdNull
}

func (v *LocalTreeView) topmostParentOfType(id, typeID uint64) uint64 {
	var top uint64 = ByIdNull
	cur := v.Parent(id)
	for cur != ByIdNull {
		if v.ElementType(cur) == uint32(typeID) {
			top = cur
		}
		cur = v.Parent(cur)
	}
	return top
}

func (v *LocalTreeView) treeWalkUp(id, typeID uint64) []uint64 {
	var out []uint64
	cur := id
	for cur != ByIdNull {
		if v.ElementType(cur) == uint32(typeID) {
			out = append(out, cur)
		}
		cur = v.Parent(cur)
	}
	if out == nil {
		out = []uint64{}
	}
	return out
}

func (v *LocalTreeView) deepestFirst(id uint64) uint64 {
	cur := id
	for {
		fc := v.FirstChild(cur)
		if fc == ByIdNull {
			return cur
		}
		cur = fc
	}
}

func (v *LocalTreeView) deepestLast(id uint64) uint64 {
	cur := id
	for {
		lc := v.LastChild(cur)
		if lc == ByIdNull {
			return cur
		}
		cur = lc
	}
}

// isAncestor：strict=true 时自身不算祖先（PsiTreeUtil.isAncestor）。
func (v *LocalTreeView) isAncestor(ancestor, descendant uint64, strict bool) bool {
	if !v.Contains(ancestor) || !v.Contains(descendant) {
		return false
	}
	if strict && ancestor == descendant {
		return false
	}
	cur := descendant
	for cur != ByIdNull {
		if cur == ancestor {
			return true
		}
		cur = v.Parent(cur)
	}
	return false
}

// depth：descendant 相对 ancestor 的 parent 链深度；非祖先关系返回 -1（编码为 MaxUint64）。
func (v *LocalTreeView) depth(ancestor, descendant uint64) int64 {
	cur := descendant
	var d int64
	for cur != ByIdNull {
		if cur == ancestor {
			return d
		}
		cur = v.Parent(cur)
		d++
	}
	return -1
}

func (v *LocalTreeView) commonAncestor(a, b uint64) uint64 {
	if !v.Contains(a) || !v.Contains(b) {
		return ByIdNull
	}
	da, db := v.absDepth(a), v.absDepth(b)
	for da > db {
		a = v.Parent(a)
		da--
	}
	for db > da {
		b = v.Parent(b)
		db--
	}
	for a != b && a != ByIdNull && b != ByIdNull {
		a = v.Parent(a)
		b = v.Parent(b)
	}
	if a == b {
		return a
	}
	return ByIdNull
}

func (v *LocalTreeView) absDepth(id uint64) int {
	d := 0
	for cur := id; cur != ByIdNull && d < 1<<30; cur = v.Parent(cur) {
		d++
	}
	return d
}

func (v *LocalTreeView) findElementOfClassAtOffset(fileID, offset, typeID uint64, strict bool) uint64 {
	// Kotlin 把 offset 当绝对偏移在文件里 findElementAt，再沿 parent 找 typeId。
	start, end := v.TextRange(fileID)
	abs := offset
	if offset < uint64(start) || offset >= uint64(end) {
		abs = uint64(start) + offset
	}
	at := v.deepestCovering(v.indexOfID(fileID), abs)
	_ = strict // Kotlin 对 strict 参数在 findElementAt 分支未区分，始终从 at 起
	cur := at
	for cur != ByIdNull {
		if v.ElementType(cur) == uint32(typeID) {
			return cur
		}
		cur = v.Parent(cur)
	}
	return ByIdNull
}

func (v *LocalTreeView) indexOfID(id uint64) uint64 {
	if i, ok := v.indexByID[id]; ok {
		return i
	}
	return v.rootIndex
}

// nextLeaf/prevLeaf：PsiTreeUtil 的前序叶子序列（叶子 = 无子节点）。
// nextLeaf 从当前节点子树的最右叶子往后找第一个叶子；prevLeaf 反向。
func (v *LocalTreeView) nextLeaf(id uint64) uint64 {
	// 取子树最右叶作为起点
	cur := id
	for lc := v.LastChild(cur); lc != ByIdNull; lc = v.LastChild(cur) {
		cur = lc
	}
	// 向后：兄弟的最左叶，或祖先链上第一个有右兄的节点
	for cur != ByIdNull {
		if ns := v.NextSibling(cur); ns != ByIdNull {
			return v.deepestFirst(ns)
		}
		p := v.Parent(cur)
		if p == ByIdNull {
			return ByIdNull
		}
		cur = p
	}
	return ByIdNull
}

func (v *LocalTreeView) prevLeaf(id uint64) uint64 {
	cur := id
	for fc := v.FirstChild(cur); fc != ByIdNull; fc = v.FirstChild(cur) {
		cur = fc
	}
	for cur != ByIdNull {
		if ps := v.PrevSibling(cur); ps != ByIdNull {
			return v.deepestLast(ps)
		}
		p := v.Parent(cur)
		if p == ByIdNull {
			return ByIdNull
		}
		cur = p
	}
	return ByIdNull
}

func (v *LocalTreeView) collectElements(id uint64) []uint64 {
	var out []uint64
	var walk func(uint64)
	walk = func(idx uint64) {
		for _, c := range v.children[idx] {
			out = append(out, c)
			if ci, ok := v.indexByID[c]; ok {
				walk(ci)
			}
		}
	}
	if i, ok := v.indexByID[id]; ok {
		walk(i)
	}
	if out == nil {
		out = []uint64{}
	}
	return out
}

const snapshotInvalid = ^uint64(0)
