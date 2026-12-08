// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— id 注册表（O(1) 邻接缓存）。
//
// 2026-12-09：由 Java 改写为 Kotlin。Kotlin 是 PSI 树的所有者与维护者。
// 2026-12-10：用户指出 getParentById 疑似线性查找。本版一次性预建 id→邻接数组，
//   所有导航方法（parent/children/sibling）都是纯 O(1) 数组读取；并建 byPsi
//   让 PsiElement→id 也 O(1)，彻底消除旧版 idOf(e) 的全表线性扫描。
//
// id 用树的前序序号（uint64，从 0 起），建树后一次 AST 前序遍历建立。
// 核心存 ASTNode 而非 PsiElement——叶子 token 的 PsiElement.getNode() 可能与原
// ASTNode 不是同一对象，elementType 判定必须走 ASTNode 才稳定。Go 侧持有同一套 id。
package org.intellij.sdk.language.semantic

import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import java.util.IdentityHashMap

class PsiHandleRegistry {
    companion object {
        /** 空句柄。Go 侧统一用 UINT64_MAX / -1 表示。 */
        const val NULL_ID: Long = -1L
    }

    // ---- 核心三表：id ↔ ASTNode / PsiElement，全部 O(1) ----
    private val byId = ArrayList<ASTNode>()
    private val byNode = IdentityHashMap<ASTNode, Long>()
    /** PsiElement → id（叶子包装节点的 getPsi() 与 ASTNode.getPsi() 同一对象，直接查表）。 */
    private val byPsi = IdentityHashMap<PsiElement, Long>()

    // ---- 预建邻接缓存：下标=id，值=邻接 id（NULL_ID 表示无）----
    private var parentOf: LongArray = LongArray(0)
    private var firstChildOf: LongArray = LongArray(0)
    private var lastChildOf: LongArray = LongArray(0)
    private var nextSiblingOf: LongArray = LongArray(0)
    private var prevSiblingOf: LongArray = LongArray(0)
    private var childrenOf: Array<LongArray> = emptyArray()

    /** 注册单个 AST 节点，已注册则返回既有 id（幂等）。 */
    fun register(node: ASTNode?): Long {
        if (node == null) return NULL_ID
        byNode[node]?.let { return it }
        val id = byId.size.toLong()
        byId.add(node)
        byNode[node] = id
        node.psi?.let { byPsi[it] = id }
        return id
    }

    /** 注册单个 PsiElement（取其 AST 节点），用于语义链路上发现的新节点。 */
    fun register(e: PsiElement?): Long = if (e == null) NULL_ID else register(e.node)

    /**
     * AST 前序遍历整棵树并为每个节点分配 id。根节点固定为 0。
     * 必须走 AST 树（ASTNode.firstChildNode），不能用 PsiElement.children：
     * 后者会跳过部分叶子 token（KEY/SEPARATOR/VALUE），导致引用节点无法注册。
     *
     * 遍历同时建立全部邻接缓存（parent/first/last/next/prev/children），
     * 让后续所有 getXxxById 都是 O(1) 数组读取——这是本版相对旧版的关键改进。
     */
    fun indexTree(root: PsiElement?): Long {
        clear()
        if (root == null) return NULL_ID
        val ast = root.node ?: return NULL_ID

        // 第一步：前序遍历分配 id（register 顺带建 byNode/byPsi）
        fun assign(node: ASTNode) {
            register(node)
            var c = node.firstChildNode
            while (c != null) { assign(c); c = c.treeNext }
        }
        assign(ast)

        // 第二步：用已分配的 id 填邻接数组（迭代，避免深层递归）
        val n = byId.size
        parentOf = LongArray(n) { NULL_ID }
        firstChildOf = LongArray(n) { NULL_ID }
        lastChildOf = LongArray(n) { NULL_ID }
        nextSiblingOf = LongArray(n) { NULL_ID }
        prevSiblingOf = LongArray(n) { NULL_ID }
        childrenOf = Array(n) { LongArray(0) }

        for (id in 0 until n) {
            val node = byId[id]
            var prevChildId = NULL_ID
            var c = node.firstChildNode
            val kids = ArrayList<Long>()
            while (c != null) {
                val childId = byNode[c] ?: NULL_ID
                if (childId != NULL_ID) {
                    kids.add(childId)
                    parentOf[childId.toInt()] = id.toLong()
                    if (prevChildId == NULL_ID) firstChildOf[id] = childId
                    else nextSiblingOf[prevChildId.toInt()] = childId
                    prevSiblingOf[childId.toInt()] = prevChildId
                    prevChildId = childId
                }
                c = c.treeNext
            }
            if (prevChildId != NULL_ID) lastChildOf[id] = prevChildId
            childrenOf[id] = LongArray(kids.size) { i -> kids[i] }
        }
        return 0L
    }

    private fun clear() {
        byId.clear(); byNode.clear(); byPsi.clear()
        parentOf = LongArray(0); firstChildOf = LongArray(0); lastChildOf = LongArray(0)
        nextSiblingOf = LongArray(0); prevSiblingOf = LongArray(0); childrenOf = emptyArray()
    }

    // ---- O(1) 查询 ----

    /** id → ASTNode。越界 / NULL_ID 返回 null。 */
    fun node(id: Long): ASTNode? =
        if (id < 0 || id >= byId.size) null else byId[id.toInt()]

    /** id → PsiElement。 */
    operator fun get(id: Long): PsiElement? = node(id)?.psi

    /** ASTNode → id。O(1)。 */
    fun idOfNode(node: ASTNode?): Long = node?.let { byNode[it] } ?: NULL_ID

    /** PsiElement → id。O(1)——直接查 byPsi，不再全表扫描。 */
    fun idOf(e: PsiElement?): Long = e?.let { byPsi[it] } ?: NULL_ID

    fun parentId(id: Long): Long = at(parentOf, id)
    fun firstChildId(id: Long): Long = at(firstChildOf, id)
    fun lastChildId(id: Long): Long = at(lastChildOf, id)
    fun nextSiblingId(id: Long): Long = at(nextSiblingOf, id)
    fun prevSiblingId(id: Long): Long = at(prevSiblingOf, id)
    fun childrenIds(id: Long): LongArray =
        if (id < 0 || id >= childrenOf.size) LongArray(0) else childrenOf[id.toInt()]

    private fun at(arr: LongArray, id: Long): Long =
        if (id < 0 || id >= arr.size) NULL_ID else arr[id.toInt()]

    fun size(): Int = byId.size
}
