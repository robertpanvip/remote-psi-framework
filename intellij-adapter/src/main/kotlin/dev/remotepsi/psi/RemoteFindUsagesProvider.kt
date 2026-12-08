package dev.remotepsi.psi

import com.intellij.lang.findUsages.FindUsagesProvider
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import org.jetbrains.annotations.NotNull
import org.jetbrains.annotations.Nullable

/**
 * 方案 A：查找引用 EP。只声明“哪些元素可被查找”与展示文本；
 * 真正的引用搜索由平台走 PsiReference（远程 resolve 缓存）与本地词匹配完成。
 * 本类所有方法零 RPC。
 */
class RemoteFindUsagesProvider : FindUsagesProvider {
    override fun canFindUsagesFor(@NotNull element: PsiElement): Boolean = element is PsiNamedElement

    override fun getHelpId(@NotNull element: PsiElement): @Nullable String? = null

    override fun getType(@NotNull element: PsiElement): @NotNull String {
        if (element is RemotePsiElement) {
            val t = element.typeId
            if (t == RemotePsiFactory.TYPE_FUNCTION) return "function"
            if (t == RemotePsiFactory.TYPE_PARAM) return "parameter"
        }
        return "symbol"
    }

    override fun getDescriptiveName(@NotNull element: PsiElement): @NotNull String {
        val n = (element as? PsiNamedElement)?.name
        return n ?: ""
    }

    override fun getNodeText(@NotNull element: PsiElement, useFullName: Boolean): @NotNull String =
        getDescriptiveName(element)
}
