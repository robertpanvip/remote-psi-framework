// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— PSI 方法门面。
//
// 2026-12-09：由 Java 改写为 Kotlin。Kotlin 维护 PSI 树，本门面把 PSI 方法全 byId 化。
// 命名严格对齐 PSI 原生方法：原名 + ById 后缀，例如
//   getParent() -> getParentById(id)      getNextSibling() -> getNextSiblingById(id)
//   resolve()   -> resolveById(id)        getReferences()  -> getReferencesById(id)
// 参数是 id，返回值里的 PSI 元素也是 id，没有 PsiElement 逃逸到 Go。
//
// 归属决策（用户确认 2026-12-09）：resolveById/getReferencesById 留在 Kotlin 侧——
// 树由 Kotlin 维护，PsiReference.resolve 是 IDEA 原生能力，这正是「发命令给 Kotlin
// 让他操作树」的正确分工。Go 只发 id 命令、收 id 结果。
//
// 语言解耦：本门面不写任何语言语义。引用的构造方式通过 ReferenceProvider 注入，
// 默认走 PsiElement.getReferences()（IDEA 标准机制）；Simple 语言在叶子 token 上
// 的引用由 PsiReferenceContributor 贡献、某些平台路径不进 getReferences()，测试时
// 显式注入 SemanticUtil::referencesFor 对齐。真实插件里由语言扩展点自然提供。
package org.intellij.sdk.language.semantic

import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.PsiReference
import com.intellij.psi.util.PsiTreeUtil
import java.util.IdentityHashMap

