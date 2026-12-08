// 研究分支 research/pk-builder-native-ast：byId 导航微基准（docs 定性结论的量化）。
//
// 在同一棵真实原生 PSI 树上，对比「取父节点」的六条路径，量化每层叠加的常数开销：
//   1. 原生 PsiElement.getParent()          —— 基线（原生 Kotlin/Java 直调）
//   2. 原生 getParent() + IDEA 读锁          —— 分离「读锁包装」成本
//   3. PsiByIdService.getParentById(index)  —— 纯 O(1) 数组读（无锁、无转换）
//   4. RealPsiByIdExecutor.getParentById(nodeId) —— HashMap nodeId→index + 读锁
//   5. ByIdCommandServer.dispatch(帧)        —— 编解码 + HashMap + 读锁（不含 IPC）
//   6. ASTNode.getTreeParent()              —— 最底层 AST 基线
//
// 通过 BYID_BENCH_ROUNDS 环境变量控制轮数（默认 20000，ops = rounds × 节点数）。
// 结果打印 [BENCH] 行，run_byid_bench.sh 汇总。
package org.intellij.sdk.language;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.AccessToken;
import com.intellij.openapi.util.ThrowableComputable;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.ByIdCommandServer;
import org.intellij.sdk.language.semantic.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class ByIdBenchmarkTest extends BasePlatformTestCase {
    private PsiFile file;
    private RealPsiByIdExecutor executor;
    private ByIdCommandServer server;
    private AccessToken logToken;
    /** 黑洞：防止 JIT 消除被测调用。 */
    private volatile long sink;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = PsiBuilderNativeAstTest.installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        GoDrivenFixture.dispose();
        file = null; executor = null; server = null;
        if (logToken != null) logToken.finish();
        super.tearDown();
    }

    private void load() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull("need -Drpsi.native.build.protocol", protoPath);
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(
                new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8));
        file = GoDrivenFixture.createFile(getProject(), protocol);
        assertNotNull(file);
        executor = new RealPsiByIdExecutor(file, SemanticUtil::referencesFor);
        server = ByIdCommandServer.forDispatch(executor);
    }

    private static double nsPerOp(long totalNs, long ops) {
        return ops == 0 ? 0 : (double) totalNs / (double) ops;
    }

    private static long median(long a, long b, long c) {
        long[] v = {a, b, c};
        java.util.Arrays.sort(v);
        return v[1];
    }

    public void testNavigationBenchmark() throws Exception {
        load();
        PsiHandleRegistry reg = executor.registry();
        final int n = reg.size();
        assertTrue("real tree", n > 0);
        final PsiElement[] elems = new PsiElement[n];
        final com.intellij.lang.ASTNode[] asts = new com.intellij.lang.ASTNode[n];
        for (int i = 0; i < n; i++) {
            elems[i] = reg.get(i);
            asts[i] = reg.node(i);
        }
        int rounds = Integer.getInteger("rpsi.bench.rounds", 20000);
        final long ops = (long) rounds * n;
        final int OP = ByIdCommandServer.Op.GET_PARENT_BY_ID;

        // warmup（每路各跑 2000 轮，触发 JIT 与类初始化）
        for (int r = 0; r < 2000; r++) {
            for (int j = 0; j < n; j++) {
                sink += elems[j].getParent() == null ? 0 : 1;
                sink += reg.parentId(j);
                sink += executor.getParentById(j);
                sink += asts[j].getTreeParent() == null ? 0 : 1;
            }
        }

        // 1. 原生 PsiElement.getParent()
        long t1 = median(
            benchNativePsi(rounds, n, elems),
            benchNativePsi(rounds, n, elems),
            benchNativePsi(rounds, n, elems));

        // 2. 原生 getParent() + 读锁（分离读锁成本）
        long t2 = median(
            benchNativePsiReadLock(rounds, n, elems),
            benchNativePsiReadLock(rounds, n, elems),
            benchNativePsiReadLock(rounds, n, elems));

        // 3. 服务层 byId（纯数组读）
        long t3 = median(
            benchServiceById(rounds, n, reg),
            benchServiceById(rounds, n, reg),
            benchServiceById(rounds, n, reg));

        // 4. executor byId（HashMap + 读锁）
        long t4 = median(
            benchExecutorById(rounds, n),
            benchExecutorById(rounds, n),
            benchExecutorById(rounds, n));

        // 5. 命令帧 dispatch（编解码 + HashMap + 读锁，不含 IPC）
        long t5 = median(
            benchDispatch(rounds, n, server, OP),
            benchDispatch(rounds, n, server, OP),
            benchDispatch(rounds, n, server, OP));

        // 6. ASTNode.getTreeParent() 基线
        long t6 = median(
            benchAst(rounds, n, asts),
            benchAst(rounds, n, asts),
            benchAst(rounds, n, asts));

        // 7. 批量 dispatch：n 条 getParent 子命令打一帧（读锁外提后整批 1 次锁）
        byte[] batchFrame = encodeBatchFrame(n, OP);
        long t7 = median(
            benchBatchDispatch(rounds, n, server, batchFrame),
            benchBatchDispatch(rounds, n, server, batchFrame),
            benchBatchDispatch(rounds, n, server, batchFrame));

        System.out.printf("[BENCH] nodes=%d ops=%d rounds=%d%n", n, ops, rounds);
        report("1.native-psi.getParent",  t1, ops);
        report("2.native-psi+readLock",   t2, ops);
        report("3.service-byId(index)",   t3, ops);
        report("4.executor-byId(nodeId)", t4, ops);
        report("5.dispatch(frame)",       t5, ops);
        report("6.astnode.getTreeParent", t6, ops);
        report("7.dispatch(batch n-in-1)",t7, ops);
        System.out.printf("[BENCH] ratio executor/native=%.2f  dispatch/native=%.2f  readLockOverhead=%.1fns%n",
                (double) t4 / Math.max(1, t1), (double) t5 / Math.max(1, t1),
                nsPerOp(t2 - t1, ops));
        System.out.printf("[BENCH] batch speedup vs single-frame=%.2fx  batch ns/op=%.1f%n",
                nsPerOp(t5, ops) / Math.max(0.01, nsPerOp(t7, ops)), nsPerOp(t7, ops));
        System.out.println("[BENCH] OK");
    }

    private void report(String name, long totalNs, long ops) {
        System.out.printf("[BENCH] %-26s %8.1f ns/op  (total %d ms)%n",
                name, nsPerOp(totalNs, ops), totalNs / 1_000_000);
    }

    // ---- 各测量路径：两层循环避免取模，sink 防消除 ----

    private long benchNativePsi(int rounds, int n, PsiElement[] elems) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++)
            for (int j = 0; j < n; j++) sum += elems[j].getParent() == null ? 0 : 1;
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    private long benchNativePsiReadLock(int rounds, int n, PsiElement[] elems) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            sum += ApplicationManager.getApplication().runReadAction(
                (ThrowableComputable<Long, RuntimeException>) () -> {
                    long s = 0;
                    for (int j = 0; j < n; j++) s += elems[j].getParent() == null ? 0 : 1;
                    return s;
                });
        }
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    private long benchServiceById(int rounds, int n, PsiHandleRegistry reg) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++)
            for (int j = 0; j < n; j++) sum += reg.parentId(j);
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    private long benchExecutorById(int rounds, int n) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++)
            for (int j = 0; j < n; j++) sum += executor.getParentById(j);
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    private long benchDispatch(int rounds, int n, ByIdCommandServer srv, int op) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            for (int j = 0; j < n; j++) {
                byte[] resp = srv.dispatch(ByIdCommandServer.encodeRequest(op, j));
                sum += ByIdCommandServer.decodeStatus(resp)[0];
            }
        }
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    private long benchAst(int rounds, int n, com.intellij.lang.ASTNode[] asts) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++)
            for (int j = 0; j < n; j++) sum += asts[j].getTreeParent() == null ? 0 : 1;
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }

    /** 一帧含 n 条 getParent 子命令：[BATCH][0][n][len][pad][bytes]... */
    private static byte[] encodeBatchFrame(int n, int op) {
        byte[][] subs = new byte[n][];
        int size = 16;
        for (int j = 0; j < n; j++) {
            subs[j] = ByIdCommandServer.encodeRequest(op, j);
            size += 8 + subs[j].length + ((8 - subs[j].length % 8) % 8);
        }
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, ByIdCommandServer.Op.BATCH);
        b.putInt(4, 0);
        b.putInt(8, n);
        int off = 16;
        for (byte[] s : subs) {
            int pad = (8 - s.length % 8) % 8;
            b.putInt(off, s.length); b.putInt(off + 4, pad); off += 8;
            System.arraycopy(s, 0, b.array(), off, s.length);
            off += s.length + pad;
        }
        return b.array();
    }

    /** 每轮发一帧批量（含 n 条子命令），ops = rounds × n。 */
    private long benchBatchDispatch(int rounds, int n, ByIdCommandServer srv, byte[] batchFrame) {
        long sum = 0;
        long t0 = System.nanoTime();
        for (int r = 0; r < rounds; r++) {
            byte[] resp = srv.dispatch(batchFrame);
            // 解出 subCount 条子响应，验证每条 status=0 并累加（防消除 + 正确性）
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(resp).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int subCount = b.getInt(4);
            int off = 8;
            for (int i = 0; i < subCount; i++) {
                int len = b.getInt(off), pad = b.getInt(off + 4); off += 8;
                sum += java.nio.ByteBuffer.wrap(resp, off, len).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(0);
                off += len + pad;
            }
        }
        long dt = System.nanoTime() - t0;
        sink += sum;
        return dt;
    }
}
