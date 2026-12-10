// 原生 PSI 文件的语义上下文（硬切后替代旧 RemotePsiFactory 的上下文载体）。
//
// 旧影子树把 SnapshotReader/rpc/snapshotId 存在 RemotePsiFactory 里，扩展点靠
// instanceof RemotePsiFile → getFactory() 取。原生树没有 factory，改用 IDEA 标准的
// PsiElement userData 挂载同一份上下文，扩展点统一通过 RemotePsiContext.of(file) 读取。
//
// 这样所有扩展点不再依赖任何影子 PSI 类型，Kotlin 侧仍零语言语义——上下文只是
// (reader, rpc, documentId) 三元组，由建树入口注入。
package dev.remotepsi.psi

import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.openapi.util.Key
import dev.remotepsi.reader.SnapshotReader

class RemotePsiContext(
    val reader: SnapshotReader,
    val rpc: SemanticRpcClient,
    val documentId: Long
) {
    val snapshotId: Long = reader.snapshotId
    val documentVersion: Long = reader.documentVersion

    companion object {
        private val KEY: Key<RemotePsiContext> = Key.create("remotepsi.native.context")

        /** 注入上下文到原生 PsiFile（建树入口调用）。 */
        @JvmStatic
        fun attach(file: PsiFile, ctx: RemotePsiContext) {
            file.putUserData(KEY, ctx)
        }

        /** 从任意 PsiElement 取上下文：先查自身，再沿 containingFile 找。 */
        @JvmStatic
        fun of(element: PsiElement?): RemotePsiContext? {
            if (element == null) return null
            var e: PsiElement? = element
            while (e != null) {
                val ctx = e.getUserData(KEY)
                if (ctx != null) return ctx
                if (e is PsiFile) break
                e = e.parent
            }
            val file = element.containingFile ?: return null
            return file.getUserData(KEY)
        }

        /** 从 PsiFile 取上下文。 */
        @JvmStatic
        fun ofFile(file: PsiFile?): RemotePsiContext? = file?.getUserData(KEY)

        /** 取元素对应的 Snapshot nodeId（供语义 RPC：resolve/rename/findUsages）。 */
        @JvmStatic
        fun snapshotNodeIdOf(element: PsiElement?): Long =
            dev.remotepsi.nativeast.NativeTreeIndexer.nodeIdOf(element)

        /**
         * 取元素的协议 typeId（原生树 elementType 名为 "TYPE_<id>"）。
         * 非该格式返回 -1。零语言语义：只是数字解析。
         */
        @JvmStatic
        fun typeIdOf(element: PsiElement?): Int {
            val name = element?.node?.elementType?.toString() ?: return -1
            // 文件根用 IFileElementType（toString 含 "FILE"），对应协议 TYPE_FILE=1。
            if (!name.startsWith("TYPE_")) {
                if (name.contains("FILE", ignoreCase = true)) return RemoteTypeIds.TYPE_FILE
                return -1
            }
            return try { name.substring(5).toInt() } catch (e: NumberFormatException) { -1 }
        }

        /** 经语义 RPC 解析元素到目标原生元素；无目标/过期返回 null。 */
        @JvmStatic
        fun resolveElement(element: PsiElement?): PsiElement? {
            val ctx = of(element) ?: return null
            val nodeId = snapshotNodeIdOf(element)
            if (nodeId == SnapshotReader.INVALID_INDEX) return null
            val target = ctx.rpc.resolve(ctx.snapshotId, ctx.documentVersion, nodeId) ?: return null
            // 按 (documentId, snapshotId) 反查，避免跨文档/跨代 nodeId 覆盖（评审 P1-2）。
            return dev.remotepsi.nativeast.NativeTreeIndexer.elementOfNodeId(
                ctx.documentId, ctx.snapshotId, target)
        }
    }
}
