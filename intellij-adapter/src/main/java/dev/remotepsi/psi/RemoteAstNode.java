package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.tree.TokenSet;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 正式影子 ASTNode（Phase 9 第二阶段）——{@link ProbeAstNode} 的生产级升级。
 *
 * <p>与探针的关键区别：
 * <ul>
 *   <li>绑定具体 {@link RemotePsiElement}（PSI 节点级映射），{@code getPsi()} 返回
 *       本节点对应的 PSI 元素，而非恒返回文件根；</li>
 *   <li>由 {@link RemotePsiFactory} 的 {@code (snapshotId, nodeId)} 缓存提供对象身份——
 *       同一代同一节点返回同一 ASTNode；换 Snapshot 时整棵影子树随 factory 作废，
 *       绝不原地修改（docs/04 §6、docs/10 §6.4）；</li>
 *   <li>树结构/区间/文本全部直读不可变 Snapshot ABI，零 IPC、零阻塞。</li>
 * </ul>
 *
 * <p>刻意不覆盖 {@code PsiElement.getNode()}（仍返回 null，保持 Light PSI 契约与
 * 既有测试）；通过 {@link RemotePsiElement#getRemoteNode()} 显式入口暴露，供
 * {@link RemoteFoldingBuilder} 等需要 AST 视图的 EP 使用。这样平台通用入口看到
 * 的是 null（不踩 external-ASTNode 的静默 null 陷阱），只有显式请求的路径才拿到影子节点。
 *
 * <p>只读：所有修改类方法一律 {@link IncorrectOperationException}——编辑走
 * Document → Go 重解析 → 新 Snapshot 换代。
 */
public class RemoteAstNode implements ASTNode {

    private final RemotePsiFactory factory;
    private final SnapshotReader reader;
    private final SnapshotReader.NodeView view;
    private final IElementType type;
    private final PsiElement psi;

    private final Map<Key<?>, Object> userData = new ConcurrentHashMap<>();
    private final Map<Key<?>, Object> copyableUserData = new ConcurrentHashMap<>();

    RemoteAstNode(@NotNull RemotePsiFactory factory, @NotNull SnapshotReader reader,
                  @NotNull SnapshotReader.NodeView view, @NotNull IElementType type,
                  @NotNull PsiElement psi) {
        this.factory = factory;
        this.reader = reader;
        this.view = view;
        this.type = type;
        this.psi = psi;
    }

    /** 工厂：按 (snapshotId,nodeId) 取同一代同一节点的唯一影子 ASTNode。 */
    protected final ASTNode of(long index) {
        return factory.getAstNode(reader.nodeAt(index));
    }

    protected final SnapshotReader.NodeView view() { return view; }

    // ---- ASTNode 树导航：全部直读 ABI，零 IPC ----

    @Override
    public @NotNull IElementType getElementType() { return type; }

    @Override
    public @Nullable ASTNode getTreeParent() {
        long p = view.parentIndex();
        return p == SnapshotReader.INVALID_INDEX ? null : of(p);
    }

    @Override
    public @Nullable ASTNode getFirstChildNode() {
        long c = view.firstChildIndex();
        return c == SnapshotReader.INVALID_INDEX ? null : of(c);
    }

    @Override
    public @Nullable ASTNode getLastChildNode() {
        List<SnapshotReader.NodeView> kids = reader.children(view.index());
        return kids.isEmpty() ? null : of(kids.get(kids.size() - 1).index());
    }

    @Override
    public @Nullable ASTNode getTreeNext() {
        long n = view.nextSiblingIndex();
        return n == SnapshotReader.INVALID_INDEX ? null : of(n);
    }

    @Override
    public @Nullable ASTNode getTreePrev() {
        long p = view.parentIndex();
        if (p == SnapshotReader.INVALID_INDEX) return null;
        List<SnapshotReader.NodeView> kids = reader.children(p);
        for (int i = 0; i < kids.size(); i++) {
            if (kids.get(i).index() == view.index()) {
                int j = i - 1;
                return j >= 0 ? of(kids.get(j).index()) : null;
            }
        }
        return null;
    }

    @Override
    public ASTNode @NotNull [] getChildren(@Nullable TokenSet filter) {
        List<ASTNode> out = new ArrayList<>();
        for (SnapshotReader.NodeView kid : reader.children(view.index())) {
            ASTNode n = of(kid.index());
            if (filter == null || filter.contains(n.getElementType())) out.add(n);
        }
        return out.toArray(new ASTNode[0]);
    }

    @Override
    public @Nullable ASTNode findChildByType(@NotNull IElementType t) {
        for (ASTNode kid : getChildren(null)) {
            if (kid.getElementType() == t) return kid;
        }
        return null;
    }

    @Override
    public @Nullable ASTNode findChildByType(@NotNull IElementType t, @Nullable ASTNode anchor) {
        // anchor 语义：从 anchor 之后开始找（anchor 为 null 则从头）。
        // 这是只读导航语义，不应简化为忽略 anchor。
        boolean afterAnchor = anchor == null;
        for (ASTNode kid : getChildren(null)) {
            if (!afterAnchor) {
                if (kid == anchor) afterAnchor = true;
                continue;
            }
            if (kid.getElementType() == t) return kid;
        }
        return null;
    }

    @Override
    public @Nullable ASTNode findChildByType(@NotNull TokenSet types) {
        for (ASTNode kid : getChildren(null)) {
            if (types.contains(kid.getElementType())) return kid;
        }
        return null;
    }

    @Override
    public @Nullable ASTNode findChildByType(@NotNull TokenSet types, @Nullable ASTNode anchor) {
        boolean afterAnchor = anchor == null;
        for (ASTNode kid : getChildren(null)) {
            if (!afterAnchor) {
                if (kid == anchor) afterAnchor = true;
                continue;
            }
            if (types.contains(kid.getElementType())) return kid;
        }
        return null;
    }

    @Override
    public @Nullable ASTNode findLeafElementAt(int offset) {
        int abs = view.startUtf16() + offset;
        if (abs < view.startUtf16() || abs > view.endUtf16()) return null;
        SnapshotReader.NodeView leaf = reader.findElementAt(abs);
        return leaf == null ? null : of(leaf.index());
    }

    // ---- 文本与区间 ----

    @Override
    public @NotNull String getText() { return reader.textOf(view); }

    @Override
    public @NotNull CharSequence getChars() { return getText(); }

    @Override
    public boolean textContains(char c) { return getText().indexOf(c) >= 0; }

    @Override
    public int getStartOffset() { return view.startUtf16(); }

    @Override
    public int getTextLength() { return view.endUtf16() - view.startUtf16(); }

    @Override
    public @NotNull TextRange getTextRange() {
        return new TextRange(view.startUtf16(), view.endUtf16());
    }

    // ---- PSI 绑定：返回本节点对应的 PSI 元素（节点级映射）----

    @Override
    public @NotNull PsiElement getPsi() { return psi; }

    @Override
    public <T extends PsiElement> T getPsi(@NotNull Class<T> clazz) {
        return clazz.cast(psi);
    }

    // ---- UserDataHolder ----

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getUserData(@NotNull Key<T> key) { return (T) userData.get(key); }

    @Override
    public <T> void putUserData(@NotNull Key<T> key, @Nullable T value) {
        if (value == null) userData.remove(key); else userData.put(key, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getCopyableUserData(@NotNull Key<T> key) { return (T) copyableUserData.get(key); }

    @Override
    public <T> void putCopyableUserData(@NotNull Key<T> key, @Nullable T value) {
        if (value == null) copyableUserData.remove(key); else copyableUserData.put(key, value);
    }

    // ---- 修改类操作：一律拒绝 ----

    protected static IncorrectOperationException immutable() {
        return new IncorrectOperationException(
                "remote AST generation is immutable; edits go through Document/WriteCommandAction");
    }

    @Override public void addChild(@NotNull ASTNode child) { throw immutable(); }
    @Override public void addChild(@NotNull ASTNode child, @Nullable ASTNode anchorBefore) { throw immutable(); }
    @Override public void addLeaf(@NotNull IElementType leafType, @NotNull CharSequence leafText,
                                  @Nullable ASTNode anchorBefore) { throw immutable(); }
    @Override public void removeChild(@NotNull ASTNode child) { throw immutable(); }
    @Override public void removeRange(@NotNull ASTNode firstNodeToRemove, @Nullable ASTNode firstNodeToKeep) { throw immutable(); }
    @Override public void replaceChild(@NotNull ASTNode oldChild, @NotNull ASTNode newChild) { throw immutable(); }
    @Override public void replaceAllChildrenToChildrenOf(@NotNull ASTNode anotherParent) { throw immutable(); }
    @Override public void addChildren(@NotNull ASTNode firstChild, @Nullable ASTNode firstChildToNotAdd,
                                      @Nullable ASTNode anchorBefore) { throw immutable(); }
    @Override public Object clone() { throw immutable(); }
    @Override public @NotNull ASTNode copyElement() { throw immutable(); }

    @Override
    public String toString() {
        return "RemoteAstNode(nodeId=" + Long.toUnsignedString(view.nodeId())
                + ", typeId=" + view.typeId() + ")";
    }
}
