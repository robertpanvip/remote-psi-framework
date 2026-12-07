package dev.remotepsi.psi;

import com.intellij.lang.findUsages.FindUsagesProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 方案 A：查找引用 EP。只声明“哪些元素可被查找”与展示文本；
 * 真正的引用搜索由平台走 PsiReference（远程 resolve 缓存）与本地词匹配完成。
 * 本类所有方法零 RPC。
 */
public final class RemoteFindUsagesProvider implements FindUsagesProvider {
    @Override
    public boolean canFindUsagesFor(@NotNull PsiElement element) {
        return element instanceof PsiNamedElement;
    }

    @Override
    public @Nullable String getHelpId(@NotNull PsiElement element) { return null; }

    @Override
    public @NotNull String getType(@NotNull PsiElement element) {
        if (element instanceof RemotePsiElement) {
            int t = ((RemotePsiElement) element).getTypeId();
            if (t == RemotePsiFactory.TYPE_FUNCTION) return "function";
            if (t == RemotePsiFactory.TYPE_PARAM) return "parameter";
        }
        return "symbol";
    }

    @Override
    public @NotNull String getDescriptiveName(@NotNull PsiElement element) {
        if (element instanceof PsiNamedElement) {
            String n = ((PsiNamedElement) element).getName();
            return n == null ? "" : n;
        }
        return "";
    }

    @Override
    public @NotNull String getNodeText(@NotNull PsiElement element, boolean useFullName) {
        return getDescriptiveName(element);
    }
}
