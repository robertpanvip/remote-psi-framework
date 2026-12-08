package dev.remotepsi.psi;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.refactoring.listeners.RefactoringElementListener;
import com.intellij.refactoring.rename.RenamePsiElementProcessorBase;
import com.intellij.usageView.UsageInfo;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

import java.util.Arrays;

/**
 * 远程 PSI 重命名处理器（硬切后操作原生 PSI 树）。
 *
 * <p>原生树元素不可直接 setName；重命名委派给语义 RPC 生成的 TextEdit，在
 * WriteCommandAction 内应用到真实 Document（UTF-16 区间）。元素的 Snapshot nodeId
 * 由 {@link NativeTreeIndexer} 前序挂载，经 {@link RemotePsiContext} 读取——
 * 不再依赖任何影子 PSI 类型。
 */
public final class RemoteRenameProcessor extends RenamePsiElementProcessorBase {
    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        RemotePsiContext ctx = RemotePsiContext.of(element);
        if (ctx == null) return false;
        long nodeId = RemotePsiContext.snapshotNodeIdOf(element);
        return nodeId != SnapshotReader.INVALID_INDEX && element.getText() != null
                && !element.getText().isEmpty();
    }

    @Override
    public void renameElement(@NotNull PsiElement element,
                              @NotNull String newName,
                              UsageInfo @NotNull [] usages,
                              RefactoringElementListener listener) {
        RemotePsiContext ctx = RemotePsiContext.of(element);
        if (ctx == null) return;
        SemanticRpcClient rpc = ctx.getRpc();
        if (rpc == null) return;
        long nodeId = RemotePsiContext.snapshotNodeIdOf(element);
        if (nodeId == SnapshotReader.INVALID_INDEX) return;

        SemanticRpcClient.TextEdit[] edits = rpc.rename(
                ctx.getSnapshotId(), ctx.getDocumentVersion(), nodeId, newName);
        if (edits == null || edits.length == 0) return;

        com.intellij.psi.PsiFile container = element.getContainingFile();
        if (container == null) return;
        VirtualFile vf = container.getVirtualFile();
        if (vf == null) return;
        Document doc = FileDocumentManager.getInstance().getDocument(vf);
        if (doc == null) return;

        Runnable apply = () -> {
            SemanticRpcClient.TextEdit[] sorted = edits.clone();
            Arrays.sort(sorted, (a, b) -> Integer.compare(b.startUtf16, a.startUtf16));
            for (SemanticRpcClient.TextEdit e : sorted) {
                int start = Math.max(0, Math.min(e.startUtf16, doc.getTextLength()));
                int end = Math.max(start, Math.min(e.endUtf16, doc.getTextLength()));
                doc.replaceString(start, end, e.replacement);
            }
        };
        if (ApplicationManager.getApplication().isWriteAccessAllowed()) {
            apply.run();
        } else {
            WriteCommandAction.runWriteCommandAction(element.getProject(), apply);
        }
        if (listener != null) listener.elementRenamed(element);
    }

    @Override
    public boolean isInplaceRenameSupported() { return false; }
}
