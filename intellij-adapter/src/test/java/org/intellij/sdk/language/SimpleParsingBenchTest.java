// 速度对照：用 JetBrains 官方 Simple Language lexer/parser 在真实 IDEA 2026.2
// 平台构建 ASTNode 树，测量纯解析耗时，与 Go 移植版 simplelang benchmark 对照。
package org.intellij.sdk.language;

import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

public class SimpleParsingBenchTest extends BasePlatformTestCase {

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

    static void parseOnce(String src) {
        SimpleMinDefinition def = new SimpleMinDefinition();
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder(def, new SimpleLexerAdapter(), src);
        new org.intellij.sdk.language.parser.SimpleParser().parse(SimpleMinDefinition.FILE, b);
        b.getTreeBuilt();
    }

    // 预热 + 多轮取最小耗时，尽量贴近 Go benchmark 的稳态。
    void bench(String label, int lines, int iters) {
        String src = genProps(lines);
        for (int i = 0; i < 200; i++) parseOnce(src); // warmup（JIT）
        long best = Long.MAX_VALUE;
        for (int round = 0; round < 5; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) parseOnce(src);
            long dt = System.nanoTime() - t0;
            best = Math.min(best, dt);
        }
        double nsPerOp = (double) best / iters;
        System.out.printf("[BENCH] IDEA %s lines=%d: %.1f us/op (%d iters, best of 5)%n",
                label, lines, nsPerOp / 1000.0, iters);
    }

    public void testBenchParsing() {
        bench("full", 10, 20000);
        bench("full", 100, 5000);
        bench("full", 1000, 1000);
    }
}
