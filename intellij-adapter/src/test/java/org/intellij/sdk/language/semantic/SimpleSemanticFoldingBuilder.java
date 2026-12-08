// 研究分支 research/pk-builder-native-ast：语义扩展点 —— FoldingBuilder。
// 把每个 PROPERTY 的 "KEY = VALUE" 区间折叠成 "KEY = ..." 占位符。
// 基于原生 AST 遍历，零 RPC。
package org.intellij.sdk.language.semantic;

import com.intellij.lang.ASTNode;
import com.intellij.lang.folding.FoldingBuilderEx;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import org.intellij.sdk.language.psi.SimpleTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

public class SimpleSemanticFoldingBuilder extends FoldingBuilderEx {
    @Override
    public FoldingDescriptor[] buildFoldRegions(@NotNull PsiElement root, @NotNull Document document, boolean quick) {
        List<FoldingDescriptor> out = new ArrayList<>();
        for (SimplePropertyElement prop : PsiTreeUtil.findChildrenOfType(root, SimplePropertyElement.class)) {
            ASTNode node = prop.getNode();
            if (node == null || node.getTextLength() == 0) continue;
            out.add(new FoldingDescriptor(node, node.getTextRange()));
        }
        return out.toArray(FoldingDescriptor.EMPTY_ARRAY);
    }

    @Override
    public @Nullable String getPlaceholderText(@NotNull ASTNode node) {
        ASTNode key = node.findChildByType(SimpleTypes.KEY);
        return (key == null ? "..." : key.getText()) + " = ...";
    }

    @Override
    public boolean isCollapsedByDefault(@NotNull ASTNode node) {
        return false;
    }
}
