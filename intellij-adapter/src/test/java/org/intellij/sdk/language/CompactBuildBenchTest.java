package org.intellij.sdk.language;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.sun.management.ThreadMXBean;
import dev.remotepsi.nativeast.BuildProtocol;
import dev.remotepsi.nativeast.CompactBuildProtocol;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.nativeast.SnapshotTreeBuilder;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.reader.SnapshotReader;

import java.lang.management.ManagementFactory;
import java.nio.file.Paths;
import java.util.Arrays;

/**
 * 阶段 1 建树性能基准：紧凑协议 vs 旧对象化协议。
 *
 * 分三段量化（对应评审要求）：
 *   1. toCompact / toProtocol 转换耗时 + 线程级堆分配字节（ThreadMXBean）；
 *   2. 完整 buildFromSnapshot（PsiBuilder 建树）耗时；
 *   3. mismatchCount / 节点数 / token/event 数。
 *
 * 测量方法：充分预热 + 每轮交替 A/B 顺序 + 取中位数，消除 JIT 与顺序偏差。
 * 分配字节（getThreadAllocatedBytes）是最稳定可靠的指标；耗时在不同规模下可能有
 * ±抖动，以中位数为准。
 *
 * 大节点数场景可用 -Drpsi.bench.skipBuild=true 跳过完整建树，只量转换阶段。
 */
public class CompactBuildBenchTest extends BasePlatformTestCase {

    private static final ThreadMXBean BEAN = (ThreadMXBean) ManagementFactory.getThreadMXBean();
    private static final int WARMUP = 8;
    private static final int ROUNDS = 9;

    public void testBench() throws Exception {
        String snap = System.getProperty("rpsi.bench.snapshot");
        String label = System.getProperty("rpsi.bench.label", "unknown");
        boolean skipBuild = Boolean.getBoolean("rpsi.bench.skipBuild");
        assertNotNull("缺少 -Drpsi.bench.snapshot", snap);
        boolean allocOk = BEAN.isThreadAllocatedMemoryEnabled();
        long tid = Thread.currentThread().getId();

        // 充分预热：JIT 编译 + elementType 池初始化，交替顺序。
        try (SnapshotReader r = SnapshotReader.open(Paths.get(snap))) {
            for (int i = 0; i < WARMUP; i++) {
                SnapshotTreeBuilder.toCompact(r);
                SnapshotTreeBuilder.toProtocol(r);
            }
        }

        long[] compactMs = new long[ROUNDS];
        long[] legacyMs = new long[ROUNDS];
        long[] compactKb = new long[ROUNDS];
        long[] legacyKb = new long[ROUNDS];
        int nodes = 0, toks = 0, evts = 0;

        for (int round = 0; round < ROUNDS; round++) {
            try (SnapshotReader r = SnapshotReader.open(Paths.get(snap))) {
                boolean compactFirst = (round % 2 == 0); // 交替顺序消除先后偏差
                if (compactFirst) {
                    measureCompact(r, tid, allocOk, round, compactMs, compactKb);
                    measureLegacy(r, tid, allocOk, round, legacyMs, legacyKb);
                } else {
                    measureLegacy(r, tid, allocOk, round, legacyMs, legacyKb);
                    measureCompact(r, tid, allocOk, round, compactMs, compactKb);
                }
                nodes = (int) r.nodeTableCount;
                if (round == 0) {
                    CompactBuildProtocol c = SnapshotTreeBuilder.toCompact(r);
                    toks = c.tokenCount;
                    evts = c.eventCount;
                }
            }
        }

        long buildNs = 0;
        int buildRounds = 0;
        int mismatch = -1;
        if (!skipBuild) {
            NativeAstBuilder b = NativeAstBuilder.getInstance();
            buildRounds = 3;
            for (int round = 0; round < buildRounds; round++) {
                try (SnapshotReader r = SnapshotReader.open(Paths.get(snap))) {
                    long t0 = System.nanoTime();
                    NativeBuildResult res = b.buildFromSnapshot(
                            getProject(), 92001L + round, r, new ByidTreeService());
                    buildNs += System.nanoTime() - t0;
                    mismatch = res.getMismatchCount();
                }
            }
        }

        double cMs = medianMs(compactMs);
        double lMs = medianMs(legacyMs);
        double cKb = median(compactKb);
        double lKb = median(legacyKb);
        System.out.printf("BENCH label=%s nodes=%d tokens=%d events=%d " +
                        "toCompact_ms=%.3f toProtocol_ms=%.3f speedup=%.2fx " +
                        "compact_alloc_KiB=%.1f legacy_alloc_KiB=%.1f alloc_ratio=%.2fx " +
                        "buildTree_ms=%s mismatch=%d allocOk=%b%n",
                label, nodes, toks, evts,
                cMs, lMs, lMs / Math.max(cMs, 1e-9),
                cKb, lKb, lKb / Math.max(cKb, 1e-9),
                skipBuild ? "SKIP" : String.format("%.3f", buildNs / 1e6 / buildRounds),
                mismatch, allocOk);
    }

    private void measureCompact(SnapshotReader r, long tid, boolean allocOk, int round,
                                long[] ms, long[] kb) {
        long t0 = System.nanoTime();
        long a0 = allocOk ? BEAN.getThreadAllocatedBytes(tid) : 0;
        CompactBuildProtocol c = SnapshotTreeBuilder.toCompact(r);
        long t1 = System.nanoTime();
        long a1 = allocOk ? BEAN.getThreadAllocatedBytes(tid) : 0;
        ms[round] = t1 - t0;
        kb[round] = allocOk ? (a1 - a0) / 1024 : 0;
    }

    private void measureLegacy(SnapshotReader r, long tid, boolean allocOk, int round,
                               long[] ms, long[] kb) {
        long t0 = System.nanoTime();
        long a0 = allocOk ? BEAN.getThreadAllocatedBytes(tid) : 0;
        BuildProtocol p = SnapshotTreeBuilder.toProtocol(r);
        long t1 = System.nanoTime();
        long a1 = allocOk ? BEAN.getThreadAllocatedBytes(tid) : 0;
        ms[round] = t1 - t0;
        kb[round] = allocOk ? (a1 - a0) / 1024 : 0;
    }

    private static double medianMs(long[] ns) {
        long[] sorted = ns.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2] / 1e6;
    }

    private static double median(long[] v) {
        long[] sorted = v.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2];
    }
}
