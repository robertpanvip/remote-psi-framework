package dev.remotepsi.psi;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiReference;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 远程引用：实现 {@link PsiReference}。
 *
 * <p>关键设计（架构约束）：
 * <ul>
 *   <li>getElement / getRangeInElement / getCanonicalText 全部直读 Snapshot，零 RPC。</li>
 *   <li>resolve() 是 IntelliJ 同步签名，但语义计算属于复杂操作——委托
 *       {@link SemanticRpcClient}。第一版 NOOP 立即返回 null，绝不阻塞。</li>
 *   <li>所有语义结果带 snapshotId，过期结果由 factory 丢弃。</li>
 * </ul>
 */
public class RemotePsiReference implements PsiReference {
    private final RemotePsiElement element;
    private final SnapshotReader snapshot;
    private final long snapshotId;
    private final long documentVersion;
    private final long nodeId;
    private final SemanticRpcClient rpc;

    public RemotePsiReference(RemotePsiElement element, SnapshotReader snapshot,
                              SemanticRpcClient rpc) {
        this.element = element;
        this.snapshot = snapshot;
        this.snapshotId = snapshot.snapshotId;
        this.documentVersion = snapshot.documentVersion;
        this.nodeId = element.getNodeId();
        this.rpc = rpc;
    }

    @Override
    public @NotNull PsiElement getElement() {
        return element;
    }

    @Override
    public @NotNull TextRange getRangeInElement() {
        int start = element.getTextRange().getStartOffset();
        return new TextRange(0, element.getTextLength());
    }

    @Override
    public @Nullable PsiElement resolve() {
        // 复杂语义操作走 RPC 客户端；NOOP 实现立即返回 null，零阻塞。
        // 真实实现必须异步，并在 Snapshot 过期时丢弃结果（Phase 7）。
        Long targetId = rpc.resolve(snapshotId, documentVersion, nodeId);
        if (targetId == null) return null;
        // 只在当前 Snapshot 内解析，避免跨版本误用。
        SnapshotReader.NodeView target = snapshot.getNode(targetId);
        return target == null ? null : element.getFactory().create(target);
    }

    @Override
    public @NotNull String getCanonicalText() {
        return element.getText();
    }

    @Override
    public PsiElement handleElementRename(@NotNull String newElementName)
            throws IncorrectOperationException {
        throw new IncorrectOperationException(
                "Rename must be applied via Document TextEdit from remote engine");
    }

    @Override
    public PsiElement bindToElement(@NotNull PsiElement psiElement)
            throws IncorrectOperationException {
        throw new IncorrectOperationException("bindToElement not supported in remote PSI v1");
    }

    @Override
    public boolean isReferenceTo(@NotNull PsiElement psiElement) {
        PsiElement resolved = resolve();
        return resolved != null && resolved.equals(psiElement);
    }

    @Override
    public boolean isSoft() {
        return true;
    }
}
