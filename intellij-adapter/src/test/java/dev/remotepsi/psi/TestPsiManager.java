package dev.remotepsi.psi;

import com.intellij.codeInsight.multiverse.CodeInsightContext;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiModificationTracker;

/**
 * 最小 PsiManager 桩，仅用于单元测试中实例化 RemotePsi* 对象。
 *
 * <p>说明：这不是"mock IntelliJ PSI"——被测对象是我们自己的 RemotePsiElement 逻辑，
 * PsiManager 在此仅作为 LightElement 构造器所需的宿主句柄。
 * 真正的 PsiManager 集成（PsiManager.findFile 等）属于 Phase 4，需完整 IDE 环境。
 */
public final class TestPsiManager extends PsiManager {
    @Override public Project getProject() { return null; }
    @Override public PsiFile findFile(VirtualFile file) { return null; }
    @Override public PsiFile findFile(VirtualFile file, CodeInsightContext context) { return null; }
    @Override public FileViewProvider findViewProvider(VirtualFile file) { return null; }
    @Override public FileViewProvider findViewProvider(VirtualFile file, CodeInsightContext context) { return null; }
    @Override public PsiDirectory findDirectory(VirtualFile file) { return null; }
    @Override public boolean areElementsEquivalent(PsiElement a, PsiElement b) { return a == b; }
    @Override public void reloadFromDisk(PsiFile file) { }
    @Override public void addPsiTreeChangeListener(PsiTreeChangeListener l) { }
    @Override public void addPsiTreeChangeListener(PsiTreeChangeListener l, Disposable d) { }
    @Override public void addPsiTreeChangeListenerBackgroundable(PsiTreeChangeListener l, Disposable d) { }
    @Override public void removePsiTreeChangeListener(PsiTreeChangeListener l) { }
    @Override public PsiModificationTracker getModificationTracker() { return null; }
    @Override public void startBatchFilesProcessingMode() { }
    @Override public void finishBatchFilesProcessingMode() { }
    @Override public <T> T runInBatchFilesMode(Computable<T> computable) { return computable.compute(); }
    @Override public boolean isDisposed() { return false; }
    @Override public void dropResolveCaches() { }
    @Override public void dropPsiCaches() { }
    @Override public boolean isInProject(PsiElement e) { return true; }
    @Override public FileViewProvider findCachedViewProvider(VirtualFile file) { return null; }
}
