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
//
// 本地实现全部走 LocalNode 对象指针（parent/children/sibling 直读），
// 每个算法注释对齐对应 PsiByIdService.kt 方法语义。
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

// SemanticCapable 报告某 op 是否可由绑定的 Go 符号表本地回答（语义查询本地化）。
// 与 LocalCapable 分离：这些 op 结构上无法本地，只有视图 BindSymbols 后才行；
// 未绑定符号表时 ByIdClient 自动回退跨进程问 Kotlin（保留 fallback）。
// docs/21 中这 15 个 op 原属"必须跨进程"，其中引用解析相关的 4 个现可本地。
func SemanticCapable(op ByIdOp) bool {
	switch op {
	case OpResolveById, OpGetReferencesById, OpIsReferenceToById,
		OpFindReferenceAtById:
		return true
	}
	return false
}

// localSemanticCall 在已绑定符号表的视图上执行语义 op。
// 调用前必须已确认 view.HasSymbols()；返回 ok=false 时回退跨进程。
func (v *LocalTreeView) localSemanticCall(op ByIdOp, args []uint64) (ids []uint64, ok bool) {
	if !v.HasSymbols() {
		return nil, false
	}
	arg := func(i int) uint64 {
		if i < len(args) {
			return args[i]
		}
		return ByIdNull
	}
	switch op {
	case OpResolveById:
		return []uint64{v.getReferenceById(arg(0))}, true
	case OpGetReferencesById:
		return v.getReferencesById(arg(0)), true
	case OpIsReferenceToById:
		if v.Node(arg(0)).IsReferenceTo(arg(1)) {
			return []uint64{1}, true
		}
		return []uint64{0}, true
	case OpFindReferenceAtById:
		// 玩具语言里引用节点的 owner 就是引用节点自身（符号表以节点为粒度）。
		// 在元素子树内按 offset 找覆盖它的引用符号，返回其 nodeId。
		return []uint64{v.findReferenceAt(arg(0), arg(1))}, true
	}
	return nil, false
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
		return []uint64{v.RootID()}, true
	case OpFindChildrenOfTypeById:
		return v.findChildrenOfType(arg(0), arg(1), false), true
	case OpGetTextRangeById:
		n := v.Node(arg(0))
		if n == nil {
			return []uint64{negOneU64, negOneU64}, true // -1,-1
		}
		s, e := n.TextRange()
		return []uint64{uint64(s), uint64(e)}, true
	case OpGetElementTypeById:
		n := v.Node(arg(0))
		if n == nil {
			return nullID, true
		}
		return []uint64{uint64(n.TypeID())}, true

	// ── 批次 1：标量导航 ────────────────────────────────────────────────
	case OpFindElementByIdAtById:
		return []uint64{v.findElementByIdAt(arg(0), arg(1))}, true
	case OpGetTextRangeInParentById:
		r := v.textRangeInParent(arg(0))
		return r, true
	case OpGetStartOffsetInParentById:
		return []uint64{uint64(v.startOffsetInParent(arg(0)))}, true
	case OpGetTextLengthById:
		return []uint64{uint64(v.Node(arg(0)).TextLength())}, true
	case OpGetTextOffsetById:
		return []uint64{uint64(v.Node(arg(0)).StartUTF16())}, true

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
		n := v.Node(arg(0))
		if n == nil {
			return []uint64{0}, true
		}
		if uint64(n.TypeID()) == arg(1) {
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
		return []uint64{v.Node(arg(0)).DeepestFirst().ID()}, true
	case OpGetDeepestLastById:
		return []uint64{v.Node(arg(0)).DeepestLast().ID()}, true
	case OpIsAncestorById:
		if v.Node(arg(0)).IsAncestorOf(v.Node(arg(1)), arg(2) != 0) {
			return []uint64{1}, true
		}
		return []uint64{0}, true
	case OpGetDepthById:
		return []uint64{uint64(v.Node(arg(1)).DepthFrom(v.Node(arg(0))))}, true
	case OpFindCommonContextById:
		return []uint64{v.Node(arg(0)).CommonAncestorWith(v.Node(arg(1))).ID()}, true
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

// ── 本地实现：全部走 LocalNode 对象指针，按 PsiByIdService.kt 语义对齐 ──

// findChildrenOfType：递归后代中 typeId 匹配者；firstOnly=true 只取第一个，无匹配 NULL_ID。
// Kotlin 用 collectDescendants（前序递归）+ typeIdOf 过滤，顺序一致。
func (v *LocalTreeView) findChildrenOfType(id, typeID uint64, firstOnly bool) []uint64 {
	var out []uint64
	var walk func(*LocalNode)
	walk = func(n *LocalNode) {
		for _, c := range n.Children() {
			if uint64(c.TypeID()) == typeID {
				out = append(out, c.ID())
				if firstOnly {
					return
				}
			}
			walk(c)
			if firstOnly && len(out) > 0 {
				return
			}
		}
	}
	if n := v.Node(id); n != nil {
		walk(n)
	}
	return out
}

func (v *LocalTreeView) findChildrenOfAnyType(id uint64, set map[uint64]bool) []uint64 {
	var out []uint64
	var walk func(*LocalNode)
	walk = func(n *LocalNode) {
		for _, c := range n.Children() {
			if set[uint64(c.TypeID())] {
				out = append(out, c.ID())
			}
			walk(c)
		}
	}
	if n := v.Node(id); n != nil {
		walk(n)
	}
	return out
}

// findElementByIdAt：Kotlin `e.findElementAt(offset)` —— offset 相对该元素起点，
// 返回该偏移处覆盖它的最深后代（含自身）；越界返回 NULL。
func (v *LocalTreeView) findElementByIdAt(id, offset uint64) uint64 {
	n := v.Node(id)
	if n == nil {
		return ByIdNull
	}
	start, end := n.TextRange()
	abs := uint64(start) + offset // offset 相对元素起点
	if abs < uint64(start) || abs >= uint64(end) {
		return ByIdNull
	}
	// 从该元素子树下钻（不是全树根），对齐 PSI findElementAt 的“在该元素内”语义。
	return deepestCovering(n, abs).ID()
}

// deepestCovering 从节点 n 出发，沿覆盖绝对偏移 abs 的 firstChild 链下钻到最深元素。
func deepestCovering(n *LocalNode, abs uint64) *LocalNode {
	best := n
	for {
		next := (*LocalNode)(nil)
		for c := best.FirstChild(); c != nil; c = c.NextSibling() {
			cs, ce := c.TextRange()
			if abs >= uint64(cs) && abs < uint64(ce) {
				next = c
				break
			}
		}
		if next == nil {
			break
		}
		best = next
	}
	return best
}

func (v *LocalTreeView) startOffsetInParent(id uint64) int64 {
	n := v.Node(id)
	if n == nil {
		return -1
	}
	p := n.Parent()
	if p == nil {
		return int64(n.StartUTF16())
	}
	return int64(n.StartUTF16()) - int64(p.StartUTF16())
}

func (v *LocalTreeView) textRangeInParent(id uint64) []uint64 {
	start := v.startOffsetInParent(id)
	if start < 0 {
		return []uint64{negOneU64, negOneU64}
	}
	return []uint64{uint64(start), uint64(start) + uint64(v.Node(id).TextLength())}
}

// textContains：Kotlin 以 UTF-16 字符(ch)在元素文本内查找；本地按 rune 扫源码片段。
func (v *LocalTreeView) textContains(id, ch uint64) uint64 {
	n := v.Node(id)
	if n == nil || ch > 0x10FFFF {
		return 0
	}
	r := rune(ch)
	lo, hi := int(n.StartByte()), int(n.EndByte())
	if n.view == nil || lo < 0 || hi > len(n.view.sourceText) || lo > hi {
		return 0
	}
	for _, rr := range string(n.view.sourceText[lo:hi]) {
		if rr == r {
			return 1
		}
	}
	return 0
}

func (v *LocalTreeView) parentOfType(id, typeID uint64, strict bool) uint64 {
	cur := v.Node(id)
	if cur == nil {
		return ByIdNull
	}
	if strict {
		cur = cur.Parent()
	}
	for cur != nil {
		if uint64(cur.TypeID()) == typeID {
			return cur.ID()
		}
		cur = cur.Parent()
	}
	return ByIdNull
}

func (v *LocalTreeView) topmostParentOfType(id, typeID uint64) uint64 {
	var top uint64 = ByIdNull
	for cur := v.Node(id).Parent(); cur != nil; cur = cur.Parent() {
		if uint64(cur.TypeID()) == typeID {
			top = cur.ID()
		}
	}
	return top
}

func (v *LocalTreeView) treeWalkUp(id, typeID uint64) []uint64 {
	var out []uint64
	for cur := v.Node(id); cur != nil; cur = cur.Parent() {
		if uint64(cur.TypeID()) == typeID {
			out = append(out, cur.ID())
		}
	}
	if out == nil {
		out = []uint64{}
	}
	return out
}

// findReferenceAt 对齐 PsiByIdService.findReferenceElementByIdAtById：
// offset 相对元素起点，返回元素子树内 rangeInElement 覆盖 offset 的引用符号 nodeId。
// 玩具语言引用 owner 即引用节点自身，故区间用符号绝对偏移减元素起点。
func (v *LocalTreeView) findReferenceAt(id, offset uint64) uint64 {
	n := v.Node(id)
	t := v.Symbols()
	if n == nil || t == nil {
		return ByIdNull
	}
	start := uint64(n.StartUTF16())
	for _, s := range t.Symbols() {
		if s.Kind != KindReference {
			continue
		}
		// 只考虑元素子树内的引用符号（按绝对偏移落在元素 range 内近似）。
		abs := uint64(s.StartUtf16)
		eAbs := uint64(s.EndUtf16)
		ns, ne := n.TextRange()
		if abs < uint64(ns) || eAbs > uint64(ne) {
			continue
		}
		relStart, relEnd := abs-start, eAbs-start
		if offset >= relStart && offset < relEnd {
			return s.NodeID
		}
	}
	return ByIdNull
}

func (v *LocalTreeView) findElementOfClassAtOffset(fileID, offset, typeID uint64, strict bool) uint64 {
	// Kotlin 把 offset 当绝对偏移在文件里 findElementAt，再沿 parent 找 typeId。
	file := v.Node(fileID)
	if file == nil {
		return ByIdNull
	}
	start, end := file.TextRange()
	abs := offset
	if offset < uint64(start) || offset >= uint64(end) {
		abs = uint64(start) + offset
	}
	at := deepestCovering(file, abs)
	_ = strict // Kotlin 对 strict 参数在 findElementAt 分支未区分，始终从 at 起
	for cur := at; cur != nil; cur = cur.Parent() {
		if uint64(cur.TypeID()) == typeID {
			return cur.ID()
		}
	}
	return ByIdNull
}

// nextLeaf/prevLeaf：PsiTreeUtil 的前序叶子序列（叶子 = 无子节点）。
func (v *LocalTreeView) nextLeaf(id uint64) uint64 {
	cur := v.Node(id).DeepestLast()
	for cur != nil {
		if ns := cur.NextSibling(); ns != nil {
			return ns.DeepestFirst().ID()
		}
		cur = cur.Parent()
	}
	return ByIdNull
}

func (v *LocalTreeView) prevLeaf(id uint64) uint64 {
	cur := v.Node(id).DeepestFirst()
	for cur != nil {
		if ps := cur.PrevSibling(); ps != nil {
			return ps.DeepestLast().ID()
		}
		cur = cur.Parent()
	}
	return ByIdNull
}

func (v *LocalTreeView) collectElements(id uint64) []uint64 {
	var out []uint64
	var walk func(*LocalNode)
	walk = func(n *LocalNode) {
		for _, c := range n.Children() {
			out = append(out, c.ID())
			walk(c)
		}
	}
	if n := v.Node(id); n != nil {
		walk(n)
	}
	if out == nil {
		out = []uint64{}
	}
	return out
}
