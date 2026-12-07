package dev.remotepsi.psi;

import com.intellij.lang.FileASTNode;
import com.intellij.navigation.ItemPresentation;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.PlainTextFileType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.search.PsiElementProcessor;
import com.intellij.psi.PsiFileSystemItem;
import com.intellij.psi.PsiManager;
import com.intellij.psi.tree.IFileElementType;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 远程 PSI 文件根节点。
 *
 * <p>{@link #getViewProvider()} 由 {@link RemoteFileViewProvider} 提供 Snapshot 文本内容；
 * {@link #getNode()} 返回 null（Light PSI 边界，无 AST）；
 * {@link #getVirtualFile()} 返回 null（内存文件，Phase 6 引入 VFS 映射）。
 *
 * <p>这些 null 是刻意的架构决策，不是遗漏——详见 docs/05-Kotlin-PSI适配设计.md。
 */
public class RemotePsiFile extends RemotePsiElement implements PsiFile {
    private final String name;
    private final FileType fileType;
    private final VirtualFile virtualFile;
    private FileViewProvider viewProvider;

    public RemotePsiFile(PsiManager manager, RemoteLanguage language,
                         SnapshotReader snapshot, SnapshotReader.NodeView root,
                         RemotePsiFactory factory) {
        this(manager, language, snapshot, root, factory,
                "remote-" + Long.toUnsignedString(snapshot.documentId), null);
    }

    public RemotePsiFile(PsiManager manager, RemoteLanguage language,
                         SnapshotReader snapshot, SnapshotReader.NodeView root,
                         RemotePsiFactory factory, String name, FileType fileType) {
        super(manager, language, snapshot, root, factory, null);
        this.name = name;
        this.fileType = fileType;
        this.virtualFile = null;
        // containingFile 指向自身：根节点持有的文件就是自己。
        // RemotePsiElement 构造器不访问 containingFile，故此处自引用安全。
    }

    /** VFS 绑定构造器：由 FileViewProviderFactory 在 findFile 路径上调用。 */
    public RemotePsiFile(PsiManager manager, RemoteLanguage language,
                         SnapshotReader snapshot, SnapshotReader.NodeView root,
                         RemotePsiFactory factory, String name, FileType fileType,
                         VirtualFile virtualFile) {
        super(manager, language, snapshot, root, factory, null);
        this.name = name;
        this.fileType = fileType;
        this.virtualFile = virtualFile;
    }

    void setViewProvider(FileViewProvider viewProvider) {
        this.viewProvider = viewProvider;
    }

    /** 文件自身的 PsiFile（覆盖 getContainingFile，根节点返回自己）。 */
    @Override
    public PsiFile getContainingFile() {
        return this;
    }

    /** 根节点查找偏移时必须把子节点归属设为自身，否则 getContainingFile() 为 null。 */
    @Override
    public PsiElement findElementAt(int offset) {
        SnapshotReader.NodeView leaf = snapshot.findElementAt(offset);
        return leaf == null ? null : factory.create(leaf, this);
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public PsiElement setName(@NotNull String newName) throws IncorrectOperationException {
        throw new IncorrectOperationException("Rename must go through Document/remote engine");
    }

    @Override
    public void checkSetName(@NotNull String newName) throws IncorrectOperationException {
        throw new IncorrectOperationException("Rename must go through Document/remote engine");
    }

    @Override
    public boolean isDirectory() {
        return false;
    }

    @Override
    public VirtualFile getVirtualFile() {
        return virtualFile;
    }

    @Override
    public PsiDirectory getContainingDirectory() {
        return null;
    }

    @Override
    public PsiDirectory getParent() {
        return null;
    }

    @Override
    public long getModificationStamp() {
        return snapshot.documentVersion;
    }

    @Override
    public @NotNull PsiFile getOriginalFile() {
        return this;
    }

    @Override
    public @NotNull FileType getFileType() {
        return fileType == null ? PlainTextFileType.INSTANCE : fileType;
    }

    @Override
    public PsiFile @NotNull [] getPsiRoots() {
        return new PsiFile[]{this};
    }

    @Override
    public @NotNull FileViewProvider getViewProvider() {
        if (viewProvider == null) {
            // 惰性创建，打破 FileViewProvider <-> PsiFile 的构造期循环依赖。
            viewProvider = new RemoteLightFileViewProvider(
                    getManager(), this, (RemoteLanguage) getLanguage(), snapshot, getFileType());
        }
        return viewProvider;
    }

    @Override
    public FileASTNode getNode() {
        return null; // Light PSI 契约：平台通用入口仍为 null（保持既有测试与边界）
    }

    /**
     * 显式文件根 FileASTNode 视图（Phase 9 第二阶段，折叠 EP 用）。
     * 与 {@link #getNode()} 刻意分离：只有明确知道 external-ASTNode 边界的调用方
     * 才走这里，避免平台通用路径踩 external 实现的静默 null（docs/10 §6.2）。
     */
    public FileASTNode getRemoteFileNode() {
        return factory.getFileAstNode();
    }

    @Override
    public void subtreeChanged() {
        // 不可变快照：无需处理子树变更
    }

    @Override
    public boolean processChildren(@NotNull PsiElementProcessor<? super PsiFileSystemItem> processor) {
        return false; // 无虚拟目录子树
    }

    @Override
    public ItemPresentation getPresentation() {
        return null;
    }

    @Override
    public String toString() {
        return "RemotePsiFile{name=" + name
                + ", snapshot=" + Long.toUnsignedString(snapshot.snapshotId)
                + ", version=" + snapshot.documentVersion + "}";
    }
}
