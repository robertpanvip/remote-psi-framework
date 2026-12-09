// 复杂语言对照基准：调用 IDEA 2026.2 官方 JSON 插件（com.intellij.modules.json）
// 的 JsonParserDefinition/JsonParser/JsonLexer（真实平台类，经插件 classloader 反射获取）
// 构建 ASTNode 树，dump 成与 Go 移植版同格式的 SExpr，逐节点对照 elementType/offset/text，
// 验证 Go 移植正确性。反射原因同 TOML：bundled 插件 jar 不进 JVM classpath。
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

public class JsonParsingDumpTest extends BasePlatformTestCase {
    private static final String PLUGIN_ID = "com.intellij.modules.json";
    private static final String DEF_CLASS = "com.intellij.json.JsonParserDefinition";
    private static final String PARSER_CLASS = "com.intellij.json.JsonParser";
    private ClassLoader pluginLoader;
    private Object def;
    private IElementType fileType;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        assertNotNull("json plugin classloader", pluginLoader);
        Class<?> defClass = pluginLoader.loadClass(DEF_CLASS);
        def = defClass.getDeclaredConstructor().newInstance();
        Method getFile = defClass.getMethod("getFileNodeType");
        fileType = (IElementType) getFile.invoke(def);
    }

    ASTNode build(String src) throws Exception {
        Class<?> defClass = pluginLoader.loadClass(DEF_CLASS);
        Lexer lexer = (Lexer) defClass.getMethod("createLexer", com.intellij.openapi.project.Project.class)
                .invoke(def, new Object[]{null});
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder((ParserDefinition) def, lexer, src);
        Class<?> parserClass = pluginLoader.loadClass(PARSER_CLASS);
        Object parser = parserClass.getDeclaredConstructor().newInstance();
        parserClass.getMethod("parse", IElementType.class, PsiBuilder.class).invoke(parser, fileType, b);
        return b.getTreeBuilt();
    }

    static String norm(IElementType t) {
        String s = t.toString();
        int dot = s.lastIndexOf('.');
        if (dot >= 0) s = s.substring(dot + 1);
        return s;
    }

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

    String dumpTokens(String src) throws Exception {
        Class<?> defClass = pluginLoader.loadClass(DEF_CLASS);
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

    private List<String> readCases() throws Exception {
        String path = System.getProperty("rpsi.parity.cases",
                "/workspace/remote-psi/testdata/parity/json-cases.txt");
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
        String outPath = System.getProperty("rpsi.json.idea.dump.out");
        assertNotNull("need -Drpsi.json.idea.dump.out", outPath);
        Files.write(Paths.get(outPath), out.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("[JSONIDEADUMP] wrote " + outPath + " (" + out.length() + " chars)");
    }

    public void testSanity() throws Exception {
        ASTNode root = build("{\"a\": 1}");
        System.out.println("[JSONIDEADUMP] root=" + norm(root.getElementType()) + " tree=" + dump(root));
    }
}
