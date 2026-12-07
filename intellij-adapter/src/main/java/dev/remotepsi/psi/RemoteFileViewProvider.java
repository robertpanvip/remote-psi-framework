package dev.remotepsi.psi;

import com.intellij.lang.Language;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.AbstractFileViewProvider;
import com.intellij.lang.FileASTNode;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 远程 PSI 的轻量 FileViewProvider。
 *
 * <p>继承 {@link AbstractFileViewProvider} 是真实 IDE 的要求：平台清理
 * ViewProvider 缓存时会检查该类型；直接实现接口尽管能通过编译，却会在
 * tearDown/文件失效路径抛 ClassCastException。
 *
 * <p>内容来自不可变 Snapshot，不构建本地 AST/Document。
 */
public final class RemoteFileViewProvider extends AbstractFileViewProvider {
    private final RemotePsiFile psiFile;
    private final RemoteLanguage language;
    private final SnapshotReader snapshot;
    private final FileType fileType;

    public RemoteFileViewProvider(PsiManagerHolder holder, RemoteLanguage language,
                                  SnapshotReader snapshot, FileType fileType) {
        this(holder.manager, holder.psiFile, language, snapshot, fileType,
                holder.virtualFile, holder.eventSystemEnabled);
    }

    public RemoteFileViewProvider(com.intellij.psi.PsiManager manager, RemotePsiFile psiFile,
                                  RemoteLanguage language, SnapshotReader snapshot,
                                  FileType fileType, VirtualFile virtualFile,
                                  boolean eventSystemEnabled) {
        super(manager, virtualFile, eventSystemEnabled);
        this.psiFile = psiFile;
        this.language = language;
        this.snapshot = snapshot;
        this.fileType = fileType;
        psiFile.setViewProvider(this);
    }

    /** 简化工厂侧构造参数，避免与平台构造器参数顺序混淆。 */
    public static final class PsiManagerHolder {
        final com.intellij.psi.PsiManager manager;
        final RemotePsiFile psiFile;
        final VirtualFile virtualFile;
        final boolean eventSystemEnabled;

        public PsiManagerHolder(com.intellij.psi.PsiManager manager, RemotePsiFile psiFile,
                                VirtualFile virtualFile, boolean eventSystemEnabled) {
            this.manager = manager;
            this.psiFile = psiFile;
            this.virtualFile = virtualFile;
            this.eventSystemEnabled = eventSystemEnabled;
        }
    }

    /**
     * 方案 A：返回平台 Document（不再恒为 null）。首次取用时确保 Document 文本
     * 与 Snapshot.sourceText() 一致（.rpsi 物理文件初始为空），并挂编辑监听。
     * 编辑器文本修改不直接改 PSI，由上层控制通道推给 Go 重新解析生成新 Snapshot。
     */
    private volatile Document document;
    @Override public Document getDocument() {
        Document d = document;
        if (d == null) {
            synchronized (this) {
                d = document;
                if (d == null) {
                    VirtualFile vf = getVirtualFile();
                    if (vf != null && getManager() != null) {
                        d = RemoteDocumentSync.ensureDocument(
                                getManager().getProject(), vf, snapshot);
                    }
                    document = d;
                }
            }
        }
        return d;
    }
    @Override public @NotNull CharSequence getContents() {
        // 优先返回 Document 文本（编辑器所见即所得）；Document 不可用时回退 Snapshot。
        Document d = document;
        return d == null ? snapshot.sourceText() : d.getCharsSequence();
    }
    @Override public @NotNull Language getBaseLanguage() { return language; }
    @Override public @NotNull Set<Language> getLanguages() { return Collections.singleton(language); }

    @Override protected @NotNull PsiFile getPsiInner(@NotNull Language target) { return psiFile; }
    @Override public @Nullable PsiFile getCachedPsi(@NotNull Language target) { return psiFile; }
    @Override public @NotNull List<PsiFile> getCachedPsiFiles() { return Collections.singletonList(psiFile); }
    @Override public @NotNull List<PsiFile> getAllFiles() { return Collections.singletonList(psiFile); }
    @Override public @NotNull List<FileASTNode> getKnownTreeRoots() { return Collections.emptyList(); }

    @Override public PsiElement findElementAt(int offset) { return psiFile.findElementAt(offset); }
    @Override public PsiElement findElementAt(int offset, @NotNull Class<? extends Language> lang) {
        return findElementAt(offset);
    }
    @Override public PsiReference findReferenceAt(int offset) {
        PsiElement element = findElementAt(offset);
        return element == null ? null : element.getReference();
    }

    @Override public @NotNull FileViewProvider clone() {
        return new RemoteFileViewProvider(getManager(), psiFile, language, snapshot, fileType,
                getVirtualFile(), isEventSystemEnabled());
    }

    @Override public @NotNull FileViewProvider createCopy(@NotNull VirtualFile virtualFile) {
        return new RemoteFileViewProvider(getManager(), psiFile, language, snapshot, fileType,
                virtualFile, isEventSystemEnabled());
    }

    @Override public long getModificationStamp() { return snapshot.documentVersion; }

    /**
     * 整改 A3：诚实声明不支持增量重解析。
     * Snapshot 是不可变整体，没有逐节点增量重解析能力；PSI 更新由
     * {@link RemotePsiSession}（自定义 Snapshot 管理层）在显式切换边界完成：
     * 新 Snapshot 就绪 -> 新 generation 工厂 -> current 指针原子切换。
     * 声明 true 而空实现 rootChanged 会误导平台做增量路径优化，必须为 false。
     */
    @Override public boolean supportsIncrementalReparse(@NotNull Language lang) { return false; }

    /**
     * 平台在文件内容变化时通知。Light PSI 无 AST 可增量更新；
     * 真实 PSI 更新走 RemotePsiSession 状态机（DIRTY -> PARSING -> SWITCHING），
     * 这里只做幂等空操作（不是增量重解析入口）。
     */
    @Override public void rootChanged(@NotNull PsiFile psiFile) { /* 见 supportsIncrementalReparse 注释 */ }
}
