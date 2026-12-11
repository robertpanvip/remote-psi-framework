package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;
import dev.remotepsi.psi.SemanticRpcClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步语义 RPC 客户端（Phase 7）。
 *
 * <p>架构约束落实：
 * <ul>
 *   <li>真实网络 I/O 在后台线程池执行，resolve() 只查本地缓存立即返回——绝不阻塞 EDT/Read Action。</li>
 *   <li>后台预取 {@link #prefetchResolve(long[])} 的结果按 (snapshotId, version) 缓存；
 *       结果携带的版本与当前不一致时丢弃（过期结果不污染）。</li>
 *   <li>rename/findUsages 走异步调用，返回 CompletableFuture，由调用方在合适线程消费。</li>
 * </ul>
 */
public final class TcpSemanticRpcClient implements SemanticRpcClient, AutoCloseable {
    private final TcpRpcChannel channel;
    private final long documentId;
    private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "remote-psi-rpc");
        t.setDaemon(true);
        return t;
    });

    // 当前 Snapshot 版本（由 Java 侧在切换 Snapshot 时更新）
    private volatile long snapshotId;
    private volatile long version;
    // tsgo 桥接的文档 URI；null 时退化为 toy 语义通道行为
    private volatile String uri;

    // resolve 缓存：nodeId(位模式) -> 目标 nodeId；仅缓存与当前版本一致的结果
    private final ConcurrentHashMap<Long, Long> resolveCache = new ConcurrentHashMap<>();
    private final AtomicLong staleDiscarded = new AtomicLong();
    // 诊断缓存：uri -> (snapshotId, version, diagnostics)
    private final ConcurrentHashMap<String, DiagnosticsCacheEntry> diagnosticsCache = new ConcurrentHashMap<>();
    // 补全缓存：uri -> offset -> items（只缓存当前 snapshot/version 的结果）
    private final ConcurrentHashMap<String, ConcurrentHashMap<Integer, CompletionItem[]>> completionCache =
            new ConcurrentHashMap<>();
    // 语义高亮 token 缓存：uri -> (snapshotId, version, tokens)，换代整体作废。
    private final ConcurrentHashMap<String, SemanticTokensCacheEntry> semanticTokensCache = new ConcurrentHashMap<>();
    // hover quickInfo 缓存：uri -> offsetUtf16 -> (snapshotId, version, hover)，换代整体作废。
    private final ConcurrentHashMap<String, ConcurrentHashMap<Integer, HoverCacheEntry>> hoverCache =
            new ConcurrentHashMap<>();
    // 跨文件定义缓存：uri -> offsetUtf16 -> (snapshotId, version, definition)，换代整体作废。
    // 供 GotoDeclarationHandler 只读查询 std/GOROOT 外部符号跳转目标（零 RPC、零 EDT 阻塞）。
    private final ConcurrentHashMap<String, ConcurrentHashMap<Integer, DefinitionCacheEntry>> definitionCache =
            new ConcurrentHashMap<>();
    // Phase 7 同步 rename/findUsages 的预取缓存：异步结果落到本地，同步接口只读缓存（零 RPC、零阻塞）。
    private volatile RenameEdits cachedRenameEdits = null;
    private volatile long[] cachedUsages = new long[0];
    // Phase 11 跨文档投影索引：一次性从 Go 拉快照，本地零 RPC 查询；换代整体作废。
    private volatile ProjectedIndex projectedIndex = ProjectedIndex.empty();
    private final AtomicLong projectGeneration = new AtomicLong(0);

    private static final class SemanticTokensCacheEntry {
        final long snapshotId;
        final long version;
        final SemanticToken[] tokens;
        SemanticTokensCacheEntry(long s, long v, SemanticToken[] t) {
            this.snapshotId = s; this.version = v; this.tokens = t;
        }
    }

    private static final class DiagnosticsCacheEntry {
        final long snapshotId;
        final long version;
        final Diagnostic[] diagnostics;
        DiagnosticsCacheEntry(long s, long v, Diagnostic[] d) {
            this.snapshotId = s; this.version = v; this.diagnostics = d;
        }
    }

    private static final class HoverCacheEntry {
        final long snapshotId;
        final long version;
        final Hover hover;
        HoverCacheEntry(long s, long v, Hover h) {
            this.snapshotId = s; this.version = v; this.hover = h;
        }
    }

    private static final class DefinitionCacheEntry {
        final long snapshotId;
        final long version;
        final SemanticRpcClient.FileDefinition definition;
        DefinitionCacheEntry(long s, long v, SemanticRpcClient.FileDefinition d) {
            this.snapshotId = s; this.version = v; this.definition = d;
        }
    }

    public TcpSemanticRpcClient(TcpRpcChannel channel, long documentId) {
        this.channel = channel;
        this.documentId = documentId;
    }

    /** 打开文档并建立符号表。 */
    public void open(String source, long snapshotId, long version) throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("OPEN",
                "documentId", documentId, "source", source,
                "snapshotId", snapshotId, "version", version));
        if (!Json.asBool(r.get("ok"))) throw new IOException("OPEN failed: " + r.get("error"));
        this.snapshotId = snapshotId;
        this.version = version;
        invalidateSemanticCaches();
        invalidateProjection(); // 换代：旧投影作废，允许重新预取
    }

    /** 一次性清空全部随 Snapshot 换代失效的语义缓存。 */
    private void invalidateSemanticCaches() {
        resolveCache.clear();
        diagnosticsCache.clear();
        completionCache.clear();
        semanticTokensCache.clear();
        hoverCache.clear();
        definitionCache.clear();
        cachedRenameEdits = null;
        cachedUsages = new long[0];
    }

    /** 打开一个 tsgo 桥接文档（uri + Snapshot + LSP didOpen）。 */
    public void openTsgo(String uri, String source, long snapshotId, long version) throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("OPEN_DOCUMENT",
                "uri", uri, "text", source,
                "documentId", documentId,
                "snapshotId", java.lang.Long.toUnsignedString(snapshotId),
                "version", version));
        if (!Json.asBool(r.get("ok"))) throw new IOException("OPEN_DOCUMENT failed: " + r.get("error"));
        this.uri = uri;
        this.snapshotId = snapshotId;
        this.version = version;
        invalidateSemanticCaches();
        invalidateProjection(); // 换代：旧投影作废
    }

    /**
     * 打开一个 GX 文档（languageId=6，gox-core 统一语义）。
     *
     * <p>协议与 {@link #openTsgo} 相同（OPEN_DOCUMENT），额外携带 importPath 用于
     * gxserver 区分同名包（a/util 与 b/util）——跨文件/跨包语义由同一个 gxserver
     * 进程内的 gxcore.Workspace 拼接，因此多个 GX 文档共享同一 channel。
     */
    public void openGx(String uri, String source, long snapshotId, long version, String importPath) throws IOException {
        String req = (importPath != null && !importPath.isEmpty())
                ? Json.cmd("OPEN_DOCUMENT",
                    "uri", uri, "text", source,
                    "documentId", documentId,
                    "snapshotId", java.lang.Long.toUnsignedString(snapshotId),
                    "version", version, "importPath", importPath)
                : Json.cmd("OPEN_DOCUMENT",
                    "uri", uri, "text", source,
                    "documentId", documentId,
                    "snapshotId", java.lang.Long.toUnsignedString(snapshotId),
                    "version", version);
        Map<String, Object> r = channel.call(req);
        if (!Json.asBool(r.get("ok"))) throw new IOException("OPEN_DOCUMENT(gx) failed: " + r.get("error"));
        this.uri = uri;
        this.snapshotId = snapshotId;
        this.version = version;
        invalidateSemanticCaches();
        invalidateProjection();
    }

    /** 当前 tsgo 桥接文档 URI（未设置返回 null）。 */
    public String tsgoUri() { return uri; }

    /** 当前 tsgo 桥接文档对应的 Snapshot 文件路径。 */
    public String snapshotPathTsgo(String uri) throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("SNAPSHOT_PATH", "uri", uri));
        if (!Json.asBool(r.get("ok"))) throw new IOException("SNAPSHOT_PATH: " + r.get("error"));
        return String.valueOf(r.get("snapshotPath"));
    }

    /** 切换到新 Snapshot：更新版本并使旧缓存失效。 */
    public void switchSnapshot(long snapshotId, long version) {
        this.snapshotId = snapshotId;
        this.version = version;
        invalidateSemanticCaches();
        invalidateProjection(); // 换代：旧投影作废
    }

    /**
     * 作废投影：清空本地表并重置 generation 水位。
     * 必须同时重置 projectGeneration，否则同一 Go generation 的重新预取会被
     * "gen <= 水位" 误判为未前进——实测发现并修复的真实 bug。
     */
    private void invalidateProjection() {
        projectedIndex = ProjectedIndex.empty();
        projectGeneration.set(0);
    }

    public long staleDiscardedCount() { return staleDiscarded.get(); }
    public int cachedResolveCount() { return resolveCache.size(); }

    // ------- Phase 11：跨文档投影索引（Go 算 + Java 存 + 本地零 RPC）-------

    /**
     * 后台预取跨文档投影索引。立即返回，不阻塞 EDT。
     * 结果仅在 generation 前进时替换，旧投影整体作废。
     */
    public CompletableFuture<Integer> prefetchProjectIndex() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> r = channel.call(Json.cmd("PROJECT_SNAPSHOT"));
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("PROJECT_SNAPSHOT: " + r.get("error"));
                ProjectedIndex fresh = ProjectedIndex.fromResponse(r);
                long gen = fresh.generation();
                if (gen <= projectGeneration.get()) return 0; // 未前进，丢弃
                projectGeneration.set(gen);
                projectedIndex = fresh;
                return fresh.size();
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    /** 本地只读投影索引；未预取/已作废时为空。零 RPC、零阻塞。 */
    public ProjectedIndex projectIndex() { return projectedIndex; }

    public long projectGeneration() { return projectGeneration.get(); }

    /** 让引用解析优先走本地投影（跨文档能力），未命中回退旧的单文档缓存。 */
    public Long resolveWithProject(long curSnap, long curVer, long documentId, long nodeId) {
        if (curSnap != this.snapshotId || curVer != this.version) return null;
        ProjectedIndex pi = projectedIndex;
        ProjectedIndex.Entry target = pi.resolve(documentId, nodeId);
        if (target != null) return target.nodeId;
        return resolve(curSnap, curVer, nodeId); // 回退单文档缓存
    }

    /**
     * Step7：Go 侧对携带 expectedVersion 且已过期的请求返回 ok=false + "stale request: ..."。
     * 这类响应视为正常的过期丢弃（不计入故障）；其它 ok=false 仍是真实错误，由调用方抛出。
     */
    private static boolean staleRejected(Map<String, Object> r) {
        if (Json.asBool(r.get("ok"))) return false;
        Object err = r.get("error");
        return err != null && String.valueOf(err).contains("stale request");
    }

    /** 符号描述（供测试枚举 nodeId/定位引用与定义）。 */
    public static final class Symbol {
        public final long nodeId;
        public final String name;
        public final int kind; // 1=定义, 2=引用
        Symbol(long nodeId, String name, int kind) {
            this.nodeId = nodeId; this.name = name; this.kind = kind;
        }
    }

    /** 同步获取符号表（测试/诊断用，非 PSI getter 路径）。 */
    public java.util.List<Symbol> symbols() throws IOException {
        Map<String, Object> r = channel.call(Json.cmd("SYMBOLS", "documentId", documentId));
        if (!Json.asBool(r.get("ok"))) throw new IOException("SYMBOLS: " + r.get("error"));
        java.util.List<Symbol> out = new ArrayList<>();
        for (Object o : Json.asArray(r.get("symbols"))) {
            Map<String, Object> sm = Json.asObject(o);
            out.add(new Symbol(Json.asLong(sm.get("nodeId")),
                    String.valueOf(sm.get("name")), (int) Json.asLong(sm.get("kind"))));
        }
        return out;
    }

    /**
     * 后台预取一批引用的 resolve 结果。立即返回，不阻塞。
     * 结果版本与调用时 snapshot 不一致 -> 丢弃并计数。
     */
    public CompletableFuture<Integer> prefetchResolve(long[] nodeIds) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        final String uri = this.uri;
        return CompletableFuture.supplyAsync(() -> {
            if (uri != null) {
                // tsgo 桥接：单次 RESOLVE（真实语义由 tsc/tsgo 提供）
                int stored = 0;
                for (long nodeId : nodeIds) {
                    try {
                        Map<String, Object> r = channel.call(Json.cmd("RESOLVE",
                                "uri", uri,
                                "nodeId", java.lang.Long.toUnsignedString(nodeId),
                                // Step7：携带调用时刻的版本，Go 侧事前拒绝过期请求（不触发 LSP）。
                                "expectedVersion", java.lang.Long.toUnsignedString(expectedVer)));
                        if (staleRejected(r)) { staleDiscarded.incrementAndGet(); continue; }
                        if (!Json.asBool(r.get("ok"))) throw new RuntimeException("RESOLVE: " + r.get("error"));
                        if (Json.asLong(r.get("snapshotId")) != expectedSnap
                                || Json.asLong(r.get("version")) != expectedVer) {
                            staleDiscarded.incrementAndGet();
                            continue;
                        }
                        long target = Json.asLong(r.get("targetNodeId"));
                        if (target != 0) { resolveCache.put(nodeId, target); stored++; }
                    } catch (IOException e) { throw new RuntimeException(e); }
                }
                return stored;
            }
            StringBuilder b = new StringBuilder("{");
            b.append("\"op\":\"BATCH_RESOLVE\"").append(",\"documentId\":").append(documentId);
            b.append(",\"nodeIds\":[");
            for (int i = 0; i < nodeIds.length; i++) {
                if (i > 0) b.append(',');
                b.append(java.lang.Long.toUnsignedString(nodeIds[i]));
            }
            b.append("]}");
            Map<String, Object> r;
            try { r = channel.call(b.toString()); }
            catch (IOException e) { throw new RuntimeException(e); }
            if (!Json.asBool(r.get("ok"))) throw new RuntimeException("BATCH_RESOLVE: " + r.get("error"));
            long respSnap = Json.asLong(r.get("snapshotId"));
            long respVer = Json.asLong(r.get("version"));
            // 过期结果丢弃
            if (respSnap != expectedSnap || respVer != expectedVer) {
                staleDiscarded.incrementAndGet();
                return 0;
            }
            List<Object> targets = Json.asArray(r.get("targets"));
            int stored = 0;
            for (int i = 0; i < nodeIds.length && i < targets.size(); i++) {
                long target = Json.asLong(targets.get(i));
                if (target != 0) { resolveCache.put(nodeIds[i], target); stored++; }
            }
            return stored;
        }, pool);
    }

    /** 同步 resolve 接口：只查缓存，立即返回，零 RPC 零阻塞。 */
    @Override
    public Long resolve(long snapshotId, long documentVersion, long nodeId) {
        // 过期校验：请求的 snapshot 与当前不一致 -> 视为无结果
        if (snapshotId != this.snapshotId || documentVersion != this.version) return null;
        return resolveCache.get(nodeId);
    }

    /** 异步 FindUsages（整改 A5：结果同时校验 snapshotId 与 documentVersion）。 */
    public CompletableFuture<long[]> findUsagesAsync(long nodeId) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> r = channel.call(Json.cmd("FIND_USAGES",
                        "documentId", documentId, "nodeId", java.lang.Long.toUnsignedString(nodeId)));
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("FIND_USAGES: " + r.get("error"));
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return new long[0];
                }
                List<Object> usages = Json.asArray(r.get("usages"));
                long[] out = new long[usages.size()];
                for (int i = 0; i < usages.size(); i++) out[i] = Json.asLong(usages.get(i));
                return out;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    /** 异步 Rename：返回 Go 生成的 TextEdit[]（由调用方在 WriteCommand 中应用）。 */
    public CompletableFuture<RenameEdits> renameAsync(long nodeId, String newName) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        final String uri = this.uri;
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> r;
                if (uri != null) {
                    r = channel.call(Json.cmd("RENAME",
                            "uri", uri,
                            "nodeId", java.lang.Long.toUnsignedString(nodeId),
                            "newName", newName,
                            "expectedVersion", java.lang.Long.toUnsignedString(expectedVer)));
                } else {
                    r = channel.call(Json.cmd("RENAME",
                            "documentId", documentId,
                            "nodeId", java.lang.Long.toUnsignedString(nodeId), "newName", newName));
                }
                if (staleRejected(r)) {
                    // 过期 rename 请求：返回带版本标记的空白结果，调用方 isStale 会判定为过期。
                    return new RenameEdits(expectedSnap, expectedVer, new TextEdit[0]);
                }
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("RENAME: " + r.get("error"));
                long respSnap = Json.asLong(r.get("snapshotId"));
                long respVer = Json.asLong(r.get("version"));
                List<TextEdit> edits = new ArrayList<>();
                for (Object o : Json.asArray(r.get("edits"))) {
                    Map<String, Object> em = Json.asObject(o);
                    edits.add(new TextEdit(
                            (int) Json.asLong(em.get("startUtf16")),
                            (int) Json.asLong(em.get("endUtf16")),
                            String.valueOf(em.get("replacement"))));
                }
                return new RenameEdits(respSnap, respVer, edits.toArray(new TextEdit[0]));
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    /** Rename 结果：携带版本信息，供调用方做过期校验。 */
    public static final class RenameEdits {
        public final long snapshotId;
        public final long version;
        public final TextEdit[] edits;
        RenameEdits(long snapshotId, long version, TextEdit[] edits) {
            this.snapshotId = snapshotId; this.version = version; this.edits = edits;
        }
        public boolean isStale(long curSnap, long curVer) {
            return snapshotId != curSnap || version != curVer;
        }
    }

    // ------- tsgo 诊断 / 补全（后台预取 + 本地缓存） -------

    @Override
    public CompletableFuture<Void> prefetchDiagnostics(String uri) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> r = channel.call(Json.cmd("DIAGNOSE", "uri", uri,
                        "expectedVersion", java.lang.Long.toUnsignedString(expectedVer)));
                if (staleRejected(r)) { staleDiscarded.incrementAndGet(); return null; }
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("DIAGNOSE: " + r.get("error"));
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return null;
                }
                List<Diagnostic> out = new ArrayList<>();
                for (Object o : Json.asArray(r.get("diagnostics"))) {
                    Map<String, Object> m = Json.asObject(o);
                    out.add(new Diagnostic(
                            (int) Json.asLong(m.get("startUtf16")),
                            (int) Json.asLong(m.get("endUtf16")),
                            (int) Json.asLong(m.get("severity")),
                            String.valueOf(m.get("message")),
                            m.get("code") == null ? "" : String.valueOf(m.get("code")),
                            m.get("source") == null ? "" : String.valueOf(m.get("source"))));
                }
                diagnosticsCache.put(uri, new DiagnosticsCacheEntry(
                        expectedSnap, expectedVer, out.toArray(new Diagnostic[0])));
                return null;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    @Override
    public Diagnostic[] diagnose(long snapshotId, long version, String uri) {
        DiagnosticsCacheEntry e = diagnosticsCache.get(uri);
        if (e == null || e.snapshotId != snapshotId || e.version != version) return new Diagnostic[0];
        return e.diagnostics;
    }

    @Override
    public CompletableFuture<Void> prefetchCompletion(String uri, int offsetUtf16) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        return CompletableFuture.supplyAsync(() -> {
            try {
                Map<String, Object> r = channel.call(Json.cmd("COMPLETE",
                        "uri", uri, "offsetUtf16", offsetUtf16,
                        "expectedVersion", java.lang.Long.toUnsignedString(expectedVer)));
                if (staleRejected(r)) { staleDiscarded.incrementAndGet(); return null; }
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("COMPLETE: " + r.get("error"));
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return null;
                }
                List<CompletionItem> out = new ArrayList<>();
                for (Object o : Json.asArray(r.get("completions"))) {
                    Map<String, Object> m = Json.asObject(o);
                    out.add(new CompletionItem(
                            String.valueOf(m.get("label")),
                            (int) Json.asLong(m.get("kind")),
                            m.get("detail") == null ? "" : String.valueOf(m.get("detail")),
                            m.get("sortText") == null ? "" : String.valueOf(m.get("sortText"))));
                }
                completionCache.computeIfAbsent(uri, k -> new ConcurrentHashMap<>())
                        .put(offsetUtf16, out.toArray(new CompletionItem[0]));
                return null;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    @Override
    public CompletionItem[] complete(long snapshotId, long version, int offsetUtf16, String uri) {
        if (snapshotId != this.snapshotId || version != this.version) return new CompletionItem[0];
        ConcurrentHashMap<Integer, CompletionItem[]> m = completionCache.get(uri);
        if (m == null) return new CompletionItem[0];
        CompletionItem[] items = m.get(offsetUtf16);
        return items == null ? new CompletionItem[0] : items;
    }

    // ------- 语义高亮 token（后台预取 + 本地缓存）-------

    /** 后台预取语义 token 到缓存；同步接口只读缓存，EDT 零阻塞。 */
    public CompletableFuture<Void> prefetchSemanticTokens() {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        final String uri = this.uri;
        return CompletableFuture.supplyAsync(() -> {
            try {
                String req;
                if (uri != null) {
                    req = Json.cmd("SEMANTIC_TOKENS", "uri", uri,
                            "expectedVersion", java.lang.Long.toUnsignedString(expectedVer));
                } else {
                    req = Json.cmd("SEMANTIC_TOKENS", "documentId", documentId);
                }
                Map<String, Object> r = channel.call(req);
                if (staleRejected(r)) { staleDiscarded.incrementAndGet(); return null; }
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("SEMANTIC_TOKENS: " + r.get("error"));
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return null;
                }
                String cacheKey = uri == null ? "doc:" + documentId : uri;
                java.util.List<SemanticToken> out = new ArrayList<>();
                for (Object o : Json.asArray(r.get("semanticTokens"))) {
                    Map<String, Object> m = Json.asObject(o);
                    out.add(new SemanticToken(
                            (int) Json.asLong(m.get("startUtf16")),
                            (int) Json.asLong(m.get("endUtf16")),
                            (int) Json.asLong(m.get("role")),
                            m.get("name") == null ? "" : String.valueOf(m.get("name"))));
                }
                semanticTokensCache.put(cacheKey, new SemanticTokensCacheEntry(
                        expectedSnap, expectedVer, out.toArray(new SemanticToken[0])));
                return null;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    @Override
    public CompletableFuture<Void> prefetchSemanticTokens(String uri) {
        return prefetchSemanticTokens();
    }

    @Override
    public SemanticToken[] semanticTokens(long snapshotId, long version, String uri) {
        if (snapshotId != this.snapshotId || version != this.version) return new SemanticToken[0];
        String cacheKey = uri == null ? "doc:" + documentId : uri;
        SemanticTokensCacheEntry e = semanticTokensCache.get(cacheKey);
        if (e == null || e.snapshotId != snapshotId || e.version != version) return new SemanticToken[0];
        return e.tokens;
    }

    // ------- hover quickInfo：后台预取 + 按 offset 缓存 + 版本丢弃 -------

    @Override
    public CompletableFuture<Void> prefetchHover(String uri, int offsetUtf16) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        final String cacheKey = uri == null ? "doc:" + documentId : uri;
        final String targetUri = uri != null ? uri : this.uri;
        return CompletableFuture.supplyAsync(() -> {
            try {
                String req = Json.cmd("HOVER",
                        "uri", targetUri,
                        "offsetUtf16", offsetUtf16,
                        "expectedVersion", java.lang.Long.toUnsignedString(expectedVer));
                Map<String, Object> r = channel.call(req);
                if (staleRejected(r)) { staleDiscarded.incrementAndGet(); return null; }
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("HOVER: " + r.get("error"));
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return null;
                }
                Object hv = r.get("hover");
                if (hv != null) {
                    Map<String, Object> m = Json.asObject(hv);
                    String contents = m.get("contents") == null ? "" : String.valueOf(m.get("contents"));
                    if (!contents.isEmpty()) {
                        int start = (int) Json.asLong(m.get("startUtf16"));
                        int end = (int) Json.asLong(m.get("endUtf16"));
                        hoverCache.computeIfAbsent(cacheKey, k -> new ConcurrentHashMap<>())
                                .put(offsetUtf16, new HoverCacheEntry(
                                        expectedSnap, expectedVer, new Hover(contents, start, end)));
                    }
                }
                return null;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    @Override
    public Hover hover(long snapshotId, long version, int offsetUtf16, String uri) {
        if (snapshotId != this.snapshotId || version != this.version) return null;
        String cacheKey = uri == null ? "doc:" + documentId : uri;
        ConcurrentHashMap<Integer, HoverCacheEntry> byOffset = hoverCache.get(cacheKey);
        HoverCacheEntry e = byOffset == null ? null : byOffset.get(offsetUtf16);
        // URI 兜底：编辑器单文件/VFS 未就绪时 element.virtualFile.url 可能为 null，
        // 查询落到 "doc:<id>"，而预取用的是完整 file:// uri → key 不匹配。
        // 本 client 只服务一个 documentId，按 offset 跨 key 找同版本结果即可。
        if (e == null || e.snapshotId != snapshotId || e.version != version) {
            for (ConcurrentHashMap<Integer, HoverCacheEntry> m : hoverCache.values()) {
                HoverCacheEntry alt = m.get(offsetUtf16);
                if (alt != null && alt.snapshotId == snapshotId && alt.version == version) {
                    return alt.hover;
                }
            }
            return null;
        }
        return e.hover;
    }

    // ------- 跨文件定义：后台预取 + 按 offset 缓存 + 版本丢弃 -------

    @Override
    public CompletableFuture<Void> prefetchDefinition(String uri, int offsetUtf16) {
        final long expectedSnap = this.snapshotId;
        final long expectedVer = this.version;
        final String cacheKey = uri == null ? "doc:" + documentId : uri;
        final String targetUri = uri != null ? uri : this.uri;
        return CompletableFuture.supplyAsync(() -> {
            try {
                // 与 HOVER 对称：发 offsetUtf16，gxserver 内部转字节坐标。
                String req = Json.cmd("DEFINITION_XFILE",
                        "uri", targetUri,
                        "offsetUtf16", offsetUtf16,
                        "expectedVersion", java.lang.Long.toUnsignedString(expectedVer));
                Map<String, Object> r = channel.call(req);
                if (staleRejected(r)) { staleDiscarded.incrementAndGet(); return null; }
                if (!Json.asBool(r.get("ok"))) {
                    // DEFINITION_XFILE 落空（非符号位置）不视为错误，仅跳过缓存。
                    return null;
                }
                if (Json.asLong(r.get("snapshotId")) != expectedSnap
                        || Json.asLong(r.get("version")) != expectedVer) {
                    staleDiscarded.incrementAndGet();
                    return null;
                }
                Object fdv = r.get("fileDefinition");
                if (fdv != null) {
                    Map<String, Object> m = Json.asObject(fdv);
                    String defUri = m.get("uri") == null ? "" : String.valueOf(m.get("uri"));
                    int line = asIntOrZero(m.get("line"));
                    int col = asIntOrZero(m.get("col"));
                    int start = asIntOrZero(m.get("startUtf16"));
                    int end = asIntOrZero(m.get("endUtf16"));
                    String name = m.get("name") == null ? "" : String.valueOf(m.get("name"));
                    if (!defUri.isEmpty()) {
                        definitionCache.computeIfAbsent(cacheKey, k -> new ConcurrentHashMap<>())
                                .put(offsetUtf16, new DefinitionCacheEntry(expectedSnap, expectedVer,
                                        new SemanticRpcClient.FileDefinition(defUri, line, col, start, end, name)));
                    }
                }
                return null;
            } catch (IOException e) { throw new RuntimeException(e); }
        }, pool);
    }

    @Override
    public SemanticRpcClient.FileDefinition definition(long snapshotId, long version, int offsetUtf16, String uri) {
        if (snapshotId != this.snapshotId || version != this.version) return null;
        String cacheKey = uri == null ? "doc:" + documentId : uri;
        ConcurrentHashMap<Integer, DefinitionCacheEntry> byOffset = definitionCache.get(cacheKey);
        DefinitionCacheEntry e = byOffset == null ? null : byOffset.get(offsetUtf16);
        // 与 hover 同款 URI 兜底：查询 key 与预取 key 不一致时按 offset 跨 key 找同版本结果。
        if (e == null || e.snapshotId != snapshotId || e.version != version) {
            for (ConcurrentHashMap<Integer, DefinitionCacheEntry> m : definitionCache.values()) {
                DefinitionCacheEntry alt = m.get(offsetUtf16);
                if (alt != null && alt.snapshotId == snapshotId && alt.version == version) {
                    return alt.definition;
                }
            }
            return null;
        }
        return e.definition;
    }

    private static int asIntOrZero(Object v) {
        if (v == null) return 0;
        if (v instanceof Number) return ((Number) v).intValue();
        try { return (int) Json.asLong(v); } catch (RuntimeException e) { return 0; }
    }

    // ------- 同步契约方法：只读预取缓存，零 RPC、零阻塞 -------

    /**
     * 把异步 rename 结果落到本地缓存，供同步 {@link #rename} 读取。
     * IDE 重命名处理器在 WriteCommandAction 中先调用本方法预取并等待，
     * 随后同步接口立即从缓存返回。
     */
    public CompletableFuture<RenameEdits> prefetchRename(long nodeId, String newName) {
        return renameAsync(nodeId, newName).thenApply(edits -> {
            cachedRenameEdits = edits;
            return edits;
        });
    }

    /** 把异步 findUsages 结果落到本地缓存，供同步 {@link #findUsages} 读取。 */
    public CompletableFuture<long[]> prefetchUsages(long nodeId) {
        return findUsagesAsync(nodeId).thenApply(usages -> {
            cachedUsages = usages;
            return usages;
        });
    }

    @Override public long[] findUsages(long s, long v, long n) {
        if (s != this.snapshotId || v != this.version) return new long[0];
        return cachedUsages;
    }

    @Override public TextEdit[] rename(long s, long v, long n, String name) {
        if (s != this.snapshotId || v != this.version) return new TextEdit[0];
        RenameEdits e = cachedRenameEdits;
        if (e == null || e.isStale(s, v)) return new TextEdit[0];
        return e.edits;
    }

    @Override public void close() {
        pool.shutdownNow();
        try { channel.close(); } catch (IOException ignored) {}
    }
}
