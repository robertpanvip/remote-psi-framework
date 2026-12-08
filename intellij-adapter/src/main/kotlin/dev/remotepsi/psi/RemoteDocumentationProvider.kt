package dev.remotepsi.psi

import com.intellij.lang.documentation.DocumentationProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import org.jetbrains.annotations.Nullable

/**
 * 方案 A：悬停文档 EP。只展示 Snapshot 已知信息（名称、类型、文本），零 RPC。
 * 语义文档（tsgo hover）列为后续，不在方案 A 范围。
 */
class RemoteDocumentationProvider : DocumentationProvider {
    override fun getQuickNavigateInfo(element: PsiElement?, originalElement: PsiElement?): @Nullable String? {
        if (element !is RemotePsiElement) return null
        val name = (element as? PsiNamedElement)?.name
        val kind = kindOf(element.typeId)
        val sb = StringBuilder("<b>").append(kind).append("</b>")
        if (!name.isNullOrEmpty()) sb.append(" <code>").append(escape(name)).append("</code>")
        sb.append("<br/>Remote PSI · snapshot ").append(java.lang.Long.toUnsignedString(element.factory.snapshotId))
        return sb.toString()
    }

    override fun generateDoc(element: PsiElement?, originalElement: PsiElement?): @Nullable String? =
        getQuickNavigateInfo(element, originalElement)

    companion object {
        private fun kindOf(typeId: Int): String = when (typeId) {
            RemotePsiFactory.TYPE_FUNCTION -> "function"
            RemotePsiFactory.TYPE_PARAM -> "parameter"
            RemotePsiFactory.TYPE_IDENTIFIER -> "identifier"
            else -> "symbol"
        }

        private fun escape(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
