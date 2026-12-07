package dev.remotepsi.runtime;

import dev.remotepsi.lifecycle.ControlChannel;
import dev.remotepsi.lifecycle.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * RemoteRuntime 的 Go 语言实现（整改 P1-5）。
 *
 * <p>边界声明：
 * <ul>
 *   <li>本类是 <b>唯一</b> 知道 "Go documentserver 子进程 + line-JSON 控制协议" 的地方；
 *       IntelliJ Adapter 只见 {@link RemoteRuntime} 接口。</li>
 *   <li>未来 Rust Runtime 只需提供新的 RemoteRuntime 实现，协议层（Snapshot ABI v2）
 *       不变，Adapter 零改动。</li>
 *   <li>所有跨进程 I/O 在后台线程池执行；updateDocument 返回 future。</li>
 * </ul>
 */
public final class GoRemoteRuntime implements RemoteRuntime {

    private final String serverBinary;
    private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "remote-psi-runtime");
        t.setDaemon(true);
        return t;
    });
    private volatile ControlChannel channel;
    private volatile Object semanticClient; // SemanticRpcClient（由装配方注入）

    public GoRemoteRuntime(String serverBinary) {
        this.serverBinary = serverBinary;
    }

    /** 注入语义客户端（TcpSemanticRpcClient 或 NOOP）。参数按 SemanticRpcClient 处理。 */
    public void setSemanticClient(Object semanticClient) {
        this.semanticClient = semanticClient;
    }

    @Override
    public void start() throws Exception {
        if (channel == null) {
            synchronized (this) {
                if (channel == null) channel = new ControlChannel(serverBinary);
            }
        }
    }

    @Override
    public RuntimeSupport.SnapshotDescriptor openDocument(long documentId, long treeId,
                                                          String source, long documentVersion,
                                                          Path snapshotDir) throws Exception {
        ControlChannel ch = requireChannel();
        long initialSnapshotId = 1; // documentserver 以 OPEN_DOCUMENT 的 snapshotId 为起点递增
        Map<String, Object> r = ch.call(Json.cmd("OPEN_DOCUMENT",
                "documentId", documentId, "treeId", treeId,
                "sessionId", documentId, // 单会话进程：用 documentId 作会话标识
                "version", documentVersion, "snapshotId", initialSnapshotId,
                "source", source, "dir", snapshotDir.toString()));
        require(r.get("ok") != null && Json.asBool(r.get("ok")), "OPEN_DOCUMENT failed: " + r.get("error"));
        return new RuntimeSupport.SnapshotDescriptor(
                documentId, treeId,
                Json.asLong(r.get("version")),
                Json.asLong(r.get("snapshotId")),
                snapshotDir.resolve("snapshot-" + Json.asLong(r.get("snapshotId")) + ".bin"));
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> updateDocument(
            long documentId, long documentVersion, Iterable<RuntimeSupport.RemoteTextEdit> edits, Path snapshotDir) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                ControlChannel ch = requireChannel();
                StringBuilder b = new StringBuilder("{");
                b.append("\"op\":\"CHANGE_DOCUMENT\"");
                b.append(",\"documentId\":").append(documentId);
                b.append(",\"sessionId\":").append(documentId);
                b.append(",\"version\":").append(documentVersion);
                b.append(",\"dir\":").append(Json.quoteValue(snapshotDir.toString()));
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
                Map<String, Object> r = ch.call(b.toString());
                if (!Json.asBool(r.get("ok"))) {
                    throw new IOException("CHANGE_DOCUMENT failed: " + r.get("error"));
                }
                long newSnap = Json.asLong(r.get("snapshotId"));
                return new RuntimeSupport.SnapshotDescriptor(
                        documentId, 0, Json.asLong(r.get("version")), newSnap,
                        snapshotDir.resolve("snapshot-" + newSnap + ".bin"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, pool);
    }

    @Override
    public CompletableFuture<RuntimeSupport.SnapshotDescriptor> requestSnapshot(
            long documentId, long documentVersion, String fullText, Path snapshotDir) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                ControlChannel ch = requireChannel();
                // 1. 查询 Go 权威文本的 UTF-16 长度（documentserver 是文本权威）
                Map<String, Object> q = ch.call(Json.cmd("QUERY_DOCUMENT", "documentId", documentId));
                if (!Json.asBool(q.get("ok"))) {
                    throw new IOException("QUERY_DOCUMENT failed: " + q.get("error")
                            + "（需先 openDocument）");
                }
                long curLen = Json.asLong(q.get("sourceUtf16Length"));
                // 2. 全量替换 + 重解析：把 [0, curLen) 替换为 fullText
                String cmd = "{"
                        + "\"op\":\"CHANGE_DOCUMENT\""
                        + ",\"documentId\":" + documentId
                        + ",\"sessionId\":" + documentId
                        + ",\"version\":" + documentVersion
                        + ",\"dir\":" + Json.quoteValue(snapshotDir.toString())
                        + ",\"edits\":[{\"startUtf16\":0,\"endUtf16\":" + curLen
                        + ",\"replacement\":" + Json.quoteValue(fullText) + "}]}";
                Map<String, Object> r = ch.call(cmd);
                if (!Json.asBool(r.get("ok"))) {
                    throw new IOException("CHANGE_DOCUMENT(reparse) failed: " + r.get("error"));
                }
                long newSnap = Json.asLong(r.get("snapshotId"));
                return new RuntimeSupport.SnapshotDescriptor(
                        documentId, 0, Json.asLong(r.get("version")), newSnap,
                        snapshotDir.resolve("snapshot-" + newSnap + ".bin"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, pool);
    }

    @Override public Object semanticClient() { return semanticClient; }

    @Override public boolean isAlive() {
        ControlChannel ch = channel;
        return ch != null && ch.isAlive();
    }

    @Override public void releaseDocument(long documentId) throws Exception {
        // documentserver 维护进程内 documentSession；协议无显式 CLOSE_DOCUMENT，
        // 释放语义由进程生命周期承担（SHUTDOWN）。此处保留为显式边界。
    }

    @Override public void close() throws Exception {
        ControlChannel ch = channel;
        if (ch != null) {
            try { ch.call(Json.cmd("SHUTDOWN")); } catch (Exception ignored) { }
            ch.close();
            channel = null;
        }
        pool.shutdownNow();
    }

    private ControlChannel requireChannel() throws IOException {
        ControlChannel ch = channel;
        if (ch == null) throw new IOException("runtime not started");
        return ch;
    }

    private static void require(boolean cond, String msg) throws IOException {
        if (!cond) throw new IOException(msg);
    }
}
