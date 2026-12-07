package dev.remotepsi.psi;

import com.intellij.lang.LighterASTNode;
import com.intellij.lang.LighterASTTokenNode;
import com.intellij.psi.tree.IElementType;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

/**
 * 轻量树节点（Phase 9 第三阶段）——{@link LighterASTNode} 的只读实现。
 *
 * <p>叶子节点（Snapshot {@code FLAG_LEAF}）额外实现 {@link LighterASTTokenNode}
 * 并提供 {@link #getText()}；非叶节点只暴露结构。全部直读不可变 Snapshot。
 *
 * <p>{@code equals/hashCode} 按 {@code (snapshotId, nodeId)}——与 PSI/ASTNode 缓存键规约
 * 一致（docs/04 §6），换 Snapshot 后旧轻量节点不与新节点相等。
 */
public final class RemoteLighterAstNode implements LighterASTTokenNode {

    private final SnapshotReader reader;
    private final SnapshotReader.NodeView view;
    private final IElementType type;

    RemoteLighterAstNode(@NotNull SnapshotReader reader, @NotNull SnapshotReader.NodeView view,
                         @NotNull IElementType type) {
        this.reader = reader;
        this.view = view;
        this.type = type;
    }

    @Override
    public @NotNull IElementType getTokenType() { return type; }

    @Override
    public int getStartOffset() { return view.startUtf16(); }

    @Override
    public int getEndOffset() { return view.endUtf16(); }

    @Override
    public @NotNull CharSequence getText() { return reader.textOf(view); }

    /** 是否叶子（由 Snapshot FLAG_LEAF 决定）。 */
    public boolean isLeaf() { return (view.flags() & SnapshotReader.FLAG_LEAF) != 0; }

    long nodeId() { return view.nodeId(); }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RemoteLighterAstNode other)) return false;
        return reader.snapshotId == other.reader.snapshotId && view.nodeId() == other.view.nodeId();
    }

    @Override
    public int hashCode() {
        return 31 * Long.hashCode(reader.snapshotId) + Long.hashCode(view.nodeId());
    }

    @Override
    public String toString() {
        return "RemoteLighterAstNode(nodeId=" + Long.toUnsignedString(view.nodeId())
                + ", leaf=" + isLeaf() + ")";
    }
}
