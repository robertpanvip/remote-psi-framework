package dev.remotepsi.psi;

import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 语义高亮 Annotator（区别于词法 {@code RemoteSyntaxHighlighter}）。
 *
 * <p>词法高亮只认 func/return/标识符/数字等 token；语义高亮需要区分"这个标识符
 * 是函数、参数还是变量引用"，这类信息只有语义模型（Go 后端）知道。本 Annotator
 * 从 {@link SemanticRpcClient#semanticTokens} 的本地缓存读取 token 区间（零 RPC、
 * 零阻塞），用 silent annotation 叠加语义 TextAttributesKey。
 *
 * <p>与 {@link RemoteDiagnosticAnnotator} 同样只在 {@link RemotePsiFile} 根节点
 * 触发一次，避免对每个叶子重复扫描 token 表。结果带 snapshotId/version，过期即丢。
 */
public final class RemoteSemanticHighlightAnnotator implements Annotator {
    static final int ROLE_FUNCTION = 1;
    static final int ROLE_PARAMETER = 2;
    static final int ROLE_VARIABLE = 3;

    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (!(element instanceof RemotePsiFile file)) return;
        RemotePsiFactory factory = file.getFactory();
        if (factory == null) return;
        SnapshotReader snapshot = factory.getSnapshot();
        SemanticRpcClient rpc = factory.getRpc();
        if (rpc == null) return;

        String uri = file.getVirtualFile() == null ? file.getName() : file.getVirtualFile().getUrl();
        SemanticRpcClient.SemanticToken[] tokens = rpc.semanticTokens(
                snapshot.snapshotId, snapshot.documentVersion, uri);
        if (tokens == null || tokens.length == 0) return;

        int size = (int) snapshot.sourceTextSize;
        for (SemanticRpcClient.SemanticToken t : tokens) {
            TextAttributesKey key = keyOf(t.role);
            if (key == null) continue;
            int start = Math.max(0, Math.min(t.startUtf16, size));
            int end = Math.max(start, Math.min(t.endUtf16, size));
            if (start >= end) continue;
            holder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(new TextRange(start, end))
                    .textAttributes(key)
                    .create();
        }
    }

    /** 语义角色 → 平台颜色 key。未知角色返回 null（跳过，不影响词法高亮）。 */
    static TextAttributesKey keyOf(int role) {
        return switch (role) {
            case ROLE_FUNCTION -> DefaultLanguageHighlighterColors.FUNCTION_CALL;
            case ROLE_PARAMETER -> DefaultLanguageHighlighterColors.PARAMETER;
            case ROLE_VARIABLE -> DefaultLanguageHighlighterColors.LOCAL_VARIABLE;
            default -> null;
        };
    }
}
