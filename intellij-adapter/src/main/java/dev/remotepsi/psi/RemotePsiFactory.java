package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.tree.IElementType;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 远程 PSI 对象工厂与缓存。
 *
 * <p>缓存键 {@link PsiKey} = (snapshotId, nodeId)，保证：
 * <ul>
 *   <li>同一 Snapshot 同一 nodeId 返回同一对象（引用相等）。</li>
 *   <li>不同 Snapshot 不复用对象——旧版本 PSI 不会被新版本污染。</li>
 *   <li>按需创建，不强制实例化整棵树的 PSI 对象。</li>
 * </ul>
 *
 * <p>节点类型 -> PSI 类的分派在 {@link #create} 中按 typeId 完成。
 * 第一版支持：FILE / 命名元素 / 普通元素；后续 Phase 扩展更多具体类型。
 */
public final class RemotePsiFactory {
    /**
     * 局部 typeId —— 仅在同一 languageId 内有意义（协议 v2）。
     * 必须与 Go 端 toy 解析器 tree 包 TypeID 逐值对齐（见 docs/03）。
     * 修复：旧版曾漂移（IDENTIFIER=4/PARAMETER=5/RETURN=7），实际 Go 值为
     * PARAM=4/BLOCK=5/RETURN=6/IDENTIFIER=7/NUMBER=8/WS=9；靠 named flag 兜底才未暴露。
     * 多语言扩展：新增 languageId 时另建一张 typeId 表，不要在此覆写。
     */
    public static final int TYPE_FILE = 1;
    public static final int TYPE_FUNCTION = 2;
    public static final int TYPE_PARAM_LIST = 3;
    public static final int TYPE_PARAM = 4;
    public static final int TYPE_BLOCK = 5;
    public static final int TYPE_RETURN = 6;
    public static final int TYPE_IDENTIFIER = 7;
    public static final int TYPE_NUMBER = 8;
    public static final int TYPE_WHITESPACE = 9;
    /** 兼容别名：toy 语言无 class 类型，保留给旧调用方。 */
    public static final int TYPE_CLASS = TYPE_PARAM_LIST;
    public static final int TYPE_PARAMETER = TYPE_PARAM;

    private final PsiManager manager;
    private final RemoteLanguage language;
    private final SnapshotReader snapshot;
    private final SemanticRpcClient rpc;
    private final RemotePsiFile file;
    private final ConcurrentMap<PsiKey, RemotePsiElement> cache = new ConcurrentHashMap<>();
    /** 影子 ASTNode 缓存：与 PSI 共用 (snapshotId,nodeId) 键，换代随 factory 整体作废。 */
    private final ConcurrentMap<PsiKey, RemoteAstNode> astCache = new ConcurrentHashMap<>();

    private final String fileName;
    private final FileType fileType;

    public RemotePsiFactory(PsiManager manager, RemoteLanguage language,
                            SnapshotReader snapshot, SemanticRpcClient rpc) {
        this(manager, language, snapshot, rpc,
                "remote-" + Long.toUnsignedString(snapshot.documentId), null);
    }

    public RemotePsiFactory(PsiManager manager, RemoteLanguage language,
                            SnapshotReader snapshot, SemanticRpcClient rpc,
                            String fileName, FileType fileType) {
        this(manager, language, snapshot, rpc, fileName, fileType, null);
    }

    /** VFS 构造器：根节点本身绑定 VirtualFile，所有子节点 getContainingFile() 返回同一文件。 */
    public RemotePsiFactory(PsiManager manager, RemoteLanguage language,
                            SnapshotReader snapshot, SemanticRpcClient rpc,
                            String fileName, FileType fileType,
                            com.intellij.openapi.vfs.VirtualFile virtualFile) {
        this.manager = manager;
        this.language = language;
        this.snapshot = snapshot;
        this.rpc = rpc;
        this.fileName = fileName;
        this.fileType = fileType;
        // 先创建 file 节点（根节点），其余节点惰性创建。
        this.file = new RemotePsiFile(manager, language, snapshot, snapshot.root(), this,
                fileName, fileType, virtualFile);
        // 关键：根节点必须进缓存，否则 getParent() 为其子节点创建父对象时会
        // 得到一个普通 RemotePsiElement 而非同一个 RemotePsiFile，破坏对象身份。
        cache.put(new PsiKey(snapshot.snapshotId, snapshot.root().nodeId()), file);
    }

    /** 缓存身份：snapshotId + nodeId（均为不透明位模式，用 Long 包装安全哈希）。 */
    public static final class PsiKey {
        public final long snapshotId;
        public final long nodeId;

        public PsiKey(long snapshotId, long nodeId) {
            this.snapshotId = snapshotId;
            this.nodeId = nodeId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PsiKey)) return false;
            PsiKey k = (PsiKey) o;
            return snapshotId == k.snapshotId && nodeId == k.nodeId;
        }

        @Override
        public int hashCode() {
            int r = Long.hashCode(snapshotId);
            r = 31 * r + Long.hashCode(nodeId);
            return r;
        }
    }

    /** 获取该文件对应的 PsiFile 根节点。 */
    public RemotePsiFile getFile() {
        return file;
    }

    public SnapshotReader getSnapshot() {
        return snapshot;
    }

    /** 该工厂绑定的语义 RPC 客户端（诊断/补全插件只用本地缓存，不直接发 RPC）。 */
    public SemanticRpcClient getRpc() {
        return rpc;
    }

    /** 该工厂绑定的快照 ID（Phase 5 生命周期释放/stale 判断用）。 */
    public long getSnapshotId() {
        return snapshot.snapshotId;
    }

    /** 该工厂绑定的文档 ID（Phase 5 释放当前版本时清理 active 镜像用）。 */
    public long getDocumentId() {
        return snapshot.documentId;
    }

    /**
     * Phase 11：本地投影索引上的跨文档符号查询（零 RPC、零阻塞）。
     * 供查找引用/全局符号搜索消费；未预取时返回空。
     */
    public dev.remotepsi.semantic.ProjectedIndex projectedIndex() {
        return rpc.projectIndex();
    }

    public PsiManager getManager() {
        return manager;
    }

    public RemoteLanguage getLanguage() {
        return language;
    }

    /** 按 NodeView 创建/获取 PSI 元素；默认归属当前文件根节点。 */
    public RemotePsiElement create(SnapshotReader.NodeView node) {
        return create(node, file);
    }

    /** 按 NodeView 创建/获取 PSI 元素；按 typeId 分派具体类型。 */
    public RemotePsiElement create(SnapshotReader.NodeView node, RemotePsiFile containingFile) {
        PsiKey key = new PsiKey(snapshot.snapshotId, node.nodeId());
        return cache.computeIfAbsent(key, k -> createNew(node, containingFile));
    }

    /** 按 nodeId 创建/获取 PSI 元素；不存在返回 null。 */
    public RemotePsiElement create(long nodeId, RemotePsiFile containingFile) {
        SnapshotReader.NodeView n = snapshot.getNode(nodeId);
        return n == null ? null : create(n, containingFile);
    }

    /**
     * 局部 typeId -> PSI 分派策略。多语言扩展点：按 languageId 注册不同策略，
     * createNew 本身不含任何(硬编码)语言专用 typeId 判断。
     */
    public interface TypeDispatch {
        /** 该 typeId 是否应物化为 PsiNamedElement（在 named 标志之外）。 */
        boolean isNamed(int localTypeId);
        /** 该 typeId 是否暴露语义引用。 */
        boolean isReference(int localTypeId);
    }

    /** toy 语言策略（typeId 值见本类顶部常量）。 */
    private static final TypeDispatch TOY_DISPATCH = new TypeDispatch() {
        @Override public boolean isNamed(int t) {
            return t == TYPE_FUNCTION || t == TYPE_PARAM || t == TYPE_PARAM_LIST;
        }
        @Override public boolean isReference(int t) {
            return t == TYPE_IDENTIFIER || t == TYPE_PARAM;
        }
    };

    /** 按 languageId 选择分派策略；未知语言退化为只用 named 标志的安全策略。 */
    private static TypeDispatch dispatchFor(int languageId) {
        if (languageId == SnapshotReader.LANGUAGE_ID_TOY) return TOY_DISPATCH;
        return new TypeDispatch() {
            @Override public boolean isNamed(int t) { return false; }
            @Override public boolean isReference(int t) { return false; }
        };
    }

    public TypeDispatch getTypeDispatch() {
        return dispatchFor(snapshot.languageId);
    }

    private RemotePsiElement createNew(SnapshotReader.NodeView node, RemotePsiFile containingFile) {
        int type = node.typeId();
        boolean named = (node.flags() & SnapshotReader.FLAG_NAMED) != 0;
        if (getTypeDispatch().isNamed(type) || named) {
            return new RemotePsiNamedElement(manager, language, snapshot, node, this, containingFile);
        }
        return new RemotePsiElement(manager, language, snapshot, node, this, containingFile);
    }

    /**
     * 影子 ASTNode（Phase 9 第二阶段）：按 (snapshotId,nodeId) 返回同一代同一节点的
     * 唯一 ASTNode，绑定对应的 PSI 元素。根节点返回 {@link RemoteFileAstNode}。
     *
     * <p>这是显式入口——不覆盖 {@code getNode()}（仍返回 null，保持 Light PSI 契约），
     * 供折叠等需要 AST 视图的 EP 使用。换 Snapshot 时新建 factory，旧 ASTNode 自然作废。
     */
    public @NotNull ASTNode getAstNode(@NotNull SnapshotReader.NodeView node) {
        PsiKey key = new PsiKey(snapshot.snapshotId, node.nodeId());
        return astCache.computeIfAbsent(key, k -> {
            RemotePsiElement psi = create(node, file);
            IElementType type = ProbeAstNode.elementTypeFor(language);
            boolean isRoot = node.index() == snapshot.root().index();
            return isRoot
                    ? new RemoteFileAstNode(this, snapshot, node, type, psi)
                    : new RemoteAstNode(this, snapshot, node, type, psi);
        });
    }

    /** 文件根的 FileASTNode 视图（显式入口，折叠 EP 用）。 */
    public @NotNull RemoteFileAstNode getFileAstNode() {
        return (RemoteFileAstNode) getAstNode(snapshot.root());
    }

    /** 当前 Snapshot 中已缓存的 PSI 对象数量（测试/诊断用）。 */
    public int cachedCount() {
        return cache.size();
    }

    /** 当前 Snapshot 中已缓存的影子 ASTNode 数量（测试/诊断用）。 */
    public int cachedAstNodeCount() {
        return astCache.size();
    }

    /**
     * 为引用节点附着一个 {@link RemotePsiReference}。
     * 元素本身不含引用状态，避免 PSI getter 承担语义计算。
     */
    public RemotePsiReference createReference(RemotePsiElement element) {
        return new RemotePsiReference(element, snapshot, rpc);
    }
}
