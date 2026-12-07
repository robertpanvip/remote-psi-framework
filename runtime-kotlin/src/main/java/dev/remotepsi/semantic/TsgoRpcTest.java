package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;
import dev.remotepsi.psi.SemanticRpcClient;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * tsgo 桥接端到端验收（跨进程）：
 *   Java 客户端  ->  Go tsgoserver  ->  tsc --lsp --stdio
 *
 * 验证：诊断准确性 / 跳转准确性 / 重命名准确性 / 补全候选正确性，并统计耗时。
 */
public final class TsgoRpcTest {
    private static final String SOURCE =
            "function add(a: number, b: number): number { return a + b; }\n" +
            "const sum = add(1, 2);\n" +
            "const wrong: string = add(1, 2);\n" +
            "unknownFunc(sum);\n" +
            "sum.\n";

    private static int pass = 0;
    private static int fail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) {
            pass++;
            System.out.println("  [PASS] " + msg);
        } else {
            fail++;
            System.out.println("  [FAIL] " + msg);
        }
    }

    private static double ms(long fromNanos) {
        return (System.nanoTime() - fromNanos) / 1_000_000.0;
    }

    private static String applyEdits(String src, SemanticRpcClient.TextEdit[] edits) {
        List<SemanticRpcClient.TextEdit> sorted = new ArrayList<>(Arrays.asList(edits));
        sorted.sort(Comparator.comparingInt(e -> -e.startUtf16));
        StringBuilder sb = new StringBuilder(src);
        for (SemanticRpcClient.TextEdit e : sorted) {
            sb.replace(e.startUtf16, e.endUtf16, e.replacement);
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("usage: TsgoRpcTest <tsgoserver> <tsc> <outDir> <rootUri>");
            System.exit(2);
        }
        String server = args[0], tsc = args[1], outDir = args[2], rootUri = args[3];
        String uri = rootUri + "/sample.ts";
        long documentId = 4001, snapshotId = 7001, version = 1;

        System.out.println("=== tsgo Remote PSI 端到端验收 ===");
        try (TcpRpcChannel channel = new TcpRpcChannel(server,
                "-tsc", tsc, "-out", outDir, "-root", rootUri)) {
            try (TcpSemanticRpcClient client = new TcpSemanticRpcClient(channel, documentId)) {
                long t = System.nanoTime();
                client.openTsgo(uri, SOURCE, snapshotId, version);
                double openMs = ms(t);
                System.out.printf("  [timing] openDocument = %.2f ms%n", openMs);

                String snapshotPath = client.snapshotPathTsgo(uri);
                try (SnapshotReader reader = SnapshotReader.open(Path.of(snapshotPath))) {
                    // ---- 诊断 ----
                    t = System.nanoTime();
                    client.prefetchDiagnostics(uri).get();
                    double diagPrefetchMs = ms(t);
                    t = System.nanoTime();
                    SemanticRpcClient.Diagnostic[] diags = client.diagnose(snapshotId, version, uri);
                    double diagCacheMs = ms(t);
                    check(diags.length == 3, "diagnostics count = 3 (got " + diags.length + ")");
                    boolean hasTypeMismatch = false, hasUnknownName = false, hasSyntaxError = false;
                    for (SemanticRpcClient.Diagnostic d : diags) {
                        if ("2322".equals(d.code)) hasTypeMismatch = true;
                        if ("2304".equals(d.code)) hasUnknownName = true;
                        if ("1003".equals(d.code)) hasSyntaxError = true;
                    }
                    check(hasTypeMismatch, "TS2322 type mismatch detected");
                    check(hasUnknownName, "TS2304 cannot find name detected");
                    check(hasSyntaxError, "TS1003 identifier expected detected");
                    System.out.printf("  [timing] diagnostics prefetch = %.2f ms, cache read = %.2f ms%n",
                            diagPrefetchMs, diagCacheMs);

                    // ---- 跳转 ----
                    SnapshotReader.NodeView callAdd = reader.findElementAt(73);
                    check(callAdd != null, "findElementAt(73) finds add call");
                    long callAddId = callAdd.nodeId();
                    t = System.nanoTime();
                    client.prefetchResolve(new long[]{callAddId}).get();
                    double resolvePrefetchMs = ms(t);
                    t = System.nanoTime();
                    Long defId = client.resolve(snapshotId, version, callAddId);
                    double resolveCacheMs = ms(t);
                    check(defId != null, "resolve(add call) returns target");
                    if (defId != null) {
                        SnapshotReader.NodeView def = reader.getNode(defId);
                        check(def != null, "resolve target exists in snapshot");
                        if (def != null) {
                            String defText = reader.textOf(def);
                            check(defText.equals("add"), "resolve target is add declaration (got " + defText + ")");
                        }
                    }
                    System.out.printf("  [timing] resolve prefetch = %.2f ms, cache read = %.2f ms%n",
                            resolvePrefetchMs, resolveCacheMs);

                    // ---- 重命名 ----
                    t = System.nanoTime();
                    TcpSemanticRpcClient.RenameEdits ren = client.renameAsync(callAddId, "plus").get();
                    double renameMs = ms(t);
                    check(!ren.isStale(snapshotId, version), "rename result not stale");
                    check(ren.edits.length == 3, "rename edits count = 3 (got " + ren.edits.length + ")");
                    String renamed = applyEdits(SOURCE, ren.edits);
                    check(renamed.contains("function plus(a: number, b: number): number"),
                            "rename declaration to plus");
                    check(renamed.contains("const sum = plus(1, 2);"), "rename call site to plus");
                    System.out.printf("  [timing] rename via tsgo = %.2f ms%n", renameMs);

                    // ---- 补全 ----
                    t = System.nanoTime();
                    client.prefetchCompletion(uri, 139).get();
                    double completionPrefetchMs = ms(t);
                    t = System.nanoTime();
                    SemanticRpcClient.CompletionItem[] completions =
                            client.complete(snapshotId, version, 139, uri);
                    double completionCacheMs = ms(t);
                    check(completions.length > 0, "completion candidates non-empty (got "
                            + completions.length + ")");
                    boolean hasToString = false, hasToFixed = false;
                    for (SemanticRpcClient.CompletionItem c : completions) {
                        if ("toString".equals(c.label)) hasToString = true;
                        if ("toFixed".equals(c.label)) hasToFixed = true;
                    }
                    check(hasToString, "completion contains toString");
                    check(hasToFixed, "completion contains toFixed");
                    System.out.printf("  [timing] completion prefetch = %.2f ms, cache read = %.2f ms%n",
                            completionPrefetchMs, completionCacheMs);

                    // ---- Step7：expectedVersion 事前拒绝（过期请求不触发 LSP）----
                    System.out.println("-- Step7 版本校验（expectedVersion 事前拒绝）--");
                    long staleVersion = version + 999;
                    Map<String, Object> staleDiag = channel.call(Json.cmd("DIAGNOSE",
                            "uri", uri, "expectedVersion", java.lang.Long.toUnsignedString(staleVersion)));
                    check(!Json.asBool(staleDiag.get("ok"))
                                    && String.valueOf(staleDiag.get("error")).contains("stale request"),
                            "过期 DIAGNOSE 被服务端事前拒绝 (error=" + staleDiag.get("error") + ")");
                    Map<String, Object> staleComplete = channel.call(Json.cmd("COMPLETE",
                            "uri", uri, "offsetUtf16", 139,
                            "expectedVersion", java.lang.Long.toUnsignedString(staleVersion)));
                    check(!Json.asBool(staleComplete.get("ok"))
                                    && String.valueOf(staleComplete.get("error")).contains("stale request"),
                            "过期 COMPLETE 被服务端事前拒绝");
                    Map<String, Object> freshDiag = channel.call(Json.cmd("DIAGNOSE",
                            "uri", uri, "expectedVersion", java.lang.Long.toUnsignedString(version)));
                    check(Json.asBool(freshDiag.get("ok")), "匹配版本 DIAGNOSE 正常放行");

                    // 客户端侧：切换版本后 prefetch 命中过期拒绝，计入丢弃且不污染缓存。
                    long staleBefore = client.staleDiscardedCount();
                    client.switchSnapshot(snapshotId, staleVersion);
                    client.prefetchDiagnostics(uri).get();
                    check(client.staleDiscardedCount() > staleBefore,
                            "客户端将过期拒绝计入 staleDiscarded（不污染缓存）");
                    SemanticRpcClient.Diagnostic[] staleCache = client.diagnose(snapshotId, staleVersion, uri);
                    check(staleCache.length == 0, "过期版本诊断缓存为空（未写入污染数据）");
                    client.switchSnapshot(snapshotId, version); // 复原，避免影响后续断言
                }
            }
        }

        System.out.println("结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
