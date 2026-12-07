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
 * 影子节点不依赖字符池）；{@link #getLighterAST()} 返回 null——stub/lighter 树不在
 * 第一版范围，需 lighter 树的平台入口应视为边界（docs/10）。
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

    RemoteFileAstNode(@NotNull RemotePsiFactory factory, @NotNull SnapshotReader reader,
                      @NotNull SnapshotReader.NodeView view, @NotNull IElementType type,
                      @NotNull PsiElement psi) {
        super(factory, reader, view, type, psi);
    }

    @Override
    public @NotNull CharTable getCharTable() { return IDENTITY_CHAR_TABLE; }

    @Override
    public boolean isParsed() { return true; }

    @Override
    public @Nullable LighterAST getLighterAST() {
        // 轻量 stub 树不在影子 AST 范围；依赖它的平台入口视为边界。
        return null;
    }

    @Override
    public String toString() {
        return "RemoteFileAstNode(nodeId=" + Long.toUnsignedString(view().nodeId()) + ")";
    }

    // 编译期确认：FileASTNode 继承的 ASTNode 方法均已由 RemoteAstNode 实现。
    @SuppressWarnings("unused")
    private static void assertApi(ASTNode n) { }
}
