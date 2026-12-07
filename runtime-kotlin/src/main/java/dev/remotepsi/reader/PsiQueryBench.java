package dev.remotepsi.reader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * PSI 树查询 Benchmark（整改 P1-4）。
 *
 * <p>目的：在扩展 NodeRecord 协议（加 previousSiblingIndex/lastChildIndex）之前，
 * 先用数据判断"Reader 端反向索引"与"协议扩展"的收益是否值得付出协议成本。
 *
 * <p>对比三种实现（同一 Snapshot，同一遍历路径）：
 * <ol>
 *   <li><b>current</b>：现状——prevSibling 从父 firstChild 线性扫描；
 *       lastChild 沿 nextSibling 链走到尾。</li>
 *   <li><b>reverse-index</b>：open 后一次性 O(n) 构建反向数组
 *       （prevSibling[i] / lastChild[parent]），查询 O(1)。
 *       内存 2 * 8B * n；构建耗时随规模线性。</li>
 *   <li><b>protocol-ext</b>：协议增加两字段后查询同样 O(1)，
 *       但省去 Reader 端构建成本——收益差值即本 bench 的"构建成本"列。</li>
 * </ol>
 *
 * <p>运行方式见 integration/run_bench.sh；Snapshot 由 cmd/benchgen 合成生成。
 * 输出 ns/op（中位数），可直接复现。
 */
public final class PsiQueryBench {

    public static void main(String[] args) throws IOException {
        String shape = arg(args, "shape", "fanout");
        Path snap = Path.of(arg(args, "snapshot", ""));
        int iterations = Integer.parseInt(arg(args, "iters", "1000"));
        if (arg(args, "snapshot", "").isEmpty()) {
            System.err.println("usage: PsiQueryBench snapshot=<path> [iters=1000]");
            System.exit(2);
        }
        try (SnapshotReader r = SnapshotReader.open(snap)) {
            run(shape, r, iterations);
        }
    }

