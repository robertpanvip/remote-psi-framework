package dev.remotepsi.psi;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.Nullable;

/**
 * 通过平台 goto-declaration EP 暴露远程语义导航（硬切后操作原生 PSI 树）。
 *
 * <p>只从语义 RPC 的已缓存解析结果取目标；不发起同步 Go RPC，不在 EDT 等待。
 * 目标 nodeId 由 {@link NativeTreeIndexer} 反查到原生元素。
 */
public final class RemoteGotoDeclarationHandler implements GotoDeclarationHandler {
    @Override
    public PsiElement @Nullable [] getGotoDeclarationTargets(PsiElement source,
                                                             int offset,
                                                             Editor editor) {
        if (source == null) return null;
        if (RemotePsiContext.of(source) == null) return null;
        PsiElement target = RemotePsiContext.resolveElement(source);
        return target == null ? null : new PsiElement[]{target};
    }
}
