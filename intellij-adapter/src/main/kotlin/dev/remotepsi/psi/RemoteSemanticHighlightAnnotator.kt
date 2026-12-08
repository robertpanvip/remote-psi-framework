package dev.remotepsi.psi

import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import org.jetbrains.annotations.NotNull

/**
 * 语义高亮 Annotator（区别于词法 RemoteSyntaxHighlighter）。
 *
 * 从 SemanticRpcClient.semanticTokens 的本地缓存读取 token 区间（零 RPC、零阻塞），
 * 用 silent annotation 叠加语义 TextAttributesKey。只在 RemotePsiFile 根节点触发一次。
 */
class RemoteSemanticHighlightAnnotator : Annotator {
    override fun annotate(@NotNull element: PsiElement, @NotNull holder: AnnotationHolder) {
        if (element !is com.intellij.psi.PsiFile) return // 只在根文件触发一次
        val ctx = RemotePsiContext.ofFile(element) ?: return
        val rpc = ctx.rpc
        val snapshot = ctx.reader

        val uri = element.virtualFile?.url ?: element.name
        val tokens = rpc.semanticTokens(ctx.snapshotId, ctx.documentVersion, uri)
            ?: return
        if (tokens.isEmpty()) return

        val size = snapshot.sourceTextSize.toInt()
        for (t in tokens) {
            val key = keyOf(t.role) ?: continue
            val start = Math.max(0, Math.min(t.startUtf16, size))
            val end = Math.max(start, Math.min(t.endUtf16, size))
            if (start >= end) continue
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                .range(TextRange(start, end))
                .textAttributes(key)
                .create()
        }
    }

    companion object {
        @JvmField val ROLE_FUNCTION = 1
        @JvmField val ROLE_PARAMETER = 2
        @JvmField val ROLE_VARIABLE = 3

        /** 语义角色 → 平台颜色 key。未知角色返回 null（跳过，不影响词法高亮）。 */
        @JvmStatic
        fun keyOf(role: Int): TextAttributesKey? = when (role) {
            ROLE_FUNCTION -> DefaultLanguageHighlighterColors.FUNCTION_CALL
            ROLE_PARAMETER -> DefaultLanguageHighlighterColors.PARAMETER
            ROLE_VARIABLE -> DefaultLanguageHighlighterColors.LOCAL_VARIABLE
            else -> null
        }
    }
}
