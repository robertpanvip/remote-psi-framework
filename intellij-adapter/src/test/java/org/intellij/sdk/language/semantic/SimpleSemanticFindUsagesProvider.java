// 研究分支 research/pk-builder-native-ast：语义扩展点 —— FindUsagesProvider。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.cacheBuilder.DefaultWordsScanner;
import com.intellij.lang.cacheBuilder.WordsScanner;
import com.intellij.lang.findUsages.FindUsagesProvider;
import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class SimpleSemanticFindUsagesProvider implements FindUsagesProvider {
    @Override
    public @Nullable WordsScanner getWordsScanner() {
        return null;
    }

    @Override
    public boolean canFindUsagesFor(@NotNull PsiElement psiElement) {
        return psiElement instanceof SimplePropertyElement;
    }

    @Override
    public @NotNull String getHelpId(@NotNull PsiElement psiElement) {
        return "find.usages.simple.property";
    }

    @Override
    public @NotNull String getType(@NotNull PsiElement element) {
        return "property";
    }

    @Override
    public @NotNull String getDescriptiveName(@NotNull PsiElement element) {
        if (element instanceof SimplePropertyElement) {
            String n = ((SimplePropertyElement) element).getName();
            return n == null ? "<anonymous>" : n;
        }
        return element.getText();
    }

    @Override
    public @NotNull String getNodeText(@NotNull PsiElement element, boolean useFullName) {
        return getDescriptiveName(element);
    }
}
