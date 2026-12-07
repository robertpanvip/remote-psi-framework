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
 * 影子 ASTNode 原型（Phase 9 第一阶段契约核对用）。
 *
 * <p>只读实现：全部树结构/区间/文本直接来自 Snapshot ABI（零 IPC），
 * 树指针由 NodeView 的 parentIndex/firstChildIndex/nextSiblingIndex 推导。
 * 修改类方法一律拒绝（IncorrectOperationException）——与架构约束一致：
 * 编辑走 Document → Go 重解析 → 新 Snapshot 换代，绝不原地改共享树。
 *
 * <p>本类是"平台是否接受外部 ASTNode 实现"的探针；Phase 9 第二阶段若契约
 * 核对通过，将以本类为基础实现正式 RemoteAstNode（含对象缓存与 PSI 对接）。
 *
 * <p>已知边界（静态反汇编证据，见 docs/10 §兼容矩阵）：
 * <ul>
 *   <li>{@code FoldingDescriptor} 内部只调接口方法 getText()/getPsi() —— 兼容；</li>
 *   <li>{@code SharedImplUtil}/{@code TreeUtil} 会把 ASTNode cast 到内部
 *       TreeElement/CompositeElement/LeafElement —— 传入即 ClassCastException；</li>
 *   <li>智能指针（SmartPointerManager）内部无内部树类型 cast —— 待动态验证。</li>
 * </ul>
 */
public final class ProbeAstNode implements ASTNode {

    private static final String TYPE_DEBUG_NAME = "REMOTEPSI_PROBE_NODE";
    private static volatile IElementType cachedType;

    static IElementType elementTypeFor(com.intellij.lang.Language language) {
        IElementType t = cachedType;
        if (t == null) {
            synchronized (ProbeAstNode.class) {
                if (cachedType == null) {
                    cachedType = new IElementType(TYPE_DEBUG_NAME, language);
                }
                t = cachedType;
            }
        }
        return t;
    }

    private final SnapshotReader reader;
    private final SnapshotReader.NodeView view;
    private final IElementType type;
    private final PsiElement psi;

    // UserDataHolder 契约：普通与 copyable 两组（copyable 在平台语义中随 clone 传播，
    // 本实现不可 clone，故两组相互独立，行为记录在契约矩阵）。
    private final Map<Key<?>, Object> userData = new ConcurrentHashMap<>();
    private final Map<Key<?>, Object> copyableUserData = new ConcurrentHashMap<>();

    public ProbeAstNode(@NotNull SnapshotReader reader, @NotNull SnapshotReader.NodeView view,
                        @NotNull com.intellij.lang.Language language, @NotNull PsiElement psi) {
        this.reader = reader;
        this.view = view;
        this.type = elementTypeFor(language);
        this.psi = psi;
    }

    // ---- 树导航：全部直读 ABI，零 IPC ----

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
        return sibling(1);
    }

    @Override
    public @Nullable ASTNode getTreePrev() {
        return sibling(-1);
    }

    private ASTNode sibling(int delta) {
        long p = view.parentIndex();
        if (p == SnapshotReader.INVALID_INDEX) return null;
        List<SnapshotReader.NodeView> kids = reader.children(p);
        for (int i = 0; i < kids.size(); i++) {
            if (kids.get(i).index() == view.index()) {
                int j = i + delta;
                return (j >= 0 && j < kids.size()) ? of(kids.get(j).index()) : null;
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
        return findChildByType(t); // anchor 语义属编辑场景，只读实现忽略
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
        return findChildByType(types);
    }

    @Override
    public @Nullable ASTNode findLeafElementAt(int offset) {
        // offset 相对本节点；SnapshotReader.findElementAt 接受绝对 UTF-16 偏移
        int abs = view.startUtf16() + offset;
        if (abs > view.endUtf16()) return null;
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

    // ---- PSI 绑定 ----

    @Override
    public @NotNull PsiElement getPsi() { return psi; }

    @Override
    public <T extends PsiElement> T getPsi(@NotNull Class<T> clazz) {
        return clazz.cast(psi);
    }

    // ---- UserDataHolder ----

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getUserData(@NotNull Key<T> key) {
        return (T) userData.get(key);
    }

    @Override
    public <T> void putUserData(@NotNull Key<T> key, @Nullable T value) {
        if (value == null) userData.remove(key); else userData.put(key, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getCopyableUserData(@NotNull Key<T> key) {
        return (T) copyableUserData.get(key);
    }

    @Override
    public <T> void putCopyableUserData(@NotNull Key<T> key, @Nullable T value) {
        if (value == null) copyableUserData.remove(key); else copyableUserData.put(key, value);
    }

    // ---- 修改类操作：一律拒绝（编辑走 Document → Go 重解析 → 换代） ----

    private static IncorrectOperationException immutable() {
        return new IncorrectOperationException(
                "remote AST generation is immutable; edits go through Document/WriteCommandAction");
    }

    @Override
    public void addChild(@NotNull ASTNode child) { throw immutable(); }

    @Override
    public void addChild(@NotNull ASTNode child, @Nullable ASTNode anchorBefore) { throw immutable(); }

    @Override
    public void addLeaf(@NotNull IElementType leafType, @NotNull CharSequence leafText,
                        @Nullable ASTNode anchorBefore) { throw immutable(); }

    @Override
    public void removeChild(@NotNull ASTNode child) { throw immutable(); }

    @Override
    public void removeRange(@NotNull ASTNode firstNodeToRemove, @Nullable ASTNode firstNodeToKeep) {
        throw immutable();
    }

    @Override
    public void replaceChild(@NotNull ASTNode oldChild, @NotNull ASTNode newChild) { throw immutable(); }

    @Override
    public void replaceAllChildrenToChildrenOf(@NotNull ASTNode anotherParent) { throw immutable(); }

    @Override
    public void addChildren(@NotNull ASTNode firstChild, @Nullable ASTNode firstChildToNotAdd,
                            @Nullable ASTNode anchorBefore) { throw immutable(); }

    @Override
    public Object clone() { throw immutable(); }

    @Override
    public @NotNull ASTNode copyElement() { throw immutable(); }

    // ---- 定位工厂 ----

    private ProbeAstNode of(long index) {
        return new ProbeAstNode(reader, reader.nodeAt(index), type.getLanguage(), psi);
    }

    @Override
    public String toString() {
        return "ProbeAstNode(nodeId=" + view.nodeId() + ", typeId=" + view.typeId() + ")";
    }
}
