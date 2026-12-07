package dev.remotepsi.psi;

import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 远程 PSI 诊断 Annotator。
 *
 * <p>约束：诊断由 Go 后端（tsgo）异步预取，本地只查缓存。EDT/Read Action
 * 内绝不发起同步 RPC。过期 Snapshot 的结果会被丢弃，不会误标旧内容。
 */
public final class RemoteDiagnosticAnnotator implements Annotator {
    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (!(element instanceof RemotePsiFile file)) return;
        RemotePsiFactory factory = factoryOf(file);
        if (factory == null) return;
        SnapshotReader snapshot = factory.getSnapshot();
        SemanticRpcClient rpc = factory.getRpc();
        if (rpc == null) return;
        SemanticRpcClient.Diagnostic[] items = rpc.diagnose(
                snapshot.snapshotId, snapshot.documentVersion, uriOf(file));
        for (SemanticRpcClient.Diagnostic d : items) {
            int end = Math.max(d.endUtf16, d.startUtf16);
            if (d.startUtf16 < 0 || end > snapshot.sourceTextSize) continue;
            HighlightSeverity severity = d.severity <= 1
                    ? HighlightSeverity.ERROR : HighlightSeverity.WARNING;
            holder.newAnnotation(severity, d.message)
                    .range(new TextRange(d.startUtf16, end))
                    .create();
        }
    }

    private RemotePsiFactory factoryOf(RemotePsiFile file) {
        // RemotePsiFile 由工厂构造，第一个子节点即可回到工厂。
        if (file.getFactory() != null) return file.getFactory();
        return null;
    }

    private String uriOf(RemotePsiFile file) {
        if (file.getVirtualFile() != null) return file.getVirtualFile().getUrl();
        return file.getName();
    }
}
