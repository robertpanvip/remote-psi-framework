package dev.remotepsi.psi;

import com.intellij.lang.LighterAST;
import com.intellij.lang.LighterASTNode;
import com.intellij.psi.tree.IElementType;
import com.intellij.util.CharTable;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轻量语法树（Phase 9 第三阶段）——{@link LighterAST} 的只读实现。
 *
 * <p>直接把不可变 Snapshot 的 node table 映射为 LighterAST 视图：{@code getRoot/getParent/
 * getChildren} 全部直读 ABI，零 IPC、零平台 ASTNode 依赖。这样
 * {@link RemoteFileAstNode#getLighterAST()} 不再返回 null——依赖轻量树的平台入口
 * （stub 构建、LighterAST 遍历）第一次有了可用视图。
 *
 * <p>只读 + 身份一致：节点按 {@code nodeId} 缓存（同一 Snapshot 内同一节点返回同一对象），
 * 与 {@link RemoteAstNode} / PSI 的 {@code (snapshotId,nodeId)} 缓存规约一致（docs/04 §6）；
 * 换 Snapshot 时整棵轻量树随 {@link RemoteFileAstNode} 作废，绝不原地改。
 */
public final class RemoteLighterAST extends LighterAST {

    private final SnapshotReader reader;
    private final IElementType type;
    private final Map<Long, RemoteLighterAstNode> nodes = new ConcurrentHashMap<>();

    RemoteLighterAST(@NotNull SnapshotReader reader, @NotNull CharTable charTable,
                     @NotNull IElementType type) {
        super(charTable);
        this.reader = reader;
        this.type = type;
    }

    /** 按 nodeId 取唯一轻量节点（身份一致，与 PSI/ASTNode 缓存规约一致）。 */
    private RemoteLighterAstNode nodeOf(SnapshotReader.NodeView view) {
        return nodes.computeIfAbsent(view.nodeId(),
                id -> new RemoteLighterAstNode(reader, view, type));
    }

    @Override
    public @NotNull LighterASTNode getRoot() {
        return nodeOf(reader.root());
    }

    @Override
    public @Nullable LighterASTNode getParent(@NotNull LighterASTNode node) {
        long p = indexOf(node);
        if (p == SnapshotReader.INVALID_INDEX) return null;
        long parent = reader.nodeAt(p).parentIndex();
        return parent == SnapshotReader.INVALID_INDEX
                ? null : nodeOf(reader.nodeAt(parent));
    }

    @Override
    public @NotNull List<LighterASTNode> getChildren(@NotNull LighterASTNode node) {
        long idx = indexOf(node);
        if (idx == SnapshotReader.INVALID_INDEX) return List.of();
        List<SnapshotReader.NodeView> kids = reader.children(idx);
        List<LighterASTNode> out = new ArrayList<>(kids.size());
        for (SnapshotReader.NodeView kid : kids) {
            out.add(nodeOf(kid));
        }
        return out;
    }

    /** 由外部传入的 LighterASTNode 反查 node table 下标；只认本实现的节点。 */
    private long indexOf(LighterASTNode node) {
        if (!(node instanceof RemoteLighterAstNode rn)) return SnapshotReader.INVALID_INDEX;
        return reader.indexOf(rn.nodeId());
    }
}
