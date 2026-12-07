package dev.remotepsi.psi;

import dev.remotepsi.runtime.RemoteRuntime;
import dev.remotepsi.runtime.RuntimeSupport;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 把 {@link RemoteRuntime}（SPI）接入 {@link RemotePsiSession.ParseExecutor} 的桥。
 *
 * <p>职责边界：
 * <ul>
 *   <li>Adapter 只见 SPI 接口——不知道 Go 子进程启动方式/内部结构/tsgo 细节。</li>
 *   <li>requestParse 携带 documentVersion，经 SPI 的 {@code requestSnapshot}
 *       发起全量重解析；结果回带同版本，由 Session 过期丢弃。</li>
 *   <li>完成回调在后台线程执行 {@code onSnapshotReady}（绝不回 EDT 等待）。</li>
 *   <li>Runtime 崩溃/失败：记录失败计数 + errorSink，Session 保持 DIRTY，
 *       等待下一次编辑重试——不吞异常也不污染状态。</li>
 * </ul>
 *
 * <p>用法（Session 与桥互相引用，需两步构造）：
 * <pre>{@code
 *   RuntimeParseBridge bridge = new RuntimeParseBridge(rt, docId, dir, null);
 *   RemotePsiSession session = new RemotePsiSession(docId, mgr, lifecycle, bridge);
 *   bridge.attach(session);
 * }</pre>
 */
public final class RuntimeParseBridge implements RemotePsiSession.ParseExecutor {
    private final RemoteRuntime runtime;
    private final long documentId;
    private final Path snapshotDir;
    private final Consumer<String> errorSink;
    private volatile RemotePsiSession session;
    private final AtomicLong failures = new AtomicLong();

    public RuntimeParseBridge(@NotNull RemoteRuntime runtime, long documentId,
                              @NotNull Path snapshotDir, @Nullable Consumer<String> errorSink) {
        this.runtime = runtime;
        this.documentId = documentId;
        this.snapshotDir = snapshotDir;
        this.errorSink = errorSink;
    }

    /** 接线：设置回调目标 Session（必须在发起解析前完成）。 */
    public void attach(@NotNull RemotePsiSession session) {
        if (session.documentId() != documentId) {
            throw new IllegalArgumentException("session documentId mismatch: "
                    + session.documentId() + " != " + documentId);
        }
        this.session = session;
    }

    @Override
    public void requestParse(long docId, long documentVersion, String text) {
        RemotePsiSession target = session;
        if (target == null) {
            throw new IllegalStateException("RuntimeParseBridge not attached to a session");
        }
        CompletableFuture<RuntimeSupport.SnapshotDescriptor> f =
                runtime.requestSnapshot(documentId, documentVersion, text, snapshotDir);
        f.whenComplete((desc, err) -> {
            if (err != null) {
                failures.incrementAndGet();
                if (errorSink != null) {
                    errorSink.accept("requestSnapshot(dv=" + documentVersion + ") failed: " + err);
                }
                return; // Session 保持 DIRTY；下一次编辑重试
            }
            try {
                // 过期丢弃由 Session.onSnapshotReady 负责（后台线程，零 EDT 等待）。
                // shm transport 通过 desc.source 传递 slot 身份；旧 Runtime 仍走文件路径。
                if (desc.source != null) {
                    target.onSnapshotReady(desc.documentVersion, desc.snapshotId, desc.source);
                } else {
                    target.onSnapshotReady(desc.documentVersion, desc.snapshotId, desc.snapshotPath);
                }
            } catch (Exception e) {
                failures.incrementAndGet();
                if (errorSink != null) {
                    errorSink.accept("onSnapshotReady(dv=" + desc.documentVersion + ") failed: " + e);
                }
            }
        });
    }

    /** 失败计数（测试可观测）。 */
    public long failureCount() { return failures.get(); }
}
