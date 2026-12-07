package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.impl.light.LightElement;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 远程 PSI 元素的基础实现。
 *
 * <p>基于 {@link LightElement} 路线：不构建本地 AST，所有基础属性直接读取
 * 不可变 {@link SnapshotReader}。关键 API 边界：
 * <ul>
 *   <li>{@link #getNode()} 返回 null —— 依赖 ASTNode 的 IntelliJ API 不可用（见可行性报告）。</li>
 *   <li>{@link #getTextRange()} 使用 UTF-16 code unit 偏移，与 IntelliJ Document 对齐。</li>
 *   <li>所有 getter 不含 RPC、不阻塞。</li>
 * </ul>
 *
 * <p>同一 Snapshot 内，PSI 对象身份由 (snapshotId, nodeId) 唯一确定，由
 * {@link RemotePsiFactory} 缓存；不同 Snapshot 之间不复用对象。
 */
public class RemotePsiElement extends LightElement {
    protected final SnapshotReader snapshot;
    protected final SnapshotReader.NodeView node;
    protected final RemotePsiFactory factory;
    private final RemotePsiFile containingFile;

    public RemotePsiElement(PsiManager manager,
                            RemoteLanguage language,
                            SnapshotReader snapshot,
                            SnapshotReader.NodeView node,
                            RemotePsiFactory factory,
                            RemotePsiFile containingFile) {
        super(manager, language);
        this.snapshot = snapshot;
        this.node = node;
        this.factory = factory;
        this.containingFile = containingFile;
    }

    /** 元素在共享树中的稳定 nodeId（不透明位模式，禁止数值比较）。 */
    public long getNodeId() {
        return node.nodeId();
    }

    public int getTypeId() {
        return node.typeId();
    }

    /** 供引用解析复用工厂创建目标元素。 */
    public RemotePsiFactory getFactory() {
        return factory;
    }

    /** 该节点是否为语义命名节点（flags 位）。 */
    public boolean isNamed() {
        return (node.flags() & SnapshotReader.FLAG_NAMED) != 0;
    }

    /** 该节点是否为叶子 token（flags 位）。 */
    public boolean isLeafNode() {
        return (node.flags() & SnapshotReader.FLAG_LEAF) != 0;
    }

    // ------- 基础属性：全部直读 Snapshot，零 RPC -------

    @Override
    public String getText() {
        return snapshot.textOf(node);
    }

    @Override
    public TextRange getTextRange() {
        return new TextRange(node.startUtf16(), node.endUtf16());
    }

    @Override
    public int getTextOffset() {
        return node.startUtf16();
    }

    @Override
    public int getStartOffsetInParent() {
        SnapshotReader.NodeView parent = parentNode();
        if (parent == null) return node.startUtf16();
        return node.startUtf16() - parent.startUtf16();
    }

    @Override
    public PsiElement getParent() {
        SnapshotReader.NodeView p = parentNode();
        return p == null ? null : factory.create(p, containingFile);
    }

    @Override
    public PsiElement getFirstChild() {
        long idx = node.firstChildIndex();
        return idx == SnapshotReader.INVALID_INDEX ? null
                : factory.create(snapshot.nodeAt(idx), containingFile);
    }

    @Override
    public PsiElement getLastChild() {
        // Snapshot 只有 firstChild + nextSibling 单向链；沿链走到末尾。
        long idx = node.firstChildIndex();
        if (idx == SnapshotReader.INVALID_INDEX) return null;
        long last = idx;
        while (true) {
            long next = snapshot.nodeAt(last).nextSiblingIndex();
            if (next == SnapshotReader.INVALID_INDEX) break;
            last = next;
        }
        return factory.create(snapshot.nodeAt(last), containingFile);
    }

    @Override
    public PsiElement getNextSibling() {
        long idx = node.nextSiblingIndex();
        return idx == SnapshotReader.INVALID_INDEX ? null
                : factory.create(snapshot.nodeAt(idx), containingFile);
    }

    @Override
    public PsiElement getPrevSibling() {
        // 单向链无法 O(1) 向前；从父节点的 firstChild 扫描到当前节点。
        SnapshotReader.NodeView p = parentNode();
        if (p == null) return null;
        long cur = p.firstChildIndex();
        long target = node.index();
        long prev = SnapshotReader.INVALID_INDEX;
        while (cur != SnapshotReader.INVALID_INDEX) {
            if (cur == target) break;
            prev = cur;
            cur = snapshot.nodeAt(cur).nextSiblingIndex();
        }
        return prev == SnapshotReader.INVALID_INDEX ? null
                : factory.create(snapshot.nodeAt(prev), containingFile);
    }

    @Override
    public PsiElement @NotNull [] getChildren() {
        List<SnapshotReader.NodeView> kids = snapshot.children(node.index());
        if (kids.isEmpty()) return PsiElement.EMPTY_ARRAY;
        List<PsiElement> out = new ArrayList<>(kids.size());
        for (SnapshotReader.NodeView k : kids) out.add(factory.create(k, containingFile));
        return out.toArray(PsiElement.EMPTY_ARRAY);
    }

    @Override
    public PsiFile getContainingFile() {
        return containingFile;
    }

    @Override
    public PsiElement findElementAt(int offset) {
        // offset 相对本元素文本起点；Snapshot 存的是全文件绝对偏移。
        int absolute = node.startUtf16() + offset;
        SnapshotReader.NodeView leaf = snapshot.findElementAt(absolute);
        return leaf == null ? null : factory.create(leaf, containingFile);
    }

    /** 标识符/命名节点暴露语义引用；基础 getter 仍不含 RPC。 */
    @Override
    public com.intellij.psi.PsiReference getReference() {
        int type = node.typeId();
        RemotePsiFactory.TypeDispatch dispatch = factory.getTypeDispatch();
        if (dispatch.isReference(type) || (node.flags() & SnapshotReader.FLAG_NAMED) != 0) {
            return factory.createReference(this);
        }
        return null;
    }

    @Override
    public boolean isValid() {
        // Snapshot 不可变且未被释放 => 节点有效。nodeId 查回存在即有效。
        return snapshot.isAlive() && snapshot.getNode(node.nodeId()) != null;
    }

    /**
     * 远程 PSI 可写当且仅当存在平台 Document 且 Document 文本仍等于本代 Snapshot。
     *
     * <p>注意"可写"指修改会被翻译成 Document 文本编辑并由 Go 权威重解析；影子 PSI
     * 自身不可原地修改（{@link #getNode()} 仍为 null）。真正是否允许编辑由
     * {@link RemoteDocumentEdits#apply} 在应用时再次校验。
     */
    @Override
    public boolean isWritable() {
        return RemoteDocumentEdits.writable(this);
    }

    /** 绑定 VFS 的文件由平台视作物理文件；纯内存快照文件保持 false。 */
    @Override
    public boolean isPhysical() {
        PsiFile containing = getContainingFile();
        return containing != null && containing.getViewProvider().isPhysical();
    }

    /**
     * 明确的 API 边界：Light PSI 不提供 ASTNode。
     * 依赖 ASTNode 的 IntelliJ API 将无法作用于远程 PSI（风险已记录在案）。
     *
     * <p>注意：{@link #getRemoteNode()} 提供显式的影子 ASTNode 视图，供折叠等
     * 明确知道边界的 EP 使用；本方法保持 null 以维持 Light PSI 契约与既有测试。
     */
    @Override
    public ASTNode getNode() {
        return null;
    }

    /**
     * 显式影子 ASTNode 视图（Phase 9 第二阶段）——返回本节点对应的只读
     * {@link RemoteAstNode}（零 IPC，节点级 PSI 映射，随 factory 换代作废）。
     *
     * <p>调用方必须遵守 docs/10 §6 的兼容矩阵：可走 FoldingDescriptor / TreeUtil
     * 接口遍历；不可依赖 SharedImplUtil / TreeUtil.findFirstLeaf（静默 null）。
     */
    public ASTNode getRemoteNode() {
        return factory.getAstNode(node);
    }

    /**
     * 删除本元素：把它的 [startUtf16,endUtf16) 区间替换为空文本，交给既有编辑闭环。
     *
     * <p>与 IntelliJ 语义一致：删除后旧 PSI 对象仍在旧 generation 中可读，但 Document
     * 已变化；新文本由 Go 权威重解析并换代后才有新的 PSI。若需连同换行一并删除，
     * 调用方可先调整区间——此处严格按节点文本范围操作，不擅自吞掉分隔符。
     */
    @Override
    public void delete() throws IncorrectOperationException {
        RemoteDocumentEdits.apply(this, java.util.List.of(
                new RemoteDocumentEdits.TextEdit(node.startUtf16(), node.endUtf16(), "")));
    }

    /**
     * 替换本元素：用 {@code newElement.getText()} 替换本节点的文本区间。
     *
     * <p>PSI 对象不可跨代复用：返回的 {@code newElement} 只是被读取文本，本方法不建立
     * 任何新 PSI 引用；调用方应在换代后重新 {@code findElementAt}。
     */
    @Override
    public PsiElement replace(@NotNull PsiElement newElement) throws IncorrectOperationException {
        String text = newElement.getText();
        RemoteDocumentEdits.apply(this, java.util.List.of(
                new RemoteDocumentEdits.TextEdit(node.startUtf16(), node.endUtf16(), text)));
        return newElement;
    }

    @Override
    public String toString() {
        return "RemotePsiElement{id=" + Long.toUnsignedString(node.nodeId())
                + ", type=" + node.typeId()
                + ", text=" + abbreviate(getText()) + "}";
    }

    protected static String abbreviate(String s) {
        if (s == null) return "null";
        return s.length() <= 24 ? s : s.substring(0, 21) + "...";
    }

    @Nullable
    private SnapshotReader.NodeView parentNode() {
        long idx = node.parentIndex();
        return idx == SnapshotReader.INVALID_INDEX ? null : snapshot.nodeAt(idx);
    }
}