class PsiByIdService @JvmOverloads constructor(
    private val reg: PsiHandleRegistry,
    private val refProvider: ReferenceProvider = ReferenceProvider { e -> e.references }
) {
    /** 引用来源：默认纯 PSI（IDEA 标准）；语言侧可注入自定义贡献逻辑。 */
    fun interface ReferenceProvider {
        fun referencesFor(e: PsiElement): Array<PsiReference>?
    }

    /** 暴露注册表（显式函数，Java 侧方法名与原 API 一致）。 */
    fun registry(): PsiHandleRegistry = reg

    // ── 导航方法：返回 PSI 元素的地方一律返回 id ──────────────────────────────

    /** PsiElement.getParent() -> getParentById(id)。O(1) 读预建邻接缓存。 */
    fun getParentById(id: Long): Long = reg.parentId(id)

    /** PsiElement.getChildren() -> getChildrenById(id)（含叶子 token）。O(1) 读缓存。 */
    fun getChildrenById(id: Long): LongArray = reg.childrenIds(id)

    /** PsiElement.getFirstChild() -> getFirstChildById(id)。O(1)。 */
    fun getFirstChildById(id: Long): Long = reg.firstChildId(id)

    /** PsiElement.getLastChild() -> getLastChildById(id)。O(1)。 */
    fun getLastChildById(id: Long): Long = reg.lastChildId(id)

    /** PsiElement.getNextSibling() -> getNextSiblingById(id)。O(1)。 */
    fun getNextSiblingById(id: Long): Long = reg.nextSiblingId(id)

    /** PsiElement.getPrevSibling() -> getPrevSiblingById(id)。O(1)。 */
    fun getPrevSiblingById(id: Long): Long = reg.prevSiblingId(id)

    /** PsiElement.getContainingFile() -> getContainingFileById(id)。 */
    fun getContainingFileById(id: Long): Long {
        val e = reg[id] ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(e.containingFile)
    }

    /** PsiTreeUtil.findChildrenOfType(root, Class) -> findChildrenOfTypeById(id, typeName)。 */
    @Suppress("UNCHECKED_CAST")
    fun findChildrenOfTypeById(id: Long, typeName: String): LongArray {
        val e = reg[id] ?: return LongArray(0)
        val clazz = try {
            Class.forName(typeName)
        } catch (ex: ClassNotFoundException) {
            return LongArray(0)
        }
        val found = PsiTreeUtil.findChildrenOfType(
            e, clazz.asSubclass(PsiElement::class.java) as Class<out PsiElement>
        )
        return LongArray(found.size) { i -> reg.idOf(found.elementAt(i)) }
    }

    // ── 语义方法：PSI 插件功能的核心，全部 id 化 ───────────────────────────────

    private fun refsOf(e: PsiElement): Array<PsiReference> =
        refProvider.referencesFor(e) ?: PsiReference.EMPTY_ARRAY

    /** PsiReference.resolve() -> resolveById(id)：引用元素 id → 声明元素 id。 */
    fun resolveById(id: Long): Long {
        val e = reg[id] ?: return PsiHandleRegistry.NULL_ID
        for (ref in refsOf(e)) {
            val target = ref.resolve() ?: continue
            return reg.idOf(target)
        }
        return PsiHandleRegistry.NULL_ID
    }

    /**
     * 引用倒排索引（世代内不可变，懒建）：定义 PsiElement（身份） → 引用它的元素 id[]。
     *
     * 一个 RealPsiByIdExecutor / PsiByIdService 绑定一棵 PSI 树 = 一个 Snapshot 世代；
     * 换代时 ByidTreeService 整体替换 executor，旧 service 连同本索引一起被丢弃，
     * 因此索引一经构建在本世代内永不过期，无需显式失效（docs/19 不可变绑定语义）。
     *
     * 构建逻辑与 [getReferencesByIdScan] 逐字一致：对每个元素取 refsOf(e)，
     * 调 ref.resolve()，用元素身份分组——只是从「每次查询重算」变成「首次查询算一次」。
     */
    private data class RefIndex(val defToRefIds: IdentityHashMap<PsiElement, LongArray>)

    @Volatile
    private var refIndex: RefIndex? = null

    private fun refIndex(): RefIndex {
        refIndex?.let { return it }
        return synchronized(this) {
            refIndex ?: buildRefIndex().also { refIndex = it }
        }
    }

    private fun buildRefIndex(): RefIndex {
        // 身份 key → 引用元素 id 列表。
        // 与 scan 版等价的两个要点：
        //  1) 每个元素 e 对同一 target 最多计一次（scan 版命中后 break）——用 per-e 身份集合去重；
        //  2) e 的 ref resolve 到自身时跳过（对应 scan 版查询 target==e 时 `e === target` 跳过）。
        val acc = IdentityHashMap<PsiElement, MutableList<Long>>()
        for (e in allElements()) {
            val eid = reg.idOf(e)
            val seen = java.util.Collections.newSetFromMap(IdentityHashMap<PsiElement, Boolean>())
            for (ref in refsOf(e)) {
                val target = ref.resolve() ?: continue
                if (target === e) continue
                if (!seen.add(target)) continue
                acc.getOrPut(target) { ArrayList() }.add(eid)
            }
        }
        val frozen = IdentityHashMap<PsiElement, LongArray>()
        for ((def, ids) in acc) frozen[def] = LongArray(ids.size) { ids[it] }
        return RefIndex(frozen)
    }

    /**
     * FindUsages / getReferences() -> getReferencesById(id)：声明 id → 引用元素 id[]。
     * O(命中)：走懒建倒排索引（世代内不可变）；首次查询付一次 O(n×refs) 建索引。
     */
    fun getReferencesById(id: Long): LongArray {
        val target = reg[id] ?: return LongArray(0)
        return refIndex().defToRefIds[target] ?: LongArray(0)
    }

    /**
     * 原始 O(n×refs) 全树扫描实现，保留为对照基准：与 [getReferencesById] 结果必须一致。
     * 供等价性测试与性能对比使用，生产 dispatch 不调用。
     */
    fun getReferencesByIdScan(id: Long): LongArray {
        val target = reg[id] ?: return LongArray(0)
        val out = ArrayList<Long>()
        for (e in allElements()) {
            if (e === target) continue
            for (ref in refsOf(e)) {
                if (target == ref.resolve()) {
                    out.add(reg.idOf(e))
                    break
                }
            }
        }
        return LongArray(out.size) { i -> out[i] }
    }

    /** PsiReference.isReferenceTo() -> isReferenceToById(id, targetId)。
     *  必须同时守卫输入 id、targetId 与 resolve 结果：三者任一为 NULL_ID 都返回 false，
     *  否则非引用元素 resolve 返回 -1 会与 targetId=-1 误判为 true。 */
    fun isReferenceToById(id: Long, targetId: Long): Boolean {
        if (id == PsiHandleRegistry.NULL_ID || targetId == PsiHandleRegistry.NULL_ID) return false
        val resolved = resolveById(id)
        return resolved != PsiHandleRegistry.NULL_ID && resolved == targetId
    }

    private fun allElements(): List<PsiElement> {
        val out = ArrayList<PsiElement>(reg.size())
        for (i in 0 until reg.size()) {
            val e = reg[i.toLong()]
            if (e != null) out.add(e)
        }
        return out
    }

    // ── 标量辅助：不是 PSI 元素，Go 本地 Snapshot 已携带，仅用于对照断言 ───────

    /** PsiElement.getTextRange() -> getTextRangeById(id)。 */
    fun getTextRangeById(id: Long): IntArray {
        val e = reg[id] ?: return intArrayOf(-1, -1)
        val r: TextRange = e.textRange
        return intArrayOf(r.startOffset, r.endOffset)
    }

    /** ASTNode.getElementType() -> getElementTypeById(id)。 */
    fun getElementTypeById(id: Long): String {
        val node = reg.node(id) ?: return ""
        return node.elementType.toString()
    }

    /** PsiNamedElement.getName() -> getNameById(id)。 */
    fun getNameById(id: Long): String? {
        val e = reg[id] ?: return null
        return (e as? PsiNamedElement)?.name
    }

    /** PsiElement.getText() -> getTextById(id)。 */
    fun getTextById(id: Long): String = reg[id]?.text ?: ""

    // ════════════════════════════════════════════════════════════════════════
    // PSI API 覆盖矩阵补齐（docs/20 §9 批次 1–5）。全部 index 空间、纯整数。
    // 命名严格「PSI 原名 + ById」。返回 PsiElement 处一律返回 id；
    // bool/int 标量走 u64 槽；TextRange 走两个 u64 槽。
    // ════════════════════════════════════════════════════════════════════════

    // ── 批次 1：标量导航 ──────────────────────────────────────────────────

    /** PsiElement.findElementAt(offset) -> findElementByIdAtById(id, offset)。offset 相对该元素。 */
    fun findElementByIdAtById(id: Long, offset: Int): Long =
        reg.idOf(reg[id]?.findElementAt(offset))

    /** PsiElement.findReferenceAt(offset) -> 该偏移处引用所属元素的 id。 */
    fun findReferenceElementByIdAtById(id: Long, offset: Int): Long {
        val e = reg[id] ?: return PsiHandleRegistry.NULL_ID
        // PSI 标准路径优先；注入式引用（测试 harness 手动构造）可能不走 findReferenceAt，
        // 回退到 refsOf 中 range 覆盖 offset 的引用，保证语义一致。
        val std = e.findReferenceAt(offset)
        if (std != null) return reg.idOf(std.element)
        for (ref in refsOf(e)) {
            val r = ref.rangeInElement
            if (offset >= r.startOffset && offset < r.endOffset) return reg.idOf(ref.element)
        }
        return PsiHandleRegistry.NULL_ID
    }

    /** PsiElement.getTextRangeInParent() -> [start,end]（相对父元素）。 */
    fun getTextRangeInParentById(id: Long): IntArray {
        val r = reg[id]?.textRangeInParent ?: return intArrayOf(-1, -1)
        return intArrayOf(r.startOffset, r.endOffset)
    }

    /** PsiElement.getStartOffsetInParent() -> int。 */
    fun getStartOffsetInParentById(id: Long): Int =
        if (reg[id] == null) -1 else reg[id]!!.startOffsetInParent

    /** PsiElement.getTextLength() -> int。 */
    fun getTextLengthById(id: Long): Int = reg[id]?.textLength ?: -1

    /** PsiElement.getTextOffset() -> int。 */
    fun getTextOffsetById(id: Long): Int = reg[id]?.textOffset ?: -1

    // ── 批次 2：元素关系 ──────────────────────────────────────────────────

    /** PsiElement.getNavigationElement() -> id。 */
    fun getNavigationElementById(id: Long): Long =
        reg.idOf(reg[id]?.navigationElement)

    /** PsiElement.getOriginalElement() -> id。 */
    fun getOriginalElementById(id: Long): Long =
        reg.idOf(reg[id]?.originalElement)

    /** PsiElement.getContext() -> id。 */
    fun getContextById(id: Long): Long = reg.idOf(reg[id]?.context)

    /** PsiElement.isEquivalentTo(other) -> bool。 */
    fun isEquivalentToById(id: Long, otherId: Long): Boolean {
        val a = reg[id] ?: return false
        val b = reg[otherId] ?: return false
        return a.isEquivalentTo(b)
    }

    /** PsiElement.isValid() -> bool（原生树恒 true）。 */
    fun isValidById(id: Long): Boolean = reg[id]?.isValid ?: false

    /** PsiElement.isPhysical() -> bool（LightVirtualFile 测试树为 false，生产文件为 true）。 */
    fun isPhysicalById(id: Long): Boolean = reg[id]?.isPhysical ?: false

    /** PsiElement.isWritable() -> bool。 */
    fun isWritableById(id: Long): Boolean = reg[id]?.isWritable ?: false

    /** PsiElement.textContains(char) -> bool；char 以 u64 低位传入。 */
    fun textContainsById(id: Long, ch: Long): Boolean =
        reg[id]?.textContains(ch.toInt().toChar()) ?: false

    // ── 批次 3：PsiReference 属性（对元素 id 取其首个引用） ──────────────

    /** 元素 id 的第一个 PsiReference；无引用返回 null。 */
    private fun firstRef(id: Long): PsiReference? = reg[id]?.let { refsOf(it).firstOrNull() }

    /** PsiReference.getElement() -> 引用所属元素 id（即 owner）。 */
    fun getReferenceElementById(id: Long): Long = reg.idOf(firstRef(id)?.element)

    /** PsiReference.getRangeInElement() -> [start,end]（相对 owner）。 */
    fun getRangeInElementById(id: Long): IntArray {
        val r = firstRef(id)?.rangeInElement ?: return intArrayOf(-1, -1)
        return intArrayOf(r.startOffset, r.endOffset)
    }

    /** PsiReference.getAbsoluteRange() -> [start,end]（相对文件）。 */
    fun getAbsoluteRangeById(id: Long): IntArray {
        val r = firstRef(id)?.absoluteRange ?: return intArrayOf(-1, -1)
        return intArrayOf(r.startOffset, r.endOffset)
    }

    /** PsiReference.isSoft() -> bool。 */
    fun isSoftById(id: Long): Boolean = firstRef(id)?.isSoft ?: false

    // ── 批次 4–5：PsiTreeUtil 常用工具（按 typeId 数字过滤） ──────────────
    // 硬切树的 elementType 名为 "TYPE_<id>"（生产 Snapshot TypeID），
    // 无法按 Class<T> 匹配（原生 wrapper 元素无语言子类），故统一按 typeId 数字过滤。

    /** 元素 index 的协议 typeId：TYPE_<id> 取数字；文件根含 FILE -> 1；否则 -1。 */
    private fun typeIdOf(id: Long): Long {
        val name = reg[id]?.node?.elementType?.toString() ?: return -1
        if (name.startsWith("TYPE_")) return name.substring(5).toLongOrNull() ?: -1
        if (name.contains("FILE", ignoreCase = true)) return 1
        return -1
    }

    /** 递归收集所有后代 id（不含自身），走 O(1) 邻接缓存。 */
    private fun collectDescendants(id: Long, out: MutableList<Long>) {
        for (c in reg.childrenIds(id)) { out.add(c); collectDescendants(c, out) }
    }

    /** 后代（递归）中第一个 typeId 匹配者；findChildOfType/getChildOfType 语义。 */
    fun findChildOfTypeById(id: Long, typeId: Long): Long {
        val out = ArrayList<Long>(); collectDescendants(id, out)
        for (c in out) if (typeIdOf(c) == typeId) return c
        return PsiHandleRegistry.NULL_ID
    }

    /** 后代（递归）中全部 typeId 匹配者；getChildrenOfType/collectElementsOfType 语义。 */
    fun getChildrenOfTypeById(id: Long, typeId: Long): LongArray {
        val out = ArrayList<Long>(); collectDescendants(id, out)
        val r = out.filter { typeIdOf(it) == typeId }
        return LongArray(r.size) { r[it] }
    }

    /** 后代（递归）中 typeId 属于给定集合者；findChildrenOfAnyType 语义。 */
    fun findChildrenOfAnyTypeById(id: Long, typeIds: LongArray): LongArray {
        val set = typeIds.toHashSet()
        val out = ArrayList<Long>(); collectDescendants(id, out)
        val r = out.filter { typeIdOf(it) in set }
        return LongArray(r.size) { r[it] }
    }

    /** 后代（递归）中 typeId 匹配者的数量；countChildrenOfType 语义。 */
    fun countChildrenOfTypeById(id: Long, typeId: Long): Int {
        val out = ArrayList<Long>(); collectDescendants(id, out)
        return out.count { typeIdOf(it) == typeId }
    }

    /** 元素自身 typeId 是否等于给定值；instanceOf 语义。 */
    fun instanceOfById(id: Long, typeId: Long): Boolean = typeIdOf(id) == typeId

    /** 沿 parent 链向上找 typeId 匹配者；strict=true 从父开始，false 含自身。 */
    fun getParentOfTypeById(id: Long, typeId: Long, strict: Boolean): Long {
        var cur = if (strict) reg.parentId(id) else id
        while (cur != PsiHandleRegistry.NULL_ID) {
            if (typeIdOf(cur) == typeId) return cur
            cur = reg.parentId(cur)
        }
        return PsiHandleRegistry.NULL_ID
    }

    /** getNonStrictParentOfType：含自身的向上查找。 */
    fun getNonStrictParentOfTypeById(id: Long, typeId: Long): Long =
        getParentOfTypeById(id, typeId, false)

    /** getTopmostParentOfType：沿 parent 链最顶（离根最近）的匹配者。 */
    fun getTopmostParentOfTypeById(id: Long, typeId: Long): Long {
        var top = PsiHandleRegistry.NULL_ID
        var cur = reg.parentId(id)
        while (cur != PsiHandleRegistry.NULL_ID) {
            if (typeIdOf(cur) == typeId) top = cur
            cur = reg.parentId(cur)
        }
        return top
    }

    /** getContextOfType/getFirstContext：沿 context 链（原生树等价 parent 链）找匹配者。 */
    fun getContextOfTypeById(id: Long, typeId: Long, strict: Boolean): Long =
        getParentOfTypeById(id, typeId, strict)

    /** treeWalkUp：沿 parent 链收集所有 typeId 匹配者（Processor 回调改为 id 列表）。 */
    fun treeWalkUpById(id: Long, typeId: Long): LongArray {
        val out = ArrayList<Long>()
        var cur = id
        while (cur != PsiHandleRegistry.NULL_ID) {
            if (typeIdOf(cur) == typeId) out.add(cur)
            cur = reg.parentId(cur)
        }
        return LongArray(out.size) { out[it] }
    }

    /** getDeepestFirst：沿 firstChild 链下钻到最深最左。 */
    fun getDeepestFirstById(id: Long): Long {
        var cur = id
        while (true) {
            val fc = reg.firstChildId(cur)
            if (fc == PsiHandleRegistry.NULL_ID) return cur
            cur = fc
        }
    }

    /** getDeepestLast：沿 lastChild 链下钻到最深最右。 */
    fun getDeepestLastById(id: Long): Long {
        var cur = id
        while (true) {
            val lc = reg.lastChildId(cur)
            if (lc == PsiHandleRegistry.NULL_ID) return cur
            cur = lc
        }
    }

    /** PsiTreeUtil.isAncestor(ancestor, descendant, strict) -> bool。 */
    fun isAncestorById(ancestorId: Long, descendantId: Long, strict: Boolean): Boolean {
        val a = reg[ancestorId] ?: return false
        val d = reg[descendantId] ?: return false
        return PsiTreeUtil.isAncestor(a, d, strict)
    }

    /** getDepth：descendant 相对 ancestor 的 parent 链深度；非祖先关系返回 -1。 */
    fun getDepthById(ancestorId: Long, descendantId: Long): Int {
        var cur = descendantId
        var depth = 0
        while (cur != PsiHandleRegistry.NULL_ID) {
            if (cur == ancestorId) return depth
            cur = reg.parentId(cur); depth++
        }
        return -1
    }

    /** findCommonContext：两元素的最近公共祖先 id。 */
    fun findCommonContextById(aId: Long, bId: Long): Long {
        val a = reg[aId] ?: return PsiHandleRegistry.NULL_ID
        val b = reg[bId] ?: return PsiHandleRegistry.NULL_ID
        return reg.idOf(PsiTreeUtil.findCommonContext(a, b))
    }

    /** findElementOfClassAtOffset：从 offset 处元素沿 parent 链找 typeId 匹配者。 */
    fun findElementOfClassAtOffsetById(
        fileId: Long, offset: Int, typeId: Long, strict: Boolean
    ): Long {
        val file = reg[fileId] as? PsiFile ?: return PsiHandleRegistry.NULL_ID
        val at = file.findElementAt(offset) ?: return PsiHandleRegistry.NULL_ID
        var cur = if (strict) reg.idOf(at) else reg.idOf(at)
        while (cur != PsiHandleRegistry.NULL_ID) {
            if (typeIdOf(cur) == typeId) return cur
            cur = reg.parentId(cur)
        }
        return PsiHandleRegistry.NULL_ID
    }

    /** leaf 导航：PsiTreeUtil.nextLeaf/prevLeaf/nextCodeLeaf/nextVisibleLeaf。 */
    fun nextLeafById(id: Long): Long = reg[id]?.let { reg.idOf(PsiTreeUtil.nextLeaf(it)) } ?: PsiHandleRegistry.NULL_ID
    fun prevLeafById(id: Long): Long = reg[id]?.let { reg.idOf(PsiTreeUtil.prevLeaf(it)) } ?: PsiHandleRegistry.NULL_ID
    fun nextCodeLeafById(id: Long): Long = reg[id]?.let { reg.idOf(PsiTreeUtil.nextCodeLeaf(it)) } ?: PsiHandleRegistry.NULL_ID
    fun nextVisibleLeafById(id: Long): Long = reg[id]?.let { reg.idOf(PsiTreeUtil.nextVisibleLeaf(it)) } ?: PsiHandleRegistry.NULL_ID

    /** collectElements：所有后代 id（不含自身）。 */
    fun collectElementsById(id: Long): LongArray {
        val out = ArrayList<Long>(); collectDescendants(id, out)
        return LongArray(out.size) { out[it] }
    }
}
