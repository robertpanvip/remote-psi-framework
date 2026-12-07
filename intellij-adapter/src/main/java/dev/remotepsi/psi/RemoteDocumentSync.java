package dev.remotepsi.psi;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import dev.remotepsi.reader.SnapshotReader;
import org.jetbrains.annotations.NotNull;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 方案 A：Document 编辑闭环（受控实现）。
 *
 * <p>职责：
 * <ol>
 *   <li>绑定 Snapshot 时，把 ReadOnly 的 sourceText 同步到 VFS 对应的 Document，
 *       使编辑器文本与 PSI 文本一致（.rpsi 物理文件初始为空）。</li>
 *   <li>注册 DocumentListener，记录每次编辑后的版本号与文本，供上层控制通道
 *       推送给 Go 重新解析；本类不发起 RPC、不在 EDT 等待 Go。</li>
 * </ol>
 *
 * <p>约束：基础 PSI getter 仍零 RPC；本类只在显式绑定/编辑回调时工作。
 */
public final class RemoteDocumentSync {
    private static final Logger LOG = Logger.getInstance(RemoteDocumentSync.class);

    /** documentId -> 当前 Document 版本（每次编辑自增）。 */
    private static final Map<Long, AtomicLong> VERSIONS = new ConcurrentHashMap<>();
    /** documentId -> 最近一次同步的文本（供上层读取推给 Go）。 */
    private static final Map<Long, String> LATEST_TEXT = new ConcurrentHashMap<>();

    private RemoteDocumentSync() {}

    /**
     * 绑定时同步：确保 Document 文本等于 Snapshot.sourceText()。
     * 若 Document 为空或不一致则写入（在 WriteCommandAction 中）。
     * 返回可用于编辑的 Document（可能为 null，如二进制/大文件）。
     */
    public static Document ensureDocument(@NotNull Project project,
                                          @NotNull VirtualFile file,
                                          @NotNull SnapshotReader reader) {
        Document doc = FileDocumentManager.getInstance().getDocument(file, project);
        if (doc == null) return null;
        String src = reader.sourceText();
        if (!src.equals(doc.getText())) {
            writeText(project, doc, src);
        }
        long docId = reader.documentId;
        VERSIONS.putIfAbsent(docId, new AtomicLong(reader.documentVersion));
        LATEST_TEXT.put(docId, src);
        doc.addDocumentListener(new DocumentListener() {
            @Override
            public void documentChanged(@NotNull DocumentEvent e) {
                AtomicLong v = VERSIONS.get(docId);
                if (v != null) v.incrementAndGet();
                LATEST_TEXT.put(docId, doc.getText());
            }
        });
        return doc;
    }

    private static void writeText(@NotNull Project project, Document doc, String text) {
        Runnable action = () -> doc.setText(text);
        ApplicationManager.getApplication().invokeAndWait(() -> {
            if (ApplicationManager.getApplication().isWriteAccessAllowed()) {
                action.run();
            } else {
                WriteCommandAction.runWriteCommandAction(project, action);
            }
        });
    }

    /** 当前 Document 版本（编辑后自增）。未同步返回 -1。 */
    public static long documentVersion(long documentId) {
        AtomicLong v = VERSIONS.get(documentId);
        return v == null ? -1 : v.get();
    }

    /** 最近一次 Document 文本（供上层推给 Go 重解析）。 */
    public static String latestText(long documentId) { return LATEST_TEXT.get(documentId); }

    /** 测试/清理用：移除跟踪。 */
    public static void forget(long documentId) {
        VERSIONS.remove(documentId);
        LATEST_TEXT.remove(documentId);
    }
}
