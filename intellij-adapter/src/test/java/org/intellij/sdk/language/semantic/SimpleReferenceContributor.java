// 研究分支 research/pk-builder-native-ast：PsiReferenceContributor。
// 把 SimpleValueReference 贡献到 VALUE 叶子节点（IntelliJ 叶子一律 LeafPsiElement，
// 无法用 createElement 换成自定义 PSI 类，标准做法就是 reference contributor）。
package org.intellij.sdk.language.semantic;

import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.PsiReferenceContributor;
import com.intellij.psi.PsiReferenceProvider;
import com.intellij.psi.PsiReferenceRegistrar;
import com.intellij.util.ProcessingContext;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;

public class SimpleReferenceContributor extends PsiReferenceContributor {
    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        registrar.registerReferenceProvider(
                PlatformPatterns.psiElement(SimpleTypes.VALUE),
                new PsiReferenceProvider() {
                    @Override
                    public PsiReference[] getReferencesByElement(@NotNull PsiElement element,
                                                                  @NotNull ProcessingContext context) {
                        return new PsiReference[]{new SimpleValueReference(element)};
                    }
                });
    }
}
