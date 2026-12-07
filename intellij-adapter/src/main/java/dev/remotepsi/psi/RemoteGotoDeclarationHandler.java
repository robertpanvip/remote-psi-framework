package dev.remotepsi.psi;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.openapi.editor.Editor;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import org.jetbrains.annotations.Nullable;

/**
 * 通过平台 goto-declaration EP 暴露远程语义导航。
 *
 * <p>只从 Snapshot 的 PSI 引用取已缓存的解析结果；不发起同步 Go RPC，
 * 因此不会在 EDT 上等待语言服务。
 */
public final class RemoteGotoDeclarationHandler implements GotoDeclarationHandler {
    @Override
    public PsiElement @Nullable [] getGotoDeclarationTargets(PsiElement source,
                                                             int offset,
                                                             Editor editor) {
        if (source == null) return null;
        PsiFile file = source.getContainingFile();
        if (!(file instanceof RemotePsiFile)) return null;

        PsiReference reference = file.getViewProvider().findReferenceAt(offset);
        if (reference == null) reference = source.getReference();
        if (!(reference instanceof RemotePsiReference)) return null;

        PsiElement target = reference.resolve();
        return target == null ? null : new PsiElement[]{target};
    }
}
