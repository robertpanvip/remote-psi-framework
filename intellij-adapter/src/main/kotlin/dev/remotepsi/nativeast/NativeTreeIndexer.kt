// 原生树 ↔ Snapshot 节点索引器（硬切后语义扩展点的 nodeId 来源）。
//
// 原生 PsiFile 由 SnapshotTreeBuilder 前序生成，与 Snapshot 节点表的前序 index 同构：
//   PsiHandleRegistry 的 id（0..n-1，AST 前序） ↔ Snapshot 节点表 index（0..n-1，前序）。
// 本类在前序遍历时把 Snapshot 的 nodeId（stableID 位模式，供 Go rpc 使用）挂到
// 对应 PsiElement 的 userData；扩展点经 RemotePsiContext.snapshotNodeIdOf(el) 读取。
//
// 若因 PsiBuilder 插入/合并节点导致两棵树节点数不同，则放弃挂载（语义操作安全降级为空），
// 绝不错位挂 nodeId——错误 id 会让 rpc 操作错节点，比不操作更糟。
package dev.remotepsi.nativeast

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.openapi.util.Key
import dev.remotepsi.reader.SnapshotReader

object NativeTreeIndexer {
    private val NODE_ID: Key<Long> = Key.create("remotepsi.native.snapshotNodeId")

    /** 取元素对应的 Snapshot nodeId；未挂载返回 SnapshotReader.INVALID_INDEX。 */
    @JvmStatic
    fun nodeIdOf(e: PsiElement?): Long = e?.getUserData(NODE_ID) ?: SnapshotReader.INVALID_INDEX

    /** nodeId → element 反查表（attach 时填充；供 resolve 目标定位）。 */
    private val byNodeId = java.util.concurrent.ConcurrentHashMap<Long, PsiElement>()

    /** 由 Snapshot nodeId 反查原生元素；未找到返回 null。 */
    @JvmStatic
    fun elementOfNodeId(nodeId: Long): PsiElement? = byNodeId[nodeId]

    /** 清空反查表（换代/卸载时）。 */
    @JvmStatic
    fun clear() { byNodeId.clear() }

    /**
     * 把 Snapshot nodeId 挂到原生树元素。前序对齐，数量不符则整体放弃。
     * 返回实际挂载数（0 = 放弃/空树）。
     */
    @JvmStatic
    fun attach(file: PsiFile, reader: SnapshotReader): Int {
        // 收集原生树前序 PsiElement（含 file 根）。
        val elements = ArrayList<PsiElement>()
        collectPreOrder(file, elements)
        val snapCount = reader.nodeTableCount.toInt()
        if (elements.size != snapCount) return 0 // 不同构：安全降级

        for (i in elements.indices) {
            val node = reader.nodeAt(i.toLong())
            if (!node.isValid()) return 0
            val nodeId = node.nodeId()
            elements[i].putUserData(NODE_ID, nodeId)
            byNodeId[nodeId] = elements[i]
        }
        return elements.size
    }

    /** AST 前序：自身 + 每个 child 递归（与 PsiHandleRegistry.indexTree 同序）。 */
    private fun collectPreOrder(e: PsiElement, out: MutableList<PsiElement>) {
        out.add(e)
        var c = e.firstChild
        while (c != null) {
            collectPreOrder(c, out)
            c = c.nextSibling
        }
    }
}
