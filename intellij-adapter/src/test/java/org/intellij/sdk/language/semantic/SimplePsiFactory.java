// 研究分支 research/pk-builder-native-ast：语义生态 PoC。
// 按 elementType 把 Go 事件驱动的原生 ASTNode 分派到具体 PSI 类，
// 使 PsiTreeUtil.findChildrenOfType(具体类) 与 getReferences()/PsiNamedElement 可用。
package org.intellij.sdk.language.semantic;

import com.intellij.extapi.psi.ASTWrapperPsiElement;
import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;

public final class SimplePsiFactory {
    private SimplePsiFactory() {}

    public static @NotNull PsiElement createElement(@NotNull ASTNode node) {
        if (node.getElementType() == SimpleTypes.PROPERTY) {
            return new SimplePropertyElement(node);
        }
        // VALUE/KEY/SEPARATOR 是叶子 token，IntelliJ 固定用 LeafPsiElement 包装，
        // createElement 对叶子不生效；VALUE 的语义通过 PsiReferenceContributor 贡献。
        return new ASTWrapperPsiElement(node);
    }
}
