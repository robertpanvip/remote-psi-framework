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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * 方案 A：Document 编辑闭环（受控实现）——整改版。
 *
 * <p>职责：
 * <ol>
 *   <li>绑定 Snapshot 时，把 ReadOnly 的 sourceText 同步到 VFS 对应的 Document，
 *       使编辑器文本与 PSI 文本一致（.rpsi 物理文件初始为空）。</li>
 *   <li>注册 DocumentListener（<b>每个 documentId 仅注册一次</b>，修复旧版
 *       重复注册导致版本号被重复递增的缺陷），编辑后递增版本并把文本/版本
 *       交给注册的编辑回调（如 {@link RemotePsiSession#onDocumentEdited}）。</li>
 * </ol>
 *
 * <p>约束（整改后）：
 * <ul>
 *   <li>基础 PSI getter 仍零 RPC；本类只在显式绑定/编辑回调时工作。</li>
 *   <li>初始文本写入<b>不再使用 invokeAndWait</b>（死锁风险）：EDT+写锁内直接执行，
 *       否则经 invokeLater 调度写命令，调用方不等待。</li>
 *   <li>版本语义：documentVersion 每次编辑恰好 +1，由本类唯一权威维护。</li>
 * </ul>
 */
public final class RemoteDocumentSync {
    private static final Logger LOG = Logger.getInstance(RemoteDocumentSync.class);

    /** documentId -> 当前 Document 版本（每次编辑恰好自增 1）。 */
    private static final Map<Long, AtomicLong> VERSIONS = new ConcurrentHashMap<>();
    /** documentId -> 最近一次同步的文本（供上层读取推给 Go）。 */
    private static final Map<Long, String> LATEST_TEXT = new ConcurrentHashMap<>();
    /** 已挂监听的 documentId：保证同一文档只注册一次 DocumentListener。 */
    private static final Set<Long> LISTENING = new CopyOnWriteArraySet<>();
    /** 编辑回调：(documentId, documentVersion, newText)。由 Session 注册。 */
    private static final Map<Long, BiConsumer<Long, String>> EDIT_HOOKS = new ConcurrentHashMap<>();

    private RemoteDocumentSync() {}

    /**
     * 绑定时同步：确保 Document 文本等于 Snapshot.sourceText()。
     * 若 Document 为空或不一致则调度写入（不阻塞调用线程）。
     * 返回可用于编辑的 Document（可能为 null，如二进制/大文件）。
     */
    public static Document ensureDocument(@NotNull Project project,
                                          @NotNull VirtualFile file,
                                          @NotNull SnapshotReader reader) {
        Document doc = FileDocumentManager.getInstance().getDocument(file, project);
        if (doc == null) return null;
        String src = reader.sourceText();
        if (!src.equals(doc.getText())) {
            writeTextAsync(project, doc, src);
        }
        long docId = reader.documentId;
        VERSIONS.putIfAbsent(docId, new AtomicLong(reader.documentVersion));
        LATEST_TEXT.put(docId, src);
        registerListenerOnce(docId, doc);
        return doc;
    }

    /** 注册编辑回调（在 ensureDocument 之前调用可确保不漏首次编辑）。 */
    public static void setEditHook(long documentId, BiConsumer<Long, String> hook) {
        if (hook == null) EDIT_HOOKS.remove(documentId);
        else EDIT_HOOKS.put(documentId, hook);
    }

    private static void registerListenerOnce(long docId, Document doc) {
        if (!LISTENING.add(docId)) return; // 已监听：不重复注册
        doc.addDocumentListener(new DocumentListener() {
            @Override
            public void documentChanged(@NotNull DocumentEvent e) {
                AtomicLong v = VERSIONS.get(docId);
                if (v != null) v.incrementAndGet(); // 与 Session 内部版本同步伐：每编辑恰好 +1
                String text = doc.getText();
                LATEST_TEXT.put(docId, text);
                BiConsumer<Long, String> hook = EDIT_HOOKS.get(docId);
                if (hook != null) {
                    try {
                        hook.accept(docId, text);
                    } catch (Throwable t) {
                        LOG.error("edit hook failed for document " + docId, t);
                    }
                }
            }
        });
    }

    /**
     * 非阻塞文本写入：EDT 且已持写锁 -> 直接执行；
     * 否则调度到 EDT 用 WriteCommandAction 执行。<b>不等待完成</b>。
     */
    private static void writeTextAsync(@NotNull Project project, Document doc, String text) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (ApplicationManager.getApplication().isWriteAccessAllowed()) {
                doc.setText(text);
            } else {
                WriteCommandAction.runWriteCommandAction(project, () -> doc.setText(text));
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

    /** 测试/清理用：移除跟踪（含监听标记与编辑回调）。 */
    public static void forget(long documentId) {
        VERSIONS.remove(documentId);
        LATEST_TEXT.remove(documentId);
        LISTENING.remove(documentId);
        EDIT_HOOKS.remove(documentId);
    }

    /** 测试可观测：该 document 是否已挂监听。 */
    public static boolean isListening(long documentId) { return LISTENING.contains(documentId); }
}
