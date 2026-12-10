// 阶段 4 基准（评审建议）：同一份源码，两种建树方式的【完整建树耗时】对比。
//
//   A. 原生 IDEA Parser：SimpleLexerAdapter + SimpleParser 经 PsiBuilder 直接建 ASTNode 树
//      （SimpleParsingBenchTest 的路径，含 getTreeBuilt）。
//   B. Go Parser + PsiBuilder：Go simplelang.Parse → Snapshot → SnapshotTreeBuilder.toCompact
//      → NativeAstBuilder.buildFromSnapshot（生产路径，含真实 VirtualFile/provider + byId 绑定）。
//
// 两者解析【同一份 properties 源码】，比较完整建树而非纯解析速度。输出可解析 BENCH 行。
package org.intellij.sdk.language;

import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

public class FullBuildCompareBenchTest extends BasePlatformTestCase {

    /** 与 SimpleParsingBenchTest.genProps 完全相同的源码生成器——保证同源码对比。 */
    static String genProps(int lines) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < lines; i++) {
            switch (i % 5) {
                case 0: b.append("key").append(i).append("=value").append(i).append('\n'); break;
                case 1: b.append("# comment ").append(i).append('\n'); break;
                case 2: b.append("name.").append(i).append(" = hello world ").append(i).append('\n'); break;
                case 3: b.append('\n'); break;
                default: b.append("standalone").append(i).append('\n');
            }
        }
        return b.toString();
    }

    /** 路径 A：原生 IDEA Parser 完整建树。 */
    static void nativeBuildOnce(String src) {
        SimpleMinDefinition def = new SimpleMinDefinition();
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder(def, new SimpleLexerAdapter(), src);
        new org.intellij.sdk.language.parser.SimpleParser().parse(SimpleMinDefinition.FILE, b);
        b.getTreeBuilt(); // 强制完整建树
    }

    /** 路径 B：Go Parser + PsiBuilder 完整建树（读预生成快照）。 */
    private int docSeq = 0;
    void goBuildOnce(SnapshotReader r) {
        NativeBuildResult res = new NativeAstBuilder().buildFromSnapshot(
                getProject(), 9900000L + (docSeq++), r, new ByidTreeService(), "bench.rpsi");
        PsiFile f = res.getPsiFile();
        if (f == null || f.getNode() == null) throw new IllegalStateException("no tree built");
    }

    public void testCompareFullBuild() throws Exception {
        String snap = System.getProperty("rpsi.compare.snapshot");
        String label = System.getProperty("rpsi.compare.label", "unknown");
        int lines = Integer.parseInt(System.getProperty("rpsi.compare.lines", "100"));
        assertNotNull("缺少 -Drpsi.compare.snapshot", snap);
        String src = genProps(lines);

        // 预热 JIT + 两条路径各自的元素类型池。
        for (int i = 0; i < 20; i++) nativeBuildOnce(src);
        try (SnapshotReader r0 = SnapshotReader.open(Paths.get(snap))) {
            for (int i = 0; i < 5; i++) goBuildOnce(r0);
        }

        int iters = lines >= 1000 ? 30 : 100;
        long[] nativeMs = new long[5];
        long[] goMs = new long[5];
        for (int round = 0; round < 5; round++) {
            // 交替顺序消除先后偏差。
            if ((round & 1) == 0) {
                long t0 = System.nanoTime();
                for (int i = 0; i < iters; i++) nativeBuildOnce(src);
                nativeMs[round] = System.nanoTime() - t0;
                try (SnapshotReader r = SnapshotReader.open(Paths.get(snap))) {
                    long t1 = System.nanoTime();
                    for (int i = 0; i < iters; i++) goBuildOnce(r);
                    goMs[round] = System.nanoTime() - t1;
                }
            } else {
                try (SnapshotReader r = SnapshotReader.open(Paths.get(snap))) {
                    long t1 = System.nanoTime();
                    for (int i = 0; i < iters; i++) goBuildOnce(r);
                    goMs[round] = System.nanoTime() - t1;
                }
                long t0 = System.nanoTime();
                for (int i = 0; i < iters; i++) nativeBuildOnce(src);
                nativeMs[round] = System.nanoTime() - t0;
            }
        }
        double natUs = median(nativeMs) / 1000.0 / iters;
        double goUs = median(goMs) / 1000.0 / iters;
        System.out.printf("BENCH_CMP label=%s lines=%d iters=%d " +
                        "ideaNative_us=%.1f goPlusPsiBuilder_us=%.1f ratio=%.2fx%n",
                label, lines, iters, natUs, goUs, goUs / Math.max(natUs, 1e-9));
    }

    static double median(long[] a) {
        long[] c = a.clone();
        java.util.Arrays.sort(c);
        return c[c.length / 2];
    }
}
