// 研究分支 research/pk-builder-native-ast：VALUE 的 PsiReference。
// 由 SimpleReferenceContributor 贡献到 VALUE 叶子节点（elementType == SimpleTypes.VALUE）。
// resolve 走 PsiTreeUtil 扫描原生 AST；handleElementRename 替换 VALUE leaf 文本。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.impl.source.tree.Factory;
import com.intellij.psi.impl.source.tree.SharedImplUtil;
import com.intellij.util.IncorrectOperationException;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public class SimpleValueReference implements PsiReference {
    private final PsiElement element;

    public SimpleValueReference(@NotNull PsiElement element) {
        this.element = element;
    }

    @Override
    public @NotNull PsiElement getElement() {
        return element;
    }

    @Override
    public @NotNull TextRange getRangeInElement() {
        return new TextRange(0, element.getTextLength());
    }

    @Override
    public @Nullable PsiElement resolve() {
        return SemanticUtil.resolveValue(element);
    }

    @Override
    public @NotNull String getCanonicalText() {
        return element.getText();
    }

    @Override
    public PsiElement handleElementRename(@NotNull String newElementName) throws IncorrectOperationException {
        ASTNode valueNode = element.getNode();
        if (valueNode == null) throw new IncorrectOperationException("VALUE has no ASTNode");
        ASTNode newLeaf = Factory.createSingleLeafElement(
                SimpleTypes.VALUE, newElementName,
                SharedImplUtil.findCharTableByTree(valueNode), element.getManager());
        ASTNode parent = valueNode.getTreeParent();
        if (parent == null) throw new IncorrectOperationException("VALUE has no parent");
        parent.replaceChild(valueNode, newLeaf);
        return element;
    }

    @Override
    public PsiElement bindToElement(@NotNull PsiElement psiElement) throws IncorrectOperationException {
        throw new IncorrectOperationException("bindToElement not supported in semantic PoC");
    }

    @Override
    public boolean isReferenceTo(@NotNull PsiElement psiElement) {
        PsiElement resolved = resolve();
        return resolved != null && resolved.equals(psiElement);
    }

    @Override
    public boolean isSoft() {
        return false;
    }
}
