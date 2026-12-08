package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;
import dev.remotepsi.psi.SemanticRpcClient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Phase 7 语义 RPC 跨进程验证（独立进程）。
 *
 * <p>验证：
 * <ol>
 *   <li>RESOLVE / FIND_USAGES / RENAME 正确性（经真实 TCP）。</li>
 *   <li>过期结果丢弃：switchSnapshot 后旧版本 resolve 返回 null，rename 结果 isStale。</li>
 *   <li>异步非阻塞：prefetchResolve 立即返回；resolve() 只查缓存零阻塞。</li>
 *   <li>三组性能对照（含 P50/P95/P99）：逐节点 RPC / 批量 RPC / 本地缓存。</li>
 * </ol>
 *
 * 参数：arg0=semanticserver 路径
 */
public final class SemanticRpcTest {
    private static int pass = 0, fail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) { pass++; System.out.println("  [PASS] " + msg); }
        else { fail++; System.out.println("  [FAIL] " + msg); }
    }

    private static long findNodeId(List<TcpSemanticRpcClient.Symbol> syms, String name, int kind) {
        for (TcpSemanticRpcClient.Symbol s : syms) {
            if (s.name.equals(name) && s.kind == kind) return s.nodeId;
        }
        return 0;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: SemanticRpcTest <semanticserver>");
            System.exit(2);
        }
        String serverBin = args[0];

        System.out.println("=== Phase 7 语义 RPC 跨进程验证 ===");
        TcpRpcChannel channel = new TcpRpcChannel(serverBin);
        TcpSemanticRpcClient rpc = new TcpSemanticRpcClient(channel, 500);
        try {
            String src = "func add(a, b) { return a; }";
            rpc.open(src, 8300, 1);
            List<TcpSemanticRpcClient.Symbol> syms = rpc.symbols();
            // func add(a, b) { return a; } => add(函数定义)/a(参数)/b(参数)/a(引用) = 4 个符号
            check(syms.size() == 4, "符号表 4 个符号 (add/a/b/a): " + syms.size());

            long refA = findNodeId(syms, "a", 2);   // 引用
            long paramA = findNodeId(syms, "a", 1); // 定义
            long fnAdd = findNodeId(syms, "add", 1); // 函数定义
            check(refA != 0 && paramA != 0 && fnAdd != 0, "定位到引用/参数/函数符号");

            // --- 1. 异步预取 + resolve（同步只查缓存） ---
            long t0 = System.nanoTime();
            CompletableFuture<Integer> f = rpc.prefetchResolve(new long[]{refA});
            long submitMs = (System.nanoTime() - t0) / 1_000_000;
            check(submitMs < 50, "prefetchResolve 立即返回（非阻塞，" + submitMs + "ms）");
            // resolve() 在预取完成前返回 null，不阻塞
            Long before = rpc.resolve(8300, 1, refA);
            int stored = f.get(5, TimeUnit.SECONDS);
            check(stored == 1, "后台预取存储 1 条 resolve 结果");
            Long resolved = rpc.resolve(8300, 1, refA);
            check(resolved != null && resolved == paramA,
                    "resolve(refA)=paramA（同步查缓存，零 RPC）");

            // --- 2. FindUsages ---
            long[] usages = rpc.findUsagesAsync(paramA).get(5, TimeUnit.SECONDS);
            check(usages.length == 1 && usages[0] == refA, "findUsages(paramA) 返回 1 个引用");

            // --- 3. Rename：TextEdit 回写（Java 本地应用验证） ---
            TcpSemanticRpcClient.RenameEdits ren = rpc.renameAsync(paramA, "x").get(5, TimeUnit.SECONDS);
            check(ren.edits.length == 2, "rename(paramA) 生成 2 个 TextEdit（定义+引用）");
            String renamed = applyEdits(src, ren.edits); // ren.edits 是 SemanticRpcClient.TextEdit[]
            check(renamed.equals("func add(x, b) { return x; }"), "TextEdit 应用后正确: " + renamed);
            // isStale(curSnap, curVer)：以当前版本为基准判断结果是否过期
            check(!ren.isStale(8300, 1), "rename 结果相对当前版本未过期");

            // --- 3b. 同步 rename/findUsages（预取到缓存后只读，IDE 处理器路径） ---
            rpc.prefetchRename(paramA, "x").get(5, TimeUnit.SECONDS);
            SemanticRpcClient.TextEdit[] syncEdits = rpc.rename(8300, 1, paramA, "x");
            check(syncEdits.length == 2, "同步 rename() 从预取缓存返回 2 个 TextEdit");
            rpc.prefetchUsages(paramA).get(5, TimeUnit.SECONDS);
            long[] syncUsages = rpc.findUsages(8300, 1, paramA);
            check(syncUsages.length == 1 && syncUsages[0] == refA,
                    "同步 findUsages() 从预取缓存返回 1 个引用");

            // --- 3c. 语义高亮 token（后台预取 + 只读缓存） ---
            rpc.prefetchSemanticTokens().get(5, TimeUnit.SECONDS);
            SemanticRpcClient.SemanticToken[] tokens = rpc.semanticTokens(8300, 1, null);
            check(tokens.length == 4, "语义 token 4 个 (add/a/b/a): " + tokens.length);
            int fnRoles = 0, paramRoles = 0, varRoles = 0;
            for (SemanticRpcClient.SemanticToken tk : tokens) {
                if (tk.role == 1) fnRoles++;
                else if (tk.role == 2) paramRoles++;
                else if (tk.role == 3) varRoles++;
            }
            check(fnRoles == 1 && paramRoles == 2 && varRoles == 1,
                    "语义角色分布 function=1/parameter=2/variable=1");

            // --- 4. 过期结果丢弃 ---
            rpc.switchSnapshot(8301, 2); // 模拟切换到新 Snapshot
            Long staleResolve = rpc.resolve(8300, 1, refA); // 用旧版本请求
            check(staleResolve == null, "过期版本的 resolve 返回 null（丢弃）");
            check(ren.isStale(8301, 2), "切换后旧 rename 结果 isStale=true");
            check(rpc.cachedResolveCount() == 0, "切换 Snapshot 后缓存被清空");
            check(rpc.semanticTokens(8300, 1, null).length == 0,
                    "过期版本的语义 token 缓存被丢弃");
            check(rpc.rename(8300, 1, paramA, "x").length == 0,
                    "过期版本的同步 rename 返回空");

            // --- 5. 三组性能对照（含 P50/P95/P99） ---
            System.out.println("-- 性能对照（N=200 次 resolve）--");
            String bigSrc = buildLargeSource(200);
            rpc.open(bigSrc, 8400, 10);
            List<TcpSemanticRpcClient.Symbol> bigSyms = rpc.symbols();
            List<Long> refs = new ArrayList<>();
            for (TcpSemanticRpcClient.Symbol s : bigSyms) {
                if (s.kind == 2) refs.add(s.nodeId);
            }
            int n = Math.min(200, refs.size());
            long[] refArr = new long[n];
            for (int i = 0; i < n; i++) refArr[i] = refs.get(i);
            System.out.println("   引用数=" + refs.size() + ", 取 N=" + n);

            // (a) 逐节点 RPC：每个 resolve 一次 TCP 往返
            long[] perNode = new long[n];
            for (int i = 0; i < n; i++) {
                long s = System.nanoTime();
                Map<String, Object> r = channel.call(Json.cmd("RESOLVE",
                        "documentId", 500, "nodeId", java.lang.Long.toUnsignedString(refArr[i])));
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("RESOLVE failed");
                perNode[i] = (System.nanoTime() - s) / 1000; // 微秒
            }

            // (b) 批量 RPC：一次 BATCH_RESOLVE
            long batchUs;
            {
                StringBuilder b = new StringBuilder("{");
                b.append("\"op\":\"BATCH_RESOLVE\"").append(",\"documentId\":500").append(",\"nodeIds\":[");
                for (int i = 0; i < n; i++) {
                    if (i > 0) b.append(',');
                    b.append(java.lang.Long.toUnsignedString(refArr[i]));
                }
                b.append("]}");
                long s = System.nanoTime();
                Map<String, Object> r = channel.call(b.toString());
                if (!Json.asBool(r.get("ok"))) throw new RuntimeException("BATCH failed");
                batchUs = (System.nanoTime() - s) / 1000;
            }

            // (c) 本地缓存（预取一次后零网络）：resolve() 查表
            rpc.prefetchResolve(refArr).get(10, TimeUnit.SECONDS);
            long[] local = new long[n];
            for (int i = 0; i < n; i++) {
                long s = System.nanoTime();
                rpc.resolve(8400, 10, refArr[i]);
                local[i] = (System.nanoTime() - s) / 1000;
            }

            Stats per = new Stats(perNode);
            Stats batchPerNode = new Stats(batchUs / Math.max(1, n), n);
            Stats localStats = new Stats(local);
            System.out.println("    逐节点 RPC : " + per);
            System.out.println("    批量 RPC(均摊): " + batchPerNode);
            System.out.println("    本地缓存   : " + localStats);
            check(localStats.p50 < per.p50, "本地缓存 P50 显著低于逐节点 RPC");
            System.out.println("    说明: 纯共享内存无法计算语义(需Go)，本地缓存代表'预取后零网络'快速路径");

        } finally {
            rpc.close();
        }

        System.out.println("");
        System.out.println("结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }

    private static String buildLargeSource(int fnCount) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fnCount; i++) {
            sb.append("func fn").append(i).append("(a) { return a; }\n");
        }
        return sb.toString();
    }

    /** 应用 UTF-16 TextEdit（Java 原生 String）。 */
    private static String applyEdits(String src, SemanticRpcClient.TextEdit[] edits) {
        List<SemanticRpcClient.TextEdit> sorted = new ArrayList<>(Arrays.asList(edits));
        sorted.sort((a, b) -> Integer.compare(b.startUtf16, a.startUtf16));
        String out = src;
        for (SemanticRpcClient.TextEdit e : sorted) {
            out = out.substring(0, e.startUtf16) + e.replacement + out.substring(e.endUtf16);
        }
        return out;
    }

    private static final class Stats {
        final long p50, p95, p99;
        Stats(long[] xs) {
            long[] a = Arrays.copyOf(xs, xs.length);
            Arrays.sort(a);
            p50 = a[(int) (a.length * 0.50)];
            p95 = a[(int) Math.min(a.length - 1, (int) (a.length * 0.95))];
            p99 = a[(int) Math.min(a.length - 1, (int) (a.length * 0.99))];
        }
        Stats(long value, int count) { p50 = p95 = p99 = value; }
        @Override public String toString() {
            return String.format("P50=%dµs P95=%dµs P99=%dµs", p50, p95, p99);
        }
    }
}
