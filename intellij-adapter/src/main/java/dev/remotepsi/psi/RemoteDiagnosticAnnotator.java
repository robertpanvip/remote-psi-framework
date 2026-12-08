package dev.remotepsi.psi;

import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 远程 PSI 诊断 Annotator（硬切后操作原生 PSI 树）。
 *
 * <p>诊断由 Go 后端异步预取，本地只查缓存；EDT/Read Action 内绝不发起同步 RPC。
 * 上下文（snapshotId/version/rpc）经 {@link RemotePsiContext} 从原生 PsiFile 读取，
 * 不再依赖任何影子 PSI 类型。
 */
public final class RemoteDiagnosticAnnotator implements Annotator {
    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (!(element instanceof PsiFile file)) return;
        RemotePsiContext ctx = RemotePsiContext.ofFile(file);
        if (ctx == null) return;
        SemanticRpcClient rpc = ctx.getRpc();
        if (rpc == null) return;
        SnapshotReader snapshot = ctx.getReader();
        String uri = file.getVirtualFile() != null ? file.getVirtualFile().getUrl() : file.getName();

        SemanticRpcClient.Diagnostic[] items = rpc.diagnose(ctx.getSnapshotId(), ctx.getDocumentVersion(), uri);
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
}
