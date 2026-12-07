package dev.remotepsi.psi;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * PSI/ASTNode 修改类操作的统一翻译入口（Phase 9 第四阶段）。
 *
 * <p>影子 PSI 本身不可变（Snapshot 不可变，{@code getNode()} 仍返回 null）。修改类操作
 * 不原地改树，而是把结构操作翻译成等价的 UTF-16 文本编辑，应用到底层平台
 * {@link Document}。之后既有闭环原样生效：
 *
 * <pre>
 *   Document.replaceString
 *     → RemoteDocumentSync.DocumentListener（版本自增 + LATEST_TEXT）
 *     → edit hook（RemotePsiSession.onDocumentEdited）
 *     → RuntimeParseBridge.requestParse → Go CHANGE_DOCUMENT / 重解析
 *     → 新 Snapshot 换代 → 新 generation 工厂
 * </pre>
 *
 * <p><b>为何这样设计</b>：Go 始终持有权威文本与 AST；Java 侧仅在 EDT 内做一次 O(n)
 * 文本替换（不 RPC、不等 Go），语义一致性由版本状态机保证。这样"两边都能操作"——
 * Java 通过 Document → Go 重解析，Go 通过发布新 Snapshot → Java 换代。
 *
 * <p><b>陈旧代数防线</b>：编辑Offset来自某一代 Snapshot 的 {@link SnapshotReader.NodeView}。
 * 若该文档已被编辑过（{@link RemoteDocumentSync#documentVersion(long)} 已自增），旧 PSI
 * 的 Offset 已失效，必须拒绝，否则会把编辑写到错误位置。这是"正确性优先"的硬约束。
 *
 * <p><b>无 Document 时不伪装支持</b>：纯内存 {@code RemoteLightFileViewProvider}
 * （无 VFS）取不到 Document，抛出带明确原因的 {@link IncorrectOperationException}。
 */
public final class RemoteDocumentEdits {
    private RemoteDocumentEdits() {}

    /**
     * 把一组文本编辑应用到底层 Document。
     *
     * @param owner 触发编辑的 PSI 元素（提供 containingFile / VirtualFile / Snapshot 版本）
     * @param edits UTF-16 区间编辑，可多个；内部按起点降序应用以免 Offset 漂移
     * @throws IncorrectOperationException 无 Document / PSI 陈旧 / 区间非法
     */
    public static void apply(@NotNull RemotePsiElement owner, @NotNull List<TextEdit> edits) {
        if (edits.isEmpty()) return;
        Document doc = documentOf(owner);
        if (doc == null) {
            throw new IncorrectOperationException(
                    "remote PSI has no writable Document (in-memory/light file): "
                            + "edit requires a VFS-bound .rpsi file with a platform Document");
        }

        // 陈旧代数拒绝：Offset 来自某一代 Snapshot，仅当 Document 文本仍与该代 sourceText
        // 完全一致时，Offset 才可信。用文本相等而非版本号做守卫，可避开首次文本同步
        // （writeTextAsync）对版本号的干扰，且对"直接编辑 Document"同样有效。
        String expected = owner.snapshot.sourceText();
        if (!expected.contentEquals(doc.getCharsSequence())) {
            throw new IncorrectOperationException(
                    "stale remote PSI generation: Document text diverged from snapshot "
                            + owner.snapshot.snapshotId
                            + " (documentVersion=" + owner.snapshot.documentVersion
                            + "); re-acquire PSI after the snapshot switch before editing");
        }

        int len = doc.getTextLength();
        for (TextEdit e : edits) {
            if (e.startUtf16 < 0 || e.endUtf16 < e.startUtf16 || e.endUtf16 > len) {
                throw new IncorrectOperationException(
                        "text edit out of document bounds: [" + e.startUtf16 + "," + e.endUtf16
                                + ") document length=" + len);
            }
        }

        List<TextEdit> descending = new ArrayList<>(edits);
        descending.sort((a, b) -> Integer.compare(b.startUtf16, a.startUtf16));
        Project project = projectOf(owner);
        Runnable run = () -> {
            for (TextEdit e : descending) {
                doc.replaceString(e.startUtf16, e.endUtf16, e.replacement);
            }
        };
        if (project != null) {
            // IntelliJ 要求在 WriteCommand 上下文内改 Document（仅 WriteAction 不够）。
            WriteCommandAction.runWriteCommandAction(project, run);
        } else {
            // 无 Project 的裸单元测试场景：至少保证在写锁内执行。
            ApplicationManager.getApplication().runWriteAction(run);
        }
    }

    /** 该元素是否可编辑：取得到平台 Document 且 Document 文本仍等于本代 sourceText。 */
    public static boolean writable(@NotNull RemotePsiElement owner) {
        Document doc = documentOf(owner);
        if (doc == null) return false;
        return owner.snapshot.sourceText().contentEquals(doc.getCharsSequence());
    }

    /** 单个 UTF-16 区间编辑。 */
    public static final class TextEdit {
        public final int startUtf16;
        public final int endUtf16;
        public final String replacement;

        public TextEdit(int startUtf16, int endUtf16, @NotNull String replacement) {
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.replacement = replacement;
        }

        @Override public String toString() {
            return "[" + startUtf16 + "," + endUtf16 + ")=\"" + replacement + "\"";
        }
    }

    private static Document documentOf(RemotePsiElement owner) {
        // 优先用元素的 containingFile；经 findChildrenOfType/getFirstChild 遍历得到的
        // 子节点其 containingFile 可能为 null，此时回退到 factory 持有的权威文件根节点。
        // factory.getFile() 是唯一在构造期就绑定 VirtualFile 的对象，故最可靠。
        PsiFile file = owner.getContainingFile();
        if (file == null && owner.factory != null) file = owner.factory.getFile();
        if (file == null) return null;
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return null;
        Project project = projectOf(owner);
        if (project == null) return null;
        return FileDocumentManager.getInstance().getDocument(vf, project);
    }

    private static Project projectOf(RemotePsiElement owner) {
        return owner.getManager() == null ? null : owner.getManager().getProject();
    }
}
