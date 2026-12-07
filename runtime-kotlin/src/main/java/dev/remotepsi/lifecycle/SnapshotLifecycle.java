package dev.remotepsi.lifecycle;

import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Java/Kotlin 侧快照生命周期门面（Phase 5）。
 *
 * <p>职责：
 * <ul>
 *   <li>映射已发布 Snapshot 后，向控制通道 ACQUIRE 租约；关闭/释放时 RELEASE。</li>
 *   <li>跟踪每个 document 的当前版本指针；{@link #isStale} 判断迟到语义结果是否丢弃。</li>
 *   <li>持有旧版本 Reader 直到租约释放，保证旧 PSI 仍可读（无污染）。</li>
 *   <li>会话心跳由控制通道承载；清理由 Go 侧权威完成。</li>
 * </ul>
 *
 * <p>约束：基础 PSI getter 仍直读 Snapshot，零 RPC；本门面只在打开/关闭边界通信。
 */
public final class SnapshotLifecycle implements AutoCloseable {
    private final ControlChannel channel;
    private final long sessionId;
    // snapshotId -> reader（含旧版本，租约未释放前保持映射）
    private final ConcurrentMap<Long, SnapshotReader> readers = new ConcurrentHashMap<>();
    // documentId -> 当前 snapshotId
    private final ConcurrentMap<Long, Long> current = new ConcurrentHashMap<>();

    public SnapshotLifecycle(ControlChannel channel, long sessionId) throws IOException {
        this.channel = channel;
        this.sessionId = sessionId;
        Map<String, Object> r = channel.call(Json.cmd("REGISTER_SESSION", "sessionId", sessionId));
        if (!Json.asBool(r.get("ok"))) throw new IOException("register session failed");
    }

    /** 映射一个 Snapshot 并 ACQUIRE 租约。 */
    public SnapshotReader open(Path path, long documentId) throws IOException {
        SnapshotReader reader = SnapshotReader.open(path);
        long sid = reader.snapshotId;
        readers.put(sid, reader);
        channel.call(Json.cmd("ACQUIRE", "sessionId", sessionId, "snapshotId", sid));
        return reader;
    }

    /** 通知 Go 侧发布并设当前版本；返回是否被接受（乱序返回 false）。 */
    public boolean publish(long documentId, long treeId, long snapshotId, long version, String path) throws IOException {
        Map<String, Object> r = channel.callRaw(Json.cmd("PUBLISH",
                "sessionId", sessionId, "documentId", documentId, "treeId", treeId,
                "snapshotId", snapshotId, "version", version, "path", path));
        boolean accepted = Json.asBool(r.get("ok")) && Json.asBool(r.get("accepted"));
        if (accepted) current.put(documentId, snapshotId);
        return accepted;
    }

    /** 设置本地当前版本指针（测试辅助：不经 PUBLISH 直接指定）。 */
    public void setCurrent(long documentId, long snapshotId) {
        current.put(documentId, snapshotId);
    }

    public Long currentSnapshot(long documentId) { return current.get(documentId); }

    /** 迟到的语义结果是否应丢弃：snapshotId 非当前 或 version < 当前版本。 */
    public boolean isStale(long documentId, long snapshotId, long version) {
        Long cur = current.get(documentId);
        if (cur == null || cur != snapshotId) return true;
        SnapshotReader r = readers.get(snapshotId);
        return r != null && version < r.documentVersion;
    }

    /** 释放租约并关闭对应 Reader；关闭后依赖它的 PSI.isValid() 变为 false。 */
    public boolean release(long snapshotId) throws IOException {
        SnapshotReader r = readers.remove(snapshotId);
        if (r == null) return false;
        if (r.isAlive()) r.close();
        channel.call(Json.cmd("RELEASE", "sessionId", sessionId, "snapshotId", snapshotId));
        return true;
    }

    /** 取仍被本会话持有的 Reader（含旧版本）。 */
    public SnapshotReader reader(long snapshotId) { return readers.get(snapshotId); }

    public int heldReaderCount() { return readers.size(); }

    public void heartbeat() throws IOException {
        channel.call(Json.cmd("HEARTBEAT", "sessionId", sessionId));
    }

    public long tick() throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("TICK"));
        return Json.asLong(r.get("clock"));
    }

    public Map<String, Object> query(long documentId) throws IOException {
        return channel.call(Json.cmd("QUERY", "documentId", documentId));
    }

    public Map<String, Object> reclaimExpired() throws IOException {
        return channel.call(Json.cmd("RECLAIM_EXPIRED"));
    }

    public List<String> cleanupOrphans(String dir) throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("CLEANUP_ORPHANS", "dir", dir));
        List<String> out = new ArrayList<>();
        for (Object o : Json.asArray(r.get("removed"))) out.add(String.valueOf(o));
        return out;
    }

    @Override
    public void close() throws IOException {
        List<Long> ids = new ArrayList<>(readers.keySet());
        for (long sid : ids) {
            try { release(sid); } catch (Exception ignored) {}
        }
    }
}
