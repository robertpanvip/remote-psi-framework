// IDEA 原生 PSI 金标准：用 JetBrains 官方 Simple Language 的 lexer/parser
// （逐字源码）在真实 IDEA 2026.2 平台构建 ASTNode 树，dump 成与 Go 移植版
// 同格式的 SExpr，逐节点对照 elementType / offset / text，验证移植正确性。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.psi.tree.IElementType;
import org.intellij.sdk.language.parser.SimpleParser;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public class SimpleParsingDumpTest extends BasePlatformTestCase {

    /** 用官方 lexer+parser 构建真实 ASTNode 树。 */
    static ASTNode build(String src) {
        SimpleMinDefinition def = new SimpleMinDefinition();
        PsiBuilder b = new PsiBuilderFactoryImpl().createBuilder(
                def, new SimpleLexerAdapter(), src);
        new SimpleParser().parse(SimpleMinDefinition.FILE, b);
        return b.getTreeBuilt();
    }

    /** elementType -> 规范化名称，与 Go 侧 ElementType 字符串对齐。 */
    static String norm(IElementType t) {
        String s = t.toString();
        int dot = s.lastIndexOf('.');
        if (dot >= 0) s = s.substring(dot + 1);
        // 文件根节点统一为 SIMPLE_FILE（Go 侧 EFile）
        if (s.equals("FILE") || s.contains("file")) s = "SIMPLE_FILE";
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

    /** 官方 lexer 的 token 序列 dump（含 WHITE_SPACE/BAD_CHARACTER），验证词法对齐。 */
    static String dumpTokens(String src) {
        com.intellij.lexer.Lexer lexer = new SimpleLexerAdapter();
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
    private static List<String> readCases() throws Exception {
        String path = System.getProperty("rpsi.parity.cases",
                "/workspace/remote-psi/testdata/parity/simple-cases.txt");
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
        String outPath = System.getProperty("rpsi.idea.dump.out");
        assertNotNull("need -Drpsi.idea.dump.out", outPath);
        Files.write(Paths.get(outPath), out.toString().getBytes(StandardCharsets.UTF_8));
        System.out.println("[IDEADUMP] wrote " + outPath + " (" + out.length() + " chars)");
    }

    public void testSanityTreeShape() {
        ASTNode root = build("foo=bar");
        assertEquals("SIMPLE_FILE", norm(root.getElementType()));
        ASTNode prop = root.getFirstChildNode();
        assertNotNull(prop);
        assertEquals("PROPERTY", norm(prop.getElementType()));
        int kids = 0;
        for (ASTNode c : prop.getChildren(null)) kids++;
        System.out.println("[IDEADUMP] property children = " + kids + ", tree=" + dump(root));
    }
}
