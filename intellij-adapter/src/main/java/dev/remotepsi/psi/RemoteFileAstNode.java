package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.lang.FileASTNode;
import com.intellij.lang.LighterAST;
import com.intellij.psi.PsiElement;
import com.intellij.psi.tree.IElementType;
import com.intellij.util.CharTable;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 文件根节点的影子 {@link FileASTNode}（Phase 9 第二阶段）。
 *
 * <p>在 {@link RemoteAstNode} 之上补 {@link FileASTNode} 的三个方法。发布于
 * {@link RemotePsiFile#getRemoteFileNode()}；平台通用入口 {@code getNode()} 仍返回 null，
 * 只有折叠等显式入口拿到本节点（见 docs/10 §6.4）。
 *
 * <p>{@link #getCharTable()} 返回最小实现——intern 直接返回原序列（语义正确、零池化，
 * 影子节点不依赖字符池）；{@link #getLighterAST()} 在 Phase 9 第三阶段改为从 Snapshot
 * 只读构造的 {@link RemoteLighterAST}——不再返回 null，依赖轻量树的平台入口可用
 * （docs/10 §6.6）。
 */
public final class RemoteFileAstNode extends RemoteAstNode implements FileASTNode {

    private static final CharTable IDENTITY_CHAR_TABLE = new CharTable() {
        @Override
        public CharSequence intern(@NotNull CharSequence text) { return text; }
        @Override
        public CharSequence intern(@NotNull CharSequence text, int start, int end) {
            return text.subSequence(start, end);
        }
    };

    private final SnapshotReader reader;
    private final IElementType type;
    private volatile LighterAST lighterAST;

    RemoteFileAstNode(@NotNull RemotePsiFactory factory, @NotNull SnapshotReader reader,
                      @NotNull SnapshotReader.NodeView view, @NotNull IElementType type,
                      @NotNull PsiElement psi) {
        super(factory, reader, view, type, psi);
        this.reader = reader;
        this.type = type;
    }

    @Override
    public @NotNull CharTable getCharTable() { return IDENTITY_CHAR_TABLE; }

    @Override
    public boolean isParsed() { return true; }

    @Override
    public @NotNull LighterAST getLighterAST() {
        // Phase 9 第三阶段：从 Snapshot 只读构造轻量树（原返回 null 的边界已补齐）。
        LighterAST result = lighterAST;
        if (result == null) {
            synchronized (this) {
                result = lighterAST;
                if (result == null) {
                    result = new RemoteLighterAST(reader, IDENTITY_CHAR_TABLE, type);
                    lighterAST = result;
                }
            }
        }
        return result;
    }

    @Override
    public String toString() {
        return "RemoteFileAstNode(nodeId=" + Long.toUnsignedString(view().nodeId()) + ")";
    }

    // 编译期确认：FileASTNode 继承的 ASTNode 方法均已由 RemoteAstNode 实现。
    @SuppressWarnings("unused")
    private static void assertApi(ASTNode n) { }
}
