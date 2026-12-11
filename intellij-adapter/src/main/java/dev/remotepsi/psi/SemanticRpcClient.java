package dev.remotepsi.psi;

/**
 * 复杂语义能力的 RPC 抽象。
 *
 * <p>设计约束（来自架构）：
 * <ul>
 *   <li>PSI 基础 getter（getText/getTextRange/getParent/...）<b>绝不</b>调用本接口。</li>
 *   <li>只有 Resolve / References / Rename 等复杂操作经此接口。</li>
 *   <li>实现方必须异步执行，禁止在 EDT / Read Action 中同步阻塞。</li>
 *   <li>所有结果携带 snapshotId + documentVersion，调用方需丢弃过期结果。</li>
 * </ul>
 *
 * <p>本接口在 Phase 3 只定义契约；Phase 7 接入真实控制通道实现。
 * 第一版默认实现 {@link #NOOP} 返回空结果，保证 PSI 结构可用且零阻塞。
 */
public interface SemanticRpcClient {
    /** 解析引用目标，返回 nodeId 位模式；无目标返回 null。不得在 EDT 调用。 */
    Long resolve(long snapshotId, long documentVersion, long nodeId);

    /** 返回引用该符号的 nodeId 位模式数组；第一版为空。 */
    long[] findUsages(long snapshotId, long documentVersion, long nodeId);

    /** 返回重命名产生的 TextEdit；第一版为空（走 Document 修改）。 */
    TextEdit[] rename(long snapshotId, long documentVersion, long nodeId, String newName);

    /**
     * 后台预取诊断。结果按 (snapshotId, version) 缓存，过期丢弃。
     * 默认实现立即完成，保证 NOOP 零阻塞。
     */
    default java.util.concurrent.CompletableFuture<Void> prefetchDiagnostics(String uri) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /** 只读缓存，零 RPC、零阻塞；没有可用缓存返回空数组。 */
    default Diagnostic[] diagnose(long snapshotId, long version, String uri) {
        return new Diagnostic[0];
    }

    /** 后台预取某个偏移的补全候选。默认实现立即完成。 */
    default java.util.concurrent.CompletableFuture<Void> prefetchCompletion(String uri, int offsetUtf16) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /** 只读缓存，零 RPC、零阻塞；没有可用缓存返回空数组。 */
    default CompletionItem[] complete(long snapshotId, long version, int offsetUtf16, String uri) {
        return new CompletionItem[0];
    }

    /**
     * 语义高亮 token（区别于 {@code SyntaxHighlighter} 的词法着色）：
     * 由语义模型按符号角色给出区间。后台预取，本地只读缓存，零阻塞。
     */
    default java.util.concurrent.CompletableFuture<Void> prefetchSemanticTokens(String uri) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /** 只读语义高亮 token 缓存；无缓存返回空数组。 */
    default SemanticToken[] semanticTokens(long snapshotId, long version, String uri) {
        return new SemanticToken[0];
    }

    /**
     * 悬停 quickInfo：后台预取某个 UTF-16 偏移的 hover 文本。默认实现立即完成。
     * 与 complete/diagnose 同款——预取在后台线程，EDT 只读缓存。
     */
    default java.util.concurrent.CompletableFuture<Void> prefetchHover(String uri, int offsetUtf16) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /** 只读 hover 缓存，零 RPC、零阻塞；无缓存/版本不符返回 null（降级到静态壳）。 */
    default Hover hover(long snapshotId, long version, int offsetUtf16, String uri) {
        return null;
    }

    /**
     * 跨文件定义预取：后台查询某 UTF-16 偏移处符号的声明位置（含 std/GOROOT 外部符号）。
     * 与 hover 同款——预取在后台线程，EDT 只读缓存。默认实现立即完成（NOOP 零阻塞）。
     */
    default java.util.concurrent.CompletableFuture<Void> prefetchDefinition(String uri, int offsetUtf16) {
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }

    /** 只读跨文件定义缓存，零 RPC、零阻塞；无缓存/版本不符返回 null。 */
    default FileDefinition definition(long snapshotId, long version, int offsetUtf16, String uri) {
        return null;
    }

    /**
     * Phase 11：本地跨文档投影索引（零 RPC）。默认空，真实实现由
     * TcpSemanticRpcClient 后台预取后覆盖。消费方（引用解析/符号搜索）只读此表。
     */
    default dev.remotepsi.semantic.ProjectedIndex projectIndex() {
        return dev.remotepsi.semantic.ProjectedIndex.empty();
    }

    /** 诊断 DTO：偏移为 UTF-16 code unit。 */
    final class Diagnostic {
        public final int startUtf16;
        public final int endUtf16;
        public final int severity;
        public final String message;
        public final String code;
        public final String source;

        public Diagnostic(int startUtf16, int endUtf16, int severity,
                          String message, String code, String source) {
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.severity = severity;
            this.message = message;
            this.code = code;
            this.source = source;
        }
    }

    /** 补全候选 DTO。 */
    final class CompletionItem {
        public final String label;
        public final int kind;
        public final String detail;
        public final String sortText;

        public CompletionItem(String label, int kind, String detail, String sortText) {
            this.label = label;
            this.kind = kind;
            this.detail = detail;
            this.sortText = sortText;
        }
    }

    /** 语义高亮 token DTO。role: 1=function 2=parameter 3=variable（对齐 Go Role*）。 */
    final class SemanticToken {
        public final int startUtf16;
        public final int endUtf16;
        public final int role;
        public final String name;

        public SemanticToken(int startUtf16, int endUtf16, int role, String name) {
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.role = role;
            this.name = name;
        }
    }

    /** 悬停 quickInfo DTO：渲染后的纯文本 + UTF-16 区间。 */
    final class Hover {
        public final String contents;
        public final int startUtf16;
        public final int endUtf16;

        public Hover(String contents, int startUtf16, int endUtf16) {
            this.contents = contents;
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
        }
    }

    /**
     * 跨文件定义 DTO。uri 为目标声明文件的 file:// URI；line/col 为目标文件内 0 基行列
     * （外部文件如 GOROOT std 跳转用）；startUtf16/endUtf16 为同文档目标区间（当前文档内跳转用）。
     */
    final class FileDefinition {
        public final String uri;
        public final int line;
        public final int col;
        public final int startUtf16;
        public final int endUtf16;
        public final String name;

        public FileDefinition(String uri, int line, int col, int startUtf16, int endUtf16, String name) {
            this.uri = uri;
            this.line = line;
            this.col = col;
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.name = name;
        }

        /** 是否为当前文档之外的声明（std/GOROOT 等）——需打开文件并定位行列。 */
        public boolean isExternal() {
            return uri != null && (line > 0 || col > 0);
        }
    }

    /** 最小 TextEdit DTO，避免依赖平台类。 */
    final class TextEdit {
        public final int startUtf16;
        public final int endUtf16;
        public final String replacement;

        public TextEdit(int startUtf16, int endUtf16, String replacement) {
            this.startUtf16 = startUtf16;
            this.endUtf16 = endUtf16;
            this.replacement = replacement;
        }
    }

    /** 空实现：所有语义查询返回空，保证零阻塞零 RPC。 */
    SemanticRpcClient NOOP = new SemanticRpcClient() {
        @Override public Long resolve(long s, long v, long n) { return null; }
        @Override public long[] findUsages(long s, long v, long n) { return new long[0]; }
        @Override public TextEdit[] rename(long s, long v, long n, String name) { return new TextEdit[0]; }
    };
}
