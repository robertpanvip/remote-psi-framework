package dev.remotepsi.psi;

import com.intellij.openapi.fileTypes.FileType;
import com.intellij.psi.PsiManager;
import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 远程 PSI 的顶层门面。
 *
 * <p>职责：
 * <ul>
 *   <li>为每个已发布 Snapshot 建立 {@link RemotePsiFactory}（含文件根节点）。</li>
 *   <li>按 documentId 管理"当前活跃 Snapshot"，切换版本时旧 Snapshot 仍可被旧 PSI 引用。</li>
 *   <li>（Phase 5）管理 Snapshot 租约与释放：{@link #releaseSnapshot} 关闭 Reader，
 *       使依赖它的 PSI {@code isValid()} 变为 false；{@link #isStale} 供语义结果丢弃判断。</li>
 * </ul>
 *
 * <p>本类不负责读取文件；映射由外部（控制通道收到 SNAPSHOT_READY 后）调用
 * {@link #openSnapshot} 注入，保持数据层与控制层解耦。租约的真正权威在 Go 侧
 * （见 lifecycle.Registry）；本类维护客户端侧镜像，便于 PSI 层本地判断。
 */
public final class RemotePsiManager {
    private final PsiManager psiManager;
    private final RemoteLanguage language;
    private final SemanticRpcClient rpc;
    private final FileType fileType;

    // documentId -> 当前活跃 factory
    private final Map<Long, RemotePsiFactory> active = new ConcurrentHashMap<>();
    // snapshotId -> factory（含旧版本，供尚未释放的旧 PSI 使用）
    private final Map<Long, RemotePsiFactory> bySnapshot = new ConcurrentHashMap<>();
    // documentId -> 当前版本号（用于 stale 判断）
    private final Map<Long, Long> currentVersion = new ConcurrentHashMap<>();

    public RemotePsiManager(PsiManager psiManager, RemoteLanguage language,
                            SemanticRpcClient rpc, FileType fileType) {
        this.psiManager = psiManager;
        this.language = language;
        this.rpc = rpc == null ? SemanticRpcClient.NOOP : rpc;
        this.fileType = fileType;
    }

    /**
     * 映射一个 Snapshot 并为它建立工厂，设为该 document 的当前版本。
     *
     * @return 该文件根的 PsiFile
     */
    public RemotePsiFile openSnapshot(Path snapshotPath, String fileName) throws IOException {
        SnapshotReader reader = SnapshotReader.open(snapshotPath);
        return register(reader, fileName);
    }

    /** 用已打开的 Reader 注册工厂（便于生命周期门面统一管理 Reader 租约）。
     *
     *  整改 A1：版本单调防线——同一 documentId 的 Snapshot 按携带的 documentVersion
     *  单调递增注册；低于当前版本的迟到结果直接拒绝（IllegalStateException），
     *  绝不让旧版本降级 currentVersion 指针。
     *
     *  @throws IllegalStateException 迟到的旧版本 Snapshot
     */
    public RemotePsiFile register(SnapshotReader reader, String fileName) {
        Long cv = currentVersion.get(reader.documentId);
        if (cv != null && reader.documentVersion < cv) {
            throw new IllegalStateException(
                    "stale snapshot rejected: documentId=" + reader.documentId
                            + " version=" + reader.documentVersion + " < current=" + cv);
        }
        RemotePsiFactory factory = new RemotePsiFactory(
                psiManager, language, reader, rpc, fileName, fileType);
        RemotePsiFile file = factory.getFile();
        active.put(reader.documentId, factory);
        bySnapshot.put(reader.snapshotId, factory);
        currentVersion.put(reader.documentId, reader.documentVersion);
        return file;
    }

    /** 当前活跃文件。 */
    public RemotePsiFile currentFile(long documentId) {
        RemotePsiFactory f = active.get(documentId);
        return f == null ? null : f.getFile();
    }

    /** 按 snapshotId 取工厂（含旧版本），用于验证旧 PSI 仍可读。 */
    public RemotePsiFactory factoryOf(long snapshotId) {
        return bySnapshot.get(snapshotId);
    }

    /**
     * 释放一个 Snapshot：关闭其 Reader 并移除工厂映射。
     * 关闭后，依赖该 Snapshot 的 PSI 元素 isValid() 返回 false（旧版本失效）。
     * 当前版本的 Snapshot 也可被显式释放（由上层确保已切换）。
     */
    public boolean releaseSnapshot(long snapshotId) throws IOException {
        RemotePsiFactory f = bySnapshot.remove(snapshotId);
        if (f == null) return false;
        if (f.getDocumentId() >= 0) active.remove(f.getDocumentId(), f);
        SnapshotReader reader = f.getSnapshot();
        if (reader.isAlive()) reader.close();
        return true;
    }

    /** 迟到语义结果是否应丢弃：snapshotId 非当前 或 version 落后于当前。 */
    public boolean isStale(long documentId, long snapshotId, long version) {
        RemotePsiFactory cur = active.get(documentId);
        if (cur == null || cur.getSnapshotId() != snapshotId) return true;
        Long cv = currentVersion.get(documentId);
        return cv != null && version < cv;
    }

    /** 该 Snapshot 对应的 PSI 是否仍有效（Reader 存活且仍被跟踪）。 */
    public boolean isSnapshotValid(long snapshotId) {
        RemotePsiFactory f = bySnapshot.get(snapshotId);
        return f != null && f.getSnapshot().isAlive();
    }

    public RemoteLanguage getLanguage() { return language; }

    public int activeDocumentCount() { return active.size(); }
    public int trackedSnapshotCount() { return bySnapshot.size(); }
}
