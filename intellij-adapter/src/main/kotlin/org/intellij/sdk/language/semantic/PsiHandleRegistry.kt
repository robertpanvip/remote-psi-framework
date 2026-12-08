// 研究分支 research/pk-builder-native-ast：全句柄 byId 协议 —— id 注册表。
//
// 2026-12-09：由 Java 改写为 Kotlin。Kotlin 是 PSI 树的所有者与维护者。
// id ↔ ASTNode 双向注册表。id 用树的前序序号（uint64，从 0 起），
// 建树后一次 AST 前序遍历建立。核心存 ASTNode 而非 PsiElement——叶子 token 的
// PsiElement.getNode() 可能与原 ASTNode 不是同一对象，elementType 判定必须走
// ASTNode 才稳定。Go 侧持有同一套 id（由协议事件顺序确定），跨语言只有整数。
package org.intellij.sdk.language.semantic

import com.intellij.lang.ASTNode
import com.intellij.psi.PsiElement
import java.util.IdentityHashMap

class PsiHandleRegistry {
    companion object {
        /** 空句柄。Go 侧统一用 UINT64_MAX / -1 表示。 */
        const val NULL_ID: Long = -1L
    }

    private val byId = ArrayList<ASTNode>()
    private val byNode = IdentityHashMap<ASTNode, Long>()

    /** 注册单个 AST 节点，已注册则返回既有 id（幂等）。 */
    fun register(node: ASTNode?): Long {
        if (node == null) return NULL_ID
        byNode[node]?.let { return it }
        val id = byId.size.toLong()
        byId.add(node)
        byNode[node] = id
        return id
    }

    /** 注册单个 PsiElement（取其 AST 节点），用于语义链路上发现的新节点。 */
    fun register(e: PsiElement?): Long = if (e == null) NULL_ID else register(e.node)

    /**
     * AST 前序遍历整棵树并为每个节点分配 id。根节点固定为 0。
     * 必须走 AST 树（ASTNode.firstChildNode），不能用 PsiElement.children：
     * 后者会跳过部分叶子 token（KEY/SEPARATOR/VALUE），导致引用节点无法注册。
     * Go 事件本来就是 AST 级别，AST 遍历与 Snapshot NodeRecord 一一对应。
     */
    fun indexTree(root: PsiElement?): Long {
        byId.clear()
        byNode.clear()
        if (root == null) return NULL_ID
        val ast = root.node ?: return NULL_ID
        walkAst(ast)
        return 0L
    }

    private fun walkAst(node: ASTNode) {
        register(node)
        var c = node.firstChildNode
        while (c != null) {
            walkAst(c)
            c = c.treeNext
        }
    }

    /** id → ASTNode。越界 / NULL_ID 返回 null。 */
    fun node(id: Long): ASTNode? =
        if (id < 0 || id >= byId.size) null else byId[id.toInt()]

    /** id → PsiElement。 */
    operator fun get(id: Long): PsiElement? = node(id)?.psi

    /** ASTNode → id。未注册返回 NULL_ID。 */
    fun idOfNode(node: ASTNode?): Long = node?.let { byNode[it] } ?: NULL_ID

    /** PsiElement → id（先取 element 自己的 node；若为未注册的包装 node 则全表按 identity 找其 psi）。 */
    fun idOf(e: PsiElement?): Long {
        if (e == null) return NULL_ID
        val id = idOfNode(e.node)
        if (id != NULL_ID) return id
        // 叶子节点：getPsi().getNode() 可能返回不同的包装 node，按 psi identity 兜底。
        for (i in byId.indices) {
            if (e === byId[i].psi) return i.toLong()
        }
        return NULL_ID
    }

    fun size(): Int = byId.size
}
