// IDEA 原生 TOML PSI 解析 benchmark（官方 lexer/parser，真实 IDEA 2026.2）。
// 通过插件 classloader 反射构建 ASTNode 树，与 Go 移植版同口径对照。
package org.intellij.sdk.language;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.lang.ASTNode;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.psi.tree.IElementType;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.lang.reflect.Method;

public class TomlParsingBenchTest extends BasePlatformTestCase {
    private static final String PLUGIN_ID = "org.toml.lang";
    private ClassLoader pluginLoader;
    private Object def;
    private IElementType fileType;
    private Method createLexer, parse;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        Class<?> defClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParserDefinition");
        def = defClass.getDeclaredConstructor().newInstance();
        fileType = (IElementType) defClass.getMethod("getFileNodeType").invoke(def);
        createLexer = defClass.getMethod("createLexer", com.intellij.openapi.project.Project.class);
        Class<?> parserClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParser");
        Object parser = parserClass.getDeclaredConstructor().newInstance();
        parse = parserClass.getMethod("parse", IElementType.class, PsiBuilder.class);
        // 把 parser 实例缓存为字段（Parser 无状态，可复用）
        this.parser = parser;
    }
    private Object parser;

    ASTNode build(String src) throws Exception {
        Lexer lexer = (Lexer) createLexer.invoke(def, new Object[]{null});
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder((ParserDefinition) def, lexer, src);
        parse.invoke(parser, fileType, b);
        return b.getTreeBuilt();
    }

    static String genTOML(int n) {
        StringBuilder b = new StringBuilder("[server]\n");
        for (int i = 0; i < n; i++) b.append("key").append(i).append(" = \"value").append(i).append("\"\n");
        b.append("[database]\n");
        for (int i = 0; i < n; i++) b.append("port").append(i).append(" = ").append(8000 + i).append('\n');
        return b.toString();
    }

    void bench(String label, String src, int warmup, int rounds) throws Exception {
        for (int i = 0; i < warmup; i++) build(src);
        long best = Long.MAX_VALUE;
        for (int r = 0; r < rounds; r++) {
            long t0 = System.nanoTime();
            build(src);
            best = Math.min(best, System.nanoTime() - t0);
        }
        System.out.printf("[TOMLBENCH] %s: %.2f us/op (best of %d)%n",
                label, best / 1000.0, rounds);
    }

    public void testBench() throws Exception {
        bench("10", genTOML(5), 200, 5);
        bench("100", genTOML(50), 200, 5);
        bench("1000", genTOML(500), 100, 5);
    }
}
