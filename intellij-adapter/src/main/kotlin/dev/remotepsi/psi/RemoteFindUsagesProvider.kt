package dev.remotepsi.psi

import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable

/**
 * 查找引用 EP（硬切后操作原生 PSI 树）。
 *
 * <p>只声明"哪些元素可被查找"与展示文本；真正的引用搜索由平台走 PsiReference
 * 与本地词匹配完成，零 RPC。原生树用 TYPE_&lt;typeId&gt; elementType 判定类型，
 * 经 RemotePsiContext 读取，不再依赖任何影子 PSI 类型。
 */
class RemoteFindUsagesProvider : FindUsagesProvider {
    override fun canFindUsagesFor(@NotNull element: PsiElement): Boolean {
        if (RemotePsiContext.of(element) == null) return false
        val id = RemotePsiContext.typeIdOf(element)
        return id == RemoteTypeIds.TYPE_FUNCTION || id == RemoteTypeIds.TYPE_PARAM ||
                id == RemoteTypeIds.TYPE_IDENTIFIER || element.text?.isNotEmpty() == true
    }

    override fun getHelpId(@NotNull element: PsiElement): @Nullable String? = null

    override fun getType(@NotNull element: PsiElement): @NotNull String = when (RemotePsiContext.typeIdOf(element)) {
        RemoteTypeIds.TYPE_FUNCTION -> "function"
        RemoteTypeIds.TYPE_PARAM -> "parameter"
        RemoteTypeIds.TYPE_IDENTIFIER -> "identifier"
        else -> "symbol"
    }

    override fun getDescriptiveName(@NotNull element: PsiElement): @NotNull String =
        element.text?.trim()?.takeIf { it.isNotEmpty() } ?: ""

    override fun getNodeText(@NotNull element: PsiElement, useFullName: Boolean): @NotNull String =
        getDescriptiveName(element)
}
