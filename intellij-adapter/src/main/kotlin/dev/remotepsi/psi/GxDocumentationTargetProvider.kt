// IDEA 2026.2 新文档框架（DocumentationTarget）接入。
//
// 背景：新框架的 DocumentationManager.getProviderFromElement 只走
// LanguageDocumentation.forLanguage(language)（即 lang.documentationProvider EP），
// 且该 EP 的语言属性在插件描述符加载期解析——RemotePSI 语言是懒注册的，导致
// lang.documentationProvider 从未生效（provider 类都不实例化）。
// 官方新框架的正确扩展点是 com.intellij.platform.backend.documentation.psiTargetProvider：
// 按元素提供 DocumentationTarget，不依赖 language 字符串解析。本类走这条路径，
// 让 .gx 的 hover/Quick Documentation 显示 gxserver 预取的真实签名。
package dev.remotepsi.psi

import com.intellij.model.Pointer
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.PsiDocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.createSmartPointer
import org.jetbrains.annotations.Nls

/**
 * 为 Remote PSI 元素提供 hover/Quick Documentation 目标。
 * 复用 RemoteDocumentationProvider 的缓存读取逻辑（真实语义 hover → 静态壳降级）。
 */
class GxDocumentationTargetProvider : PsiDocumentationTargetProvider {
    override fun documentationTarget(element: PsiElement, originalElement: PsiElement?): DocumentationTarget? {
        if (RemotePsiContext.of(element) == null) return null
        return GxDocTarget(element.createSmartPointer())
    }

    private class GxDocTarget(private val elementPtr: SmartPsiElementPointer<PsiElement>) : DocumentationTarget {
        override fun createPointer(): Pointer<out DocumentationTarget> = PointerWrapper(elementPtr)

        override fun computePresentation(): TargetPresentation {
            val name = elementPtr.element?.text?.trim()?.take(40) ?: "Remote PSI"
            return TargetPresentation.builder(name).presentation()
        }

        override fun computeDocumentationHint(): @Nls String? = computeHtml()

        override fun computeDocumentation(): DocumentationResult? {
            val html = computeHtml() ?: return null
            return DocumentationResult.documentation(html)
        }

        private fun computeHtml(): String? {
            val element = elementPtr.element ?: return null
            val html = RemoteDocumentationProvider.docHtml(element)
            return if (html.isNullOrBlank()) null else html
        }

        /** 把 SmartPsiElementPointer 适配成新框架要求的 Pointer。 */
        private class PointerWrapper(
            private val ptr: SmartPsiElementPointer<PsiElement>
        ) : Pointer<GxDocTarget> {
            override fun dereference(): GxDocTarget? {
                val e = ptr.element ?: return null
                return GxDocTarget(e.createSmartPointer())
            }
        }
    }
}
