package dev.remotepsi.psi

import com.intellij.lang.documentation.DocumentationProvider
import com.intellij.psi.PsiElement
import org.jetbrains.annotations.Nullable

/**
 * 悬停文档 EP。
 *
 * <p>生产语义装配（TsgoSemanticService）开启时，从 SemanticRpcClient 的 hover
 * 缓存读真实 LSP quickInfo（零 RPC、零 EDT 阻塞）；无缓存/未装配时降级到
 * Snapshot 静态信息（kind + 文本 + snapshotId），与改造前一致。
 */
class RemoteDocumentationProvider : DocumentationProvider {
    override fun getQuickNavigateInfo(element: PsiElement?, originalElement: PsiElement?): @Nullable String? {
        if (element == null) return null
        val ctx = RemotePsiContext.of(element) ?: return null

        // 优先读语义 hover 缓存：按元素的 UTF-16 起点命中预取结果。
        val uri = element.containingFile?.virtualFile?.url ?: element.containingFile?.name
        val offset = element.textRange?.startOffset
        if (uri != null && offset != null) {
            val h = ctx.rpc.hover(ctx.snapshotId, ctx.documentVersion, offset, uri)
            if (h != null && h.contents.isNotBlank()) {
                return "<pre>${escape(h.contents)}</pre>"
            }
        }

        // 降级：Snapshot 静态信息（无语义后端 / 缓存未就绪时）。
        val name = element.text?.trim()?.takeIf { it.isNotEmpty() }
        val kind = kindOf(RemotePsiContext.typeIdOf(element))
        val sb = StringBuilder("<b>").append(kind).append("</b>")
        if (name != null) sb.append(" <code>").append(escape(name)).append("</code>")
        sb.append("<br/>Remote PSI · snapshot ").append(java.lang.Long.toUnsignedString(ctx.snapshotId))
        return sb.toString()
    }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): @Nullable String? =
        getQuickNavigateInfo(element, originalElement)

    companion object {
        private fun kindOf(typeId: Int): String = when (typeId) {
            RemoteTypeIds.TYPE_FUNCTION -> "function"
            RemoteTypeIds.TYPE_PARAM -> "parameter"
            RemoteTypeIds.TYPE_IDENTIFIER -> "identifier"
            else -> "symbol"
        }

        private fun escape(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
