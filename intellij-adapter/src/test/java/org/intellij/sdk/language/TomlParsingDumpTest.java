// 复杂语言对照基准：调用 IDEA 2026.2 官方 TOML 插件的 TomlLexer/TomlParser
// （真实平台类，通过插件 classloader 反射获取）构建 ASTNode 树，dump 成与 Go
// 移植版同格式的 SExpr，逐节点对照 elementType / offset / text，验证移植正确性。
//
// 反射原因（实测）：TOML 是 bundled 插件，jar 若同时出现在 JVM classpath 与
// plugins 目录，IDEA 2026.2 报 "jarFiles is not set for PluginMainDescriptor"。
// 与 run_platform_test_262.sh 一致：运行时 classpath 不含插件 jar，经插件
// classloader 加载——这也正是本项目 Remote PSI 插件的加载方式。
package org.intellij.sdk.language;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.lang.ASTNode;
import com.intellij.lang.ParserDefinition;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.lexer.Lexer;
import com.intellij.psi.tree.IElementType;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class TomlParsingDumpTest extends BasePlatformTestCase {
    private static final String PLUGIN_ID = "org.toml.lang";
    private ClassLoader pluginLoader;
    private Object def;
    private IElementType fileType;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        assertNotNull("toml plugin classloader", pluginLoader);
        Class<?> defClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParserDefinition");
        def = defClass.getDeclaredConstructor().newInstance();
        Method getFile = defClass.getMethod("getFileNodeType");
        fileType = (IElementType) getFile.invoke(def);
    }

    /** 用官方 TOML lexer+parser 在真实 IDEA 平台构建 ASTNode 树。 */
    ASTNode build(String src) throws Exception {
        Class<?> defClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParserDefinition");
        Lexer lexer = (Lexer) defClass.getMethod("createLexer", com.intellij.openapi.project.Project.class)
                .invoke(def, new Object[]{null});
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder((ParserDefinition) def, lexer, src);
        Class<?> parserClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParser");
        Object parser = parserClass.getDeclaredConstructor().newInstance();
        parserClass.getMethod("parse", IElementType.class, PsiBuilder.class).invoke(parser, fileType, b);
        return b.getTreeBuilt();
    }

    /** elementType -> 规范化名称。取 toString 最后一段，与 Go 侧对齐。 */
    static String norm(IElementType t) {
        String s = t.toString();
        int dot = s.lastIndexOf('.');
        if (dot >= 0) s = s.substring(dot + 1);
        return s;
    }

    /** 与 Go 侧 dumpSEXpr 完全同格式：(TYPE [start,end) "text" children...). */
    static String dump(ASTNode n) {
        StringBuilder b = new StringBuilder();
        dumpInto(n, b);
        return b.toString();
    }

    static void dumpInto(ASTNode n, StringBuilder b) {
        b.append('(').append(norm(n.getElementType())).append(' ')
         .append('[').append(n.getStartOffset()).append(',').append(n.getStartOffset() + n.getTextLength()).append(") ")
         .append(quote(n.getText()));
        for (ASTNode c : n.getChildren(null)) {
            b.append(' ');
            dumpInto(c, b);
        }
        b.append(')');
    }

    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20) b.append(String.format("\\x%02x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    /** 官方 lexer 的 token 序列 dump，验证词法对齐。 */
    String dumpTokens(String src) throws Exception {
        Class<?> defClass = pluginLoader.loadClass("org.toml.lang.parse.TomlParserDefinition");
        Lexer lexer = (Lexer) defClass.getMethod("createLexer", com.intellij.openapi.project.Project.class)
                .invoke(def, new Object[]{null});
        lexer.start(src);
        StringBuilder b = new StringBuilder();
        while (lexer.getTokenType() != null) {
            b.append(norm(lexer.getTokenType())).append('[')
             .append(lexer.getTokenStart()).append(',').append(lexer.getTokenEnd()).append(") ")
             .append(quote(lexer.getTokenText().toString())).append('\n');
            lexer.advance();
        }
        return b.toString();
    }

    /** 从共享清单读取全语法穷举用例（Base64(UTF-8) 每行一条，顺序敏感）。 */
    private List<String> readCases() throws Exception {
        String path = System.getProperty("rpsi.parity.cases",
                "/workspace/remote-psi/testdata/parity/toml-cases.txt");
        List<String> cases = new ArrayList<>();
        for (String line : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            cases.add(new String(Base64.getDecoder().decode(t), StandardCharsets.UTF_8));
        }
        return cases;
    }

    public void testDumpToFile() throws Exception {
        List<String> cases = readCases();
        StringBuilder out = new StringBuilder();
        for (String src : cases) {
            out.append("=== SRC ").append(quote(src)).append(" ===\n");
            out.append("TREE: ").append(dump(build(src))).append('\n');
            out.append("TOKENS:\n").append(dumpTokens(src));
        }
        String outPath = System.getProperty("rpsi.toml.idea.dump.out");
        assertNotNull("need -Drpsi.toml.idea.dump.out", outPath);
        Files.write(Paths.get(outPath), out.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("[TOMLIDEADUMP] wrote " + outPath + " (" + out.length() + " chars)");
    }

    public void testSanity() throws Exception {
        ASTNode root = build("key = \"value\"");
        System.out.println("[TOMLIDEADUMP] root=" + norm(root.getElementType()) + " tree=" + dump(root));
    }
}
