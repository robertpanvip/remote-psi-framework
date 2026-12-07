package dev.remotepsi.runtime;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * RemoteRuntime 的 Mock 实现（测试专用，非空壳抽象）。
 *
 * <p>真实用途：
 * <ul>
 *   <li>一致性与乱序场景测试：脚本化控制结果返回顺序与延迟
 *       （如 H/I 场景——旧版本结果晚于新版本返回）。</li>
 *   <li>Runtime 崩溃/重启模拟：{@link #failNextUpdate}。</li>
 * </ul>
 *
 * <p>Mock 不生成 Snapshot 内容——Snapshot 文件由测试预先准备好
 * （gowriter 生成或程序化构造），Mock 只按脚本投递描述符。
 * 这保证被测逻辑（状态机/版本校验）面对的是真实 mmap 文件。
 */
public final class MockRemoteRuntime implements RemoteRuntime {

    private final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mock-remote-runtime");
        t.setDaemon(true);
        return t;
    });

    /** 按脚本排队的结果：delayMs + descriptor。 */
    private static final class Scripted {
        final long delayMs;
        final RuntimeSupport.SnapshotDescriptor descriptor;
        final RuntimeException failure;
        Scripted(long delayMs, RuntimeSupport.SnapshotDescriptor d, RuntimeException f) {
            this.delayMs = delayMs; this.descriptor = d; this.failure = f;
        }
    }

    private final Deque<Scripted> script = new ArrayDeque<>();
    private final List<long[]> updateRequests = new ArrayList<>();
    private final List<String> openRequests = new ArrayList<>();
    private volatile boolean started;
    private volatile boolean alive = true;
    private volatile Object semanticClient; // SemanticRpcClient

    public void setSemanticClient(Object semanticClient) { this.semanticClient = semanticClient; }

    /** 排队一次 updateDocument 结果（延迟毫秒后返回）。 */
    public void enqueueSnapshot(long delayMs, RuntimeSupport.SnapshotDescriptor d) {
        script.addLast(new Scripted(delayMs, d, null));
    }

    /** 排队一次失败（模拟 Runtime 崩溃/错误响应）。 */
    public void failNextUpdate(long delayMs, String message) {
        script.addLast(new Scripted(delayMs, null, new RuntimeException(message)));
    }

    public List<long[]> updateRequests() { return List.copyOf(updateRequests); }
    public List<String> openRequests() { return List.copyOf(openRequests); }
    public int pendingScriptSize() { return script.size(); }

    @Override public void start() { started = true; }

    @Override
    public RuntimeSupport.SnapshotDescriptor openDocument(long documentId, long treeId,
                                                          String source, long documentVersion,
                                                          Path snapshotDir) {
        openRequests.add(documentId + ":" + documentVersion);
        throw new UnsupportedOperationException(
                "MockRemoteRuntime.openDocument: initial snapshot must be bound via "
                        + "RemotePsiSession.bindInitial (test prepares real snapshot files)");
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> updateDocument(
            long documentId, long documentVersion,
            Iterable<RuntimeSupport.RemoteTextEdit> edits, Path snapshotDir) {
        updateRequests.add(new long[]{documentId, documentVersion});
        Scripted next = script.pollFirst();
        if (next == null) {
            return CompletableFuture.failedFuture(
                    new IllegalStateException("no scripted response for dv=" + documentVersion));
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                TimeUnit.MILLISECONDS.sleep(next.delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            if (next.failure != null) throw next.failure;
            return next.descriptor;
        }, pool);
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> requestSnapshot(
            long documentId, long documentVersion, String fullText, Path snapshotDir) {
        // 与 updateDocument 共用同一脚本队列（requestSnapshot 是无编辑的全量重解析）
        return updateDocument(documentId, documentVersion, List.of(), snapshotDir);
    }

    @Override public Object semanticClient() { return semanticClient; }
    @Override public boolean isAlive() { return alive && started; }

    /** 模拟 Runtime 进程崩溃。 */
    public void crash() { alive = false; }
    /** 模拟 Runtime 重启。 */
    public void restart() { alive = true; }

    @Override public void releaseDocument(long documentId) { }

    @Override public void close() {
        pool.shutdownNow();
        script.clear();
    }
}
