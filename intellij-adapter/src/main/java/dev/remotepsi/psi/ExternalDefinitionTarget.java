package dev.remotepsi.psi;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.net.URI;

/**
 * 把跨文件定义（file:// URI + 0 基行列）解析成可导航的 PsiElement。
 *
 * <p>用于 std/GOROOT 外部符号：目标源码不在当前项目、也没有对应语言插件时，
 * 依然通过 {@link PsiManager#findFile(VirtualFile)} 拿到（可能是纯文本的）PsiFile，
 * 再按行列定位到元素。{@link GotoDeclarationHandler} 消费返回的元素即完成跳转。
 *
 * <p>零语言语义：这里只做 URI→文件→行列的机械定位，不做任何 GX/Go 解析。
 */
public final class ExternalDefinitionTarget {
    private ExternalDefinitionTarget() {}

    /**
     * 解析外部定义为可导航元素；失败返回 null（调用方降级为无跳转）。
     */
    public static @Nullable PsiElement resolve(Project project, SemanticRpcClient.FileDefinition def) {
        if (project == null || def == null || def.uri == null) return null;
        final VirtualFile[] vfHolder = new VirtualFile[1];
        Runnable read = () -> {
            try {
                URI uri = URI.create(def.uri);
                String path = uri.getPath();
                if (path == null || path.isEmpty()) return;
                vfHolder[0] = LocalFileSystem.getInstance().findFileByIoFile(new File(path));
            } catch (RuntimeException ignored) {
                // 非法 URI：降级为无跳转
            }
        };
        // findFileByIoFile 可能触发 VFS 访问，放到读动作里（EDT 调用时安全嵌套）。
        if (ApplicationManager.getApplication().isReadAccessAllowed()) {
            read.run();
        } else {
            ApplicationManager.getApplication().runReadAction(read);
        }
        VirtualFile vf = vfHolder[0];
        if (vf == null || !vf.isValid()) return null;

        PsiFile psiFile = PsiManager.getInstance(project).findFile(vf);
        if (psiFile == null) return null;

        // 行列 -> offset：优先用 Document（按行首偏移），失败则用 0。
        int targetOffset = offsetOf(project, psiFile, def.line, def.col);
        PsiElement at = psiFile.findElementAt(targetOffset);
        return at != null ? at : psiFile;
    }

    private static int offsetOf(Project project, PsiFile psiFile, int line, int col) {
        try {
            com.intellij.openapi.editor.Document doc =
                    FileDocumentManager.getInstance().getDocument(psiFile.getVirtualFile());
            if (doc == null) return 0;
            if (line < 0 || line >= doc.getLineCount()) return 0;
            int lineStart = doc.getLineStartOffset(line);
            int lineEnd = doc.getLineEndOffset(line);
            int off = lineStart + Math.max(0, col);
            return Math.min(off, lineEnd);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }
}
