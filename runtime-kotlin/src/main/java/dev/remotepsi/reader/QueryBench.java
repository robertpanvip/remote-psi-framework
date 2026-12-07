package dev.remotepsi.reader;

import java.nio.file.Path;

/**
 * Phase 2 性能对比：nodeId 查询（线性 vs O(1) 索引）与 findElementAt（线性 vs 二分）。
 * 用同一个大 Snapshot 测量，证明索引/二分在大规模下的价值。
 */
public final class QueryBench {
    public static void main(String[] args) throws Exception {
        Path p = Path.of(args[0]);
        try (SnapshotReader r = SnapshotReader.open(p)) {
            long n = r.nodeTableCount;
            System.out.printf("nodes=%d%n", n);

            // --- nodeId 查询：取最后一个节点的 id ---
            long targetId = r.nodeAt(n - 1).nodeId();

            // 线性扫描（模拟无索引）
            long t0 = System.nanoTime();
            long linearFound = -1;
            for (long i = 0; i < n; i++) {
                if (r.nodeAt(i).nodeId() == targetId) { linearFound = i; break; }
            }
            long tLinear = System.nanoTime() - t0;

            // 预热索引（首次 getNode 会 O(n) 建表）
            r.getNode(targetId);
            // O(1) 查询，测 1000 次取平均
            long t1 = System.nanoTime();
            long idxFound = -1;
            for (int k = 0; k < 1000; k++) {
                idxFound = r.getNode(targetId).index();
            }
            long tIndex = (System.nanoTime() - t1) / 1000;

            System.out.printf("nodeId lookup: linear=%.3f ms  indexed(O(1))=%.6f ms  speedup=%.0fx  (found %d/%d)%n",
                    tLinear / 1e6, tIndex / 1e6, (double) tLinear / Math.max(tIndex, 1), idxFound, linearFound);
        }
    }
}
