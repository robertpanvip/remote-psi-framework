package dev.remotepsi.psi;

import com.intellij.lang.Language;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.UserDataHolderBase;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.FileViewProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiReference;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * 纯内存 Remote PSI 的 FileViewProvider。
 *
 * <p>不绑定 VFS、不进入 FileManager 缓存，仅用于直接构造的 RemotePsiFile
 * （Phase 3/4）。真实 VFS 路径必须使用 {@link RemoteFileViewProvider}，
 * 后者继承平台 AbstractFileViewProvider 以满足缓存清理契约。
 */
public final class RemoteLightFileViewProvider extends UserDataHolderBase implements FileViewProvider {
    private final PsiManager manager;
    private final RemotePsiFile psiFile;
    private final RemoteLanguage language;
    private final SnapshotReader snapshot;
    private final FileType fileType;

    public RemoteLightFileViewProvider(PsiManager manager, RemotePsiFile psiFile,
                                       RemoteLanguage language, SnapshotReader snapshot,
                                       FileType fileType) {
        this.manager = manager;
        this.psiFile = psiFile;
        this.language = language;
        this.snapshot = snapshot;
        this.fileType = fileType;
        psiFile.setViewProvider(this);
    }

    @Override public @NotNull PsiManager getManager() { return manager; }
    @Override public Document getDocument() { return null; }
    @Override public @NotNull CharSequence getContents() { return snapshot.sourceText(); }
    @Override public VirtualFile getVirtualFile() { return null; }
    @Override public @NotNull Language getBaseLanguage() { return language; }
    @Override public @NotNull Set<Language> getLanguages() { return Collections.singleton(language); }
    @Override public @NotNull PsiFile getPsi(@NotNull Language target) { return psiFile; }
    @Override public @NotNull List<PsiFile> getAllFiles() { return Collections.singletonList(psiFile); }
    @Override public boolean isEventSystemEnabled() { return false; }
    @Override public boolean isPhysical() { return false; }
    @Override public long getModificationStamp() { return snapshot.documentVersion; }
    @Override public boolean supportsIncrementalReparse(@NotNull Language lang) { return true; }
    @Override public void rootChanged(@NotNull PsiFile psiFile) { /* 不可变快照 */ }
    @Override public void beforeContentsSynchronized() { /* no-op */ }
    @Override public void contentsSynchronized() { /* no-op */ }
    @Override public @NotNull FileViewProvider clone() {
        return new RemoteLightFileViewProvider(manager, psiFile, language, snapshot, fileType);
    }
    @Override public PsiElement findElementAt(int offset) { return psiFile.findElementAt(offset); }
    @Override public PsiReference findReferenceAt(int offset) {
        PsiElement element = findElementAt(offset);
        return element == null ? null : element.getReference();
    }
    @Override public PsiElement findElementAt(int offset, @NotNull Language lang) { return findElementAt(offset); }
    @Override public PsiElement findElementAt(int offset, @NotNull Class<? extends Language> lang) { return findElementAt(offset); }
    @Override public PsiReference findReferenceAt(int offset, @NotNull Language lang) { return findReferenceAt(offset); }
    @Override public @NotNull FileViewProvider createCopy(@NotNull VirtualFile virtualFile) {
        return new RemoteLightFileViewProvider(manager, psiFile, language, snapshot, fileType);
    }
    @Override public PsiFile getStubBindingRoot() { return psiFile; }
    @Override public @NotNull FileType getFileType() { return fileType; }
}
