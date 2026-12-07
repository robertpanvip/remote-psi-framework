package dev.remotepsi.runtime;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * Runtime SPI（整改 P1-5）：语言后端进程的抽象契约。
 *
 * <p>职责分层（必须区分，不能混为一谈）：
 * <ul>
 *   <li><b>Kotlin 内部 Runtime SPI</b>：本接口。IntelliJ Adapter 只依赖此接口，
 *       不知道 Go 子进程的启动方式、内部包结构或 tsgo 细节。</li>
 *   <li><b>跨进程 Binary Protocol</b>：Snapshot ABI v2（见 docs/03）。
 *       这是唯一的跨语言数据协议；Kotlin 接口定义<b>不是</b>跨语言协议。</li>
 * </ul>
 *
 * <p>语义能力：复用既有 {@code dev.remotepsi.psi.SemanticRpcClient} 契约
 * （resolve/findUsages/rename/diagnose/complete，异步 + (snapshotId, version) 校验），
 * 经 {@link #semanticClient()} 暴露，避免重复定义两套语义接口。
 *
 * <p>线程契约：所有方法禁止在 EDT / Read Action 中同步阻塞；
 * updateDocument / 语义操作返回 CompletableFuture，由调用方在后台线程消费。
 * 结果必须回带 documentVersion 与 snapshotId，供一致性状态机做过期丢弃。
 */
public interface RemoteRuntime extends AutoCloseable {

    /** 启动 Runtime 后端进程/连接。可重复调用（幂等）。 */
    void start() throws Exception;

    /**
     * 打开文档并发布初始 Snapshot。
     * 返回的 descriptor 携带 (documentId, documentVersion, snapshotId, path)，
     * 与 Snapshot Header 内容一致（调用方可交叉校验）。
     */
    RuntimeSupport.SnapshotDescriptor openDocument(long documentId, long treeId,
                                    String source, long documentVersion,
                                    Path snapshotDir) throws Exception;

    /**
     * 应用 TextEdit 并请求全量重解析。
     * 实现方必须异步执行；完成的 future 携带新 SnapshotDescriptor。
     * <b>必须回带请求时的 documentVersion</b>——过期结果由
     * {@code RemotePsiSession.onSnapshotReady} 丢弃，实现方不得自行吞掉。
     */
    CompletableFuture<RuntimeSupport.SnapshotDescriptor> updateDocument(long documentId, long documentVersion,
                                                         Iterable<RuntimeSupport.RemoteTextEdit> edits,
                                                         Path snapshotDir);

    /**
     * 全量重解析请求（无编辑语义）：以 fullText 为权威文本重建 Snapshot。
     * 实现方（如 Go documentserver）内部可把它转换为"替换全部 + 重解析"。
     * 与 {@link #updateDocument} 相同的异步与版本回传契约。
     */
    CompletableFuture<RuntimeSupport.SnapshotDescriptor> requestSnapshot(long documentId, long documentVersion,
                                                          String fullText, Path snapshotDir);

    /**
     * 语义查询客户端（resolve/complete/diagnose/...）。
     * 返回值允许为 {@code SemanticRpcClient.NOOP}（Runtime 不提供语义时）。
     * 类型用 Object 携带以避免 runtime 包反向依赖 psi 包——调用方按
     * {@code SemanticRpcClient} 转型；这是刻意的解耦边界。
     */
    Object semanticClient();

    /** 当前 Runtime 是否存活（后端进程/连接健康）。 */
    boolean isAlive();

    /** 关闭文档（Runtime 侧清理会话状态；不释放已发布 Snapshot——租约走 SnapshotLifecycle）。 */
    void releaseDocument(long documentId) throws Exception;

    @Override void close() throws Exception;
}
