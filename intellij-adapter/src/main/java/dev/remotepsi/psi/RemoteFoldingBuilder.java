package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.lang.folding.FoldingBuilderEx;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * 远程 PSI 代码折叠（硬切后操作原生 PSI 树）。
 *
 * <p>继承 FoldingBuilderEx：平台直接传 PsiElement，FoldingDescriptor 用原生
 * ASTNode（原生树 getNode() 非 null）。折叠策略：对代码块类节点
 * （typeId = PARAM_LIST/BLOCK）生成折叠区域，placeholder "{...}"。零 IPC。
 */
public final class RemoteFoldingBuilder extends FoldingBuilderEx {

    @Override
    public FoldingDescriptor[] buildFoldRegions(@NotNull PsiElement root,
                                                @NotNull Document document,
                                                boolean quick) {
        if (RemotePsiContext.of(root) == null) return FoldingDescriptor.EMPTY_ARRAY;
        List<FoldingDescriptor> out = new ArrayList<>();
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(root, PsiElement.class)) {
            int t = RemotePsiContext.typeIdOf(e);
            if (t != RemoteTypeIds.TYPE_PARAM_LIST && t != RemoteTypeIds.TYPE_BLOCK) continue;
            TextRange range = e.getTextRange();
            if (range == null || range.getStartOffset() >= range.getEndOffset()) continue;
            ASTNode node = e.getNode();
            if (node == null) continue;
            out.add(new FoldingDescriptor(node, range));
        }
        return out.toArray(FoldingDescriptor.EMPTY_ARRAY);
    }

    @Override
    public String getPlaceholderText(@NotNull ASTNode node) {
        return "{...}";
    }

    @Override
    public boolean isCollapsedByDefault(@NotNull ASTNode node) {
        return false; // 默认展开，尊重用户上次折叠状态
    }
}
