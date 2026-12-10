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

    /**
     * (documentId, snapshotGeneration) → (nodeId → element) 反查表。
     * 评审 P1-2：原全局单表会让不同文档的相同 nodeId 相互覆盖；按文档+代隔离，
     * 换代时用新表整体替换该文档的旧表——旧 PSI 的 userData(NODE_ID) 仍指向旧
     * Snapshot，但反查入口只解析当前代，杜绝跨文档覆盖与陈旧元素泄漏。
     */
    private data class GenKey(val documentId: Long, val generation: Long)
    private val byNodeId = java.util.concurrent.ConcurrentHashMap<GenKey, MutableMap<Long, PsiElement>>()

    /** 由 (documentId, snapshotId, nodeId) 反查当前代原生元素；未找到返回 null。 */
    @JvmStatic
    fun elementOfNodeId(documentId: Long, snapshotId: Long, nodeId: Long): PsiElement? =
        byNodeId[GenKey(documentId, snapshotId)]?.get(nodeId)

    /** 清空某文档的全部代（文档关闭时）；传 documentId=null 清空所有。 */
    @JvmStatic
    @JvmOverloads
    fun clear(documentId: Long? = null) {
        if (documentId == null) byNodeId.clear()
        else byNodeId.keys.removeIf { it.documentId == documentId }
    }

    /**
     * 把 Snapshot nodeId 挂到原生树元素，并建立 (documentId, snapshotId) 隔离的反查表。
     * 前序必须同构：生产路径数量不符直接抛异常（评审 P1-2，ABI 契约不可静默破坏），
     * 与 RealPsiByIdExecutor 的显式失败保持一致。
     * 返回实际挂载数（空树为 0）。
     */
    @JvmStatic
    fun attach(file: PsiFile, reader: SnapshotReader): Int {
        // 收集原生树前序 PsiElement（含 file 根）。
        val elements = ArrayList<PsiElement>()
        collectPreOrder(file, elements)
        val snapCount = reader.nodeTableCount.toInt()
        if (elements.size != snapCount) {
            throw IllegalStateException(
                "NativeTreeIndexer: Snapshot/PSI node count mismatch: " +
                    "documentId=${reader.documentId} snapshotId=${reader.snapshotId} " +
                    "documentVersion=${reader.documentVersion} parserVersion=${reader.parserVersion} " +
                    "snapshotNodes=$snapCount psiNodes=${elements.size}"
            )
        }

        val table = java.util.concurrent.ConcurrentHashMap<Long, PsiElement>()
        for (i in elements.indices) {
            val node = reader.nodeAt(i.toLong())
            if (!node.isValid()) {
                throw IllegalStateException(
                    "NativeTreeIndexer: invalid node at preorder index $i " +
                        "(documentId=${reader.documentId}, snapshotId=${reader.snapshotId})")
            }
            val nodeId = node.nodeId()
            elements[i].putUserData(NODE_ID, nodeId)
            table[nodeId] = elements[i]
        }
        // 换代：整体替换该文档该代的表；旧表不再被强引用，可随旧 PSI 一起 GC。
        byNodeId[GenKey(reader.documentId, reader.snapshotId)] = table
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
