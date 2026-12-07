package dev.remotepsi.shm;

import dev.remotepsi.reader.SnapshotReader;
import dev.remotepsi.runtime.RemoteRuntime;
import dev.remotepsi.runtime.RuntimeSupport;
import dev.remotepsi.runtime.SnapshotSource;

import dev.remotepsi.lifecycle.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * SharedMemory arena transport 的 RemoteRuntime 实现（Phase 10 第二阶段第 ① 步）。
 *
 * <p>边界声明：
 * <ul>
 *   <li>本实现把 shm arena 作为 <b>只读快照来源</b>接入 Runtime SPI；
 *       {@code requestSnapshot} 等待 server 发布下一代后返回 {@link ShmSnapshotSource}，
 *       Session 的过期丢弃/换代框架原样生效。</li>
 *   <li>文本编辑写回（{@link #updateDocument}）走 SPSC 命令环（第二阶段）：
 *       发送 CHANGE_DOCUMENT 后等待 Go 发布新代，descriptor 从新 epoch 构造。
 *       arena 未启用命令环时明确失败，不伪装支持。</li>
 *   <li>arena 为单文档 demo（shmserver 每 arena 发布一个文档）；多文档路由命令
 *       通道阶段设计。文档文本以 server 发布为准（fullText 参数不参与）——
 *       这是此阶段如实标注的限制。</li>
 * </ul>
 */
public final class ShmRemoteRuntime implements RemoteRuntime {

    private final Path arenaPath;
    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "shm-remote-runtime");
        t.setDaemon(true);
        return t;
    });
    private volatile ShmArenaReader arena;
    private volatile ShmCommandChannel command;
    private volatile Object semanticClient;
    private final long commandTimeoutMs;

    public ShmRemoteRuntime(Path arenaPath) { this(arenaPath, 10_000); }

    /** commandTimeoutMs：命令环等待结果的超时（修复 R33：不永久阻塞）。 */
    public ShmRemoteRuntime(Path arenaPath, long commandTimeoutMs) {
        this.arenaPath = arenaPath;
        this.commandTimeoutMs = commandTimeoutMs;
    }

    public void setSemanticClient(Object client) { this.semanticClient = client; }

    /** 是否已有可用命令环（供测试/装配方探测）。 */
    public boolean hasCommandChannel() { return command != null; }

    @Override
    public synchronized void start() throws Exception {
        if (arena == null) {
            arena = ShmArenaReader.open(arenaPath);
            if (arena.commandsEnabled() && command == null) {
                command = ShmCommandChannel.open(arenaPath, commandTimeoutMs);
            }
        }
    }

    @Override
    public RuntimeSupport.SnapshotDescriptor openDocument(long documentId, long treeId,
                                                          String source, long documentVersion,
                                                          Path snapshotDir) throws Exception {
        ShmArenaReader ar = requireArena();
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            long slot = ar.activeSlotAcquire();
            long epoch = ar.publishEpochAcquire();
            if (slot != ShmArenaReader.NO_SLOT) {
                return descriptorAt(ar, slot, epoch, documentId);
            }
            Thread.sleep(20);
        }
        throw new IllegalStateException("no snapshot published in arena within 10s: " + arenaPath);
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> updateDocument(
            long documentId, long documentVersion,
            Iterable<RuntimeSupport.RemoteTextEdit> edits, Path snapshotDir) {
        final ShmCommandChannel cmd = command;
        final ShmArenaReader ar = arena;
        if (cmd == null || ar == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "ShmRemoteRuntime not started or arena has no command rings"));
        }
        final long baselineEpoch = ar.publishEpochAcquire();
        // 组装 CHANGE_DOCUMENT（复用 documentserver 命令契约）
        StringBuilder b = new StringBuilder("{");
        b.append("\"op\":\"CHANGE_DOCUMENT\"").append(",\"documentId\":").append(documentId);
        b.append(",\"sessionId\":").append(documentId);
        b.append(",\"version\":").append(documentVersion);
        b.append(",\"edits\":[");
        int i = 0;
        for (RuntimeSupport.RemoteTextEdit e : edits) {
            if (i++ > 0) b.append(',');
            b.append("{\"startUtf16\":").append(e.startUtf16)
                    .append(",\"endUtf16\":").append(e.endUtf16)
                    .append(",\"replacement\":").append(Json.quoteValue(e.replacement))
                    .append('}');
        }
        b.append("]}");
        final String payload = b.toString();
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> resp = cmd.call(payload, commandTimeoutMs);
                if (!Json.asBool(resp.get("ok"))) {
                    throw new IOException("CHANGE_DOCUMENT via shm: " + resp.get("error"));
                }
                // 等待 Go 原子发布新代（epoch 前进）；descriptor 从新 epoch 构造，
                // 身份校验 (docId/snapshotId) 在 descriptorAt 内完成。
                long deadline = System.currentTimeMillis() + commandTimeoutMs;
                while (System.currentTimeMillis() < deadline) {
                    long epoch = ar.publishEpochAcquire();
                    long slot = ar.activeSlotAcquire();
                    if (epoch > baselineEpoch && slot != ShmArenaReader.NO_SLOT) {
                        try {
                            RuntimeSupport.SnapshotDescriptor d = descriptorAt(ar, slot, epoch, documentId);
                            if (d.documentVersion >= documentVersion) return d;
                            // 版本未追上（可能读到中间代）：继续等
                        } catch (Exception ignored) { /* 发布切换中，重试 */ }
                    }
                    Thread.sleep(5);
                }
                throw new IllegalStateException("no new shm generation after CHANGE_DOCUMENT within "
                        + commandTimeoutMs + "ms");
            } catch (IOException e) {
                throw new RuntimeException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("shm updateDocument interrupted", e);
            }
        }, pool);
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> requestSnapshot(
            long documentId, long documentVersion, String fullText, Path snapshotDir) {
        ShmArenaReader ar = arena;
        if (ar == null) return CompletableFuture.failedFuture(new IllegalStateException("runtime not started"));
        final long baselineEpoch = ar.publishEpochAcquire();
        return CompletableFuture.supplyAsync(() -> {
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                long epoch = ar.publishEpochAcquire();
                long slot = ar.activeSlotAcquire();
                if (epoch > baselineEpoch && slot != ShmArenaReader.NO_SLOT) {
                    try {
                        return descriptorAt(ar, slot, epoch, documentId);
                    } catch (Exception e) {
                        // 发布仍在切换/复用：等待下一轮（openSlotChecked 内部有 epoch 复核）
                    }
                }
                try { Thread.sleep(10); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("shm requestSnapshot interrupted", e);
                }
            }
            throw new IllegalStateException("no new shm generation after epoch " + baselineEpoch
                    + " within 30s");
        }, pool);
    }

    /** 从当前 active slot 提取 descriptor（打开 Reader 做身份校验后立即关闭）。 */
    private RuntimeSupport.SnapshotDescriptor descriptorAt(ShmArenaReader ar, long slot, long epoch,
                                                            long expectedDocId) throws Exception {
        long snapId = ar.snapshotIdAt(slot, epoch);
        try (SnapshotReader r = ar.openSlotChecked(slot, epoch)) {
            if (r.documentId != expectedDocId) {
                throw new IOException("shm snapshot belongs to doc " + r.documentId
                        + " but expected " + expectedDocId);
            }
            RuntimeSupport.SnapshotDescriptor d = new RuntimeSupport.SnapshotDescriptor(
                    r.documentId, r.treeId, r.documentVersion, r.snapshotId, null,
                    (SnapshotSource) new ShmSnapshotSource(arenaPath, slot, epoch, r.snapshotId));
            if (d.snapshotId != snapId) {
                throw new IOException("descriptor/slot snapshotId mismatch");
            }
            return d;
        }
    }

    @Override public Object semanticClient() { return semanticClient; }

    @Override
    public boolean isAlive() {
        ShmArenaReader ar = arena;
        if (ar == null) return false;
        long hb = ar.heartbeatMs();
        // 心跳 10s 内且 server 进程仍存在；进程已死但 arena 可读时仍返回 false（如实）
        boolean fresh = System.currentTimeMillis() - hb < 10_000;
        try {
            ProcessHandle ph = ProcessHandle.of(ar.serverPid()).orElse(null);
            return fresh && ph != null && ph.isAlive();
        } catch (Exception e) {
            return false;
        }
    }

    @Override public void releaseDocument(long documentId) { /* arena 无会话态，租约走 Session */ }

    @Override
    public void close() throws Exception {
        pool.shutdownNow();
        ShmCommandChannel c = command;
        if (c != null) { try { c.close(); } catch (Exception ignored) {} command = null; }
        ShmArenaReader ar = arena;
        if (ar != null) { ar.close(); arena = null; }
    }

    private ShmArenaReader requireArena() throws Exception {
        ShmArenaReader ar = arena;
        if (ar == null) { start(); ar = arena; }
        return ar;
    }
}
