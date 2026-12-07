package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.lang.folding.FoldingBuilderEx;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * 远程 PSI 代码折叠（Phase 9 第二阶段）——影子 ASTNode 的首个真实平台落地。
 *
 * <p>继承 {@link FoldingBuilderEx} 而非 legacy {@code FoldingBuilder}：平台
 * {@code LanguageFolding.collectFoldRegions} 反汇编确认优先走 Ex 的
 * {@code buildFoldRegions(PsiElement,Document,boolean)} 分支，直接传 PsiElement，
 * **不调用 {@code PsiElement.getNode()}**。因此即使 Light PSI 的 getNode()=null，
 * 折叠仍能工作——通过 {@link RemotePsiElement#getRemoteNode()} 显式入口拿影子 ASTNode。
 *
 * <p>折叠策略（零 IPC）：对代码块类节点（typeId = PARAM_LIST/BLOCK，见
 * {@link RemotePsiFactory}）生成折叠区域，placeholder 为 "{...}"。
 * 所有节点直读不可变 Snapshot，无 RPC、无阻塞。
 */
public final class RemoteFoldingBuilder extends FoldingBuilderEx {

    @Override
    public FoldingDescriptor[] buildFoldRegions(@NotNull PsiElement root,
                                                @NotNull Document document,
                                                boolean quick) {
        if (!(root instanceof RemotePsiFile) && !(root instanceof RemotePsiElement)) {
            return FoldingDescriptor.EMPTY_ARRAY;
        }
        List<FoldingDescriptor> out = new ArrayList<>();
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(root, RemotePsiElement.class)) {
            if (!(e instanceof RemotePsiElement re)) continue;
            if (!isFoldable(re)) continue;
            TextRange range = re.getTextRange();
            if (range.getStartOffset() >= range.getEndOffset()) continue;
            // 显式入口拿影子 ASTNode（平台 FoldingDescriptor 构造器只调 getText/getPsi，
            // docs/10 §6.1 实测兼容，零 cast）。
            ASTNode node = re.getRemoteNode();
            out.add(new FoldingDescriptor(node, range));
        }
        return out.toArray(FoldingDescriptor.EMPTY_ARRAY);
    }

    private static boolean isFoldable(RemotePsiElement e) {
        int t = e.getTypeId();
        return t == RemotePsiFactory.TYPE_PARAM_LIST || t == RemotePsiFactory.TYPE_BLOCK;
    }

    @Override
    public String getPlaceholderText(@NotNull ASTNode node) {
        // Ex 基类提供 getPlaceholderText(ASTNode,TextRange) 默认委托；这里给两个
        // ASTNode 重载的实现（legacy 路径用，正常 Ex 路径不调用）。
        return "{...}";
    }

    @Override
    public boolean isCollapsedByDefault(@NotNull ASTNode node) {
        return false; // 默认展开，尊重用户上次折叠状态
    }
}