    private static void run(String shape, SnapshotReader r, int iterations) {
        long n = r.nodeTableCount;
        System.out.printf(Locale.ROOT,
                "==== shape=%s nodes=%d segments=%d iters=%d ====%n", shape, n, r.segmentCount(), iterations);

        // 构建反向索引（variant 2/3 的查询等价；此列衡量其一次性构建成本）
        long t0 = System.nanoTime();
        long[] prevSibling = new long[(int) n];
        long[] lastChild = new long[(int) n];
        java.util.Arrays.fill(prevSibling, SnapshotReader.INVALID_INDEX);
        java.util.Arrays.fill(lastChild, SnapshotReader.INVALID_INDEX);
        for (long i = 0; i < n; i++) {
            // 遍历节点 i 自己的子链：给每个孩子记 prevSibling，链尾记为 lastChild[i]
            long c = r.nodeAt(i).firstChildIndex();
            long prev = SnapshotReader.INVALID_INDEX;
            while (c != SnapshotReader.INVALID_INDEX) {
                prevSibling[(int) c] = prev;
                prev = c;
                c = r.nodeAt(c).nextSiblingIndex();
            }
            if (prev != SnapshotReader.INVALID_INDEX) lastChild[(int) i] = prev;
        }
        long buildNs = System.nanoTime() - t0;
        System.out.printf(Locale.ROOT, "reverse-index build: %.2f ms (this is what protocol-ext saves)%n",
                buildNs / 1e6);

        // ---- findElementAt（叶子区间二分，现状实现）----
        bench("findElementAt(middle)", iterations, () -> {
            int mid = (int) r.root().endUtf16() / 2;
            return r.findElementAt(mid) != null;
        });

        // ---- getNextSibling（O(1) 字段直读，现状=协议扩展后相同）----
        bench("getNextSibling(from child[0])", iterations, () -> {
            SnapshotReader.NodeView c = r.nodeAt(r.root().firstChildIndex());
            long sum = 0;
            for (int i = 0; i < 100; i++) {
                if (c.nextSiblingIndex() == SnapshotReader.INVALID_INDEX) break;
                sum += c.nextSiblingIndex();
            }
            return (sum & 1) == 0;
        });

        // ---- getFirstChild ----
        bench("getFirstChild(root)", iterations, () ->
                r.nodeAt(r.root().firstChildIndex()) != null);

        if ("fanout".equals(shape)) {
            // ---- getLastChild：线性 vs 反向索引 ----
            bench("getLastChild(root) linear", iterations, () -> {
                long c = r.root().firstChildIndex();
                while (true) {
                    long next = r.nodeAt(c).nextSiblingIndex();
                    if (next == SnapshotReader.INVALID_INDEX) break;
                    c = next;
                }
                return c != SnapshotReader.INVALID_INDEX;
            });
            bench("getLastChild(root) reverse-index", iterations, () ->
                    lastChild[(int) r.rootNodeIndex] != SnapshotReader.INVALID_INDEX);

            // ---- getPrevSibling(最后一个孩子)：线性 vs 反向索引 ----
            bench("getPrevSibling(last) linear", iterations, () -> {
                long last = lastChildLinear(r, r.rootNodeIndex);
                long p = r.rootNodeIndex;
                long c = r.nodeAt(p).firstChildIndex();
                long prev = SnapshotReader.INVALID_INDEX;
                while (c != last) {
                    prev = c;
                    c = r.nodeAt(c).nextSiblingIndex();
                }
                return prev != SnapshotReader.INVALID_INDEX;
            });
            bench("getPrevSibling(last) reverse-index", iterations, () ->
                    prevSibling[(int) lastChild[(int) r.rootNodeIndex]] != SnapshotReader.INVALID_INDEX);
        } else {
            // chain：getPrevSibling(叶 N) 沿链扫描代价 = 兄弟数（=1）——收益有限；
            // 真正代价在 getParent 向上遍历（O(depth)），保持现状实现。
            // 先沿 firstChild 降到最深叶子，再逐级向上，hops 即树的深度。
            bench("getParent(from deepest)", iterations, () -> {
                long cur = r.rootNodeIndex;
                while (true) {
                    long c = r.nodeAt(cur).firstChildIndex();
                    if (c == SnapshotReader.INVALID_INDEX) break;
                    cur = c;
                }
                int hops = 0;
                while (true) {
                    long p = r.nodeAt(cur).parentIndex();
                    if (p == SnapshotReader.INVALID_INDEX) break;
                    cur = p;
                    hops++;
                }
                return hops > 0;
            });
        }
        System.out.println();
    }

    private static long lastChildLinear(SnapshotReader r, long parent) {
        long c = r.nodeAt(parent).firstChildIndex();
        if (c == SnapshotReader.INVALID_INDEX) return SnapshotReader.INVALID_INDEX;
        while (true) {
            long next = r.nodeAt(c).nextSiblingIndex();
            if (next == SnapshotReader.INVALID_INDEX) return c;
            c = next;
        }
    }

    interface Op { boolean run(); }

    private static void bench(String label, int iterations, Op op) {
        // 预热
        for (int i = 0; i < Math.min(iterations, 200); i++) op.run();
        long[] samples = new long[iterations];
        for (int i = 0; i < iterations; i++) {
            long t = System.nanoTime();
            boolean ok = op.run();
            samples[i] = System.nanoTime() - t;
            if (!ok) throw new AssertionError("op returned false: " + label);
        }
        java.util.Arrays.sort(samples);
        double median = samples[iterations / 2] / 1.0;
        double p99 = samples[Math.min(iterations - 1, (int) (iterations * 0.99))] / 1.0;
        System.out.printf(Locale.ROOT, "  %-38s median=%10.1f ns  p99=%10.1f ns%n", label, median, p99);
    }

    private static String arg(String[] args, String key, String def) {
        for (String a : args) {
            if (a.startsWith(key + "=")) return a.substring(key.length() + 1);
        }
        return def;
    }
}
