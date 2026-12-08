package dev.remotepsi.psi;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiNamedElement;
import com.intellij.refactoring.listeners.RefactoringElementListener;
import com.intellij.refactoring.rename.RenamePsiElementProcessorBase;
import com.intellij.usageView.UsageInfo;
import org.jetbrains.annotations.NotNull;

import java.util.Arrays;

/**
 * 方案 A：重命名处理器 EP。
 *
 * <p>远程 PSI 不可直接修改（setName 抛异常）。本处理器把重命名委派给
 * 语义 RPC 生成的 TextEdit，在 WriteCommandAction 内应用到真实 Document
 * （UTF-16 区间，与 Phase 7 DocumentWriteTest 一致）。RPC 结果带 snapshotId，
 * 过期时丢弃，不在 EDT 等待 Go。
 */
public final class RemoteRenameProcessor extends RenamePsiElementProcessorBase {
    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        return element instanceof RemotePsiNamedElement;
    }

    @Override
    public void renameElement(@NotNull PsiElement element,
                              @NotNull String newName,
                              UsageInfo @NotNull [] usages,
                              RefactoringElementListener listener) {
        if (!(element instanceof RemotePsiNamedElement)) return;
        RemotePsiElement remote = (RemotePsiElement) element;
        RemotePsiFactory factory = remote.getFactory();
        SemanticRpcClient rpc = factory.getRpc();
        SemanticRpcClient.TextEdit[] edits = rpc.rename(
                factory.getSnapshotId(),
                factory.getSnapshot().documentVersion,
                remote.getNodeId(), newName);
        if (edits == null || edits.length == 0) return;

        // 用 factory 的权威文件：引用节点（TYPE_IDENTIFIER）的 containingFile 可能为 null，
        // 直接 element.getContainingFile() 会 NPE（实测发现并修复的真实 bug）。
        com.intellij.psi.PsiFile container = element.getContainingFile();
        if (container == null) container = factory.getFile();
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
