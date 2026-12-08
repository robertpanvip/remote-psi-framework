package dev.remotepsi.psi

import com.intellij.lang.documentation.DocumentationProvider
import com.intellij.psi.PsiElement
import org.jetbrains.annotations.Nullable

/**
 * 悬停文档 EP（硬切后操作原生 PSI 树）。
 *
 * <p>只展示 Snapshot 已知信息（类型、文本、snapshotId），零 RPC。
 * 原生树经 RemotePsiContext 读取 typeId / snapshotId，不再依赖影子 PSI 类型。
 */
class RemoteDocumentationProvider : DocumentationProvider {
    override fun getQuickNavigateInfo(element: PsiElement?, originalElement: PsiElement?): @Nullable String? {
        if (element == null) return null
        val ctx = RemotePsiContext.of(element) ?: return null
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
