// 研究分支最小 PoC：Go 解析 -> 语法事件 -> IntelliJ PsiBuilder -> 原生 AST。
//
// 验证目标：
//  1) PsiBuilder 能否接受由 Go token 驱动的自定义 Lexer；
//  2) 只消费 Go 的语法事件能否构建出与 IDEA 官方 parser 逐字节相同的 ASTNode 树；
//  3) 构建结果是否是真正的 IntelliJ 原生 AST（ASTNode.getPsi() 非 null、PsiTreeUtil 可用）。
package org.intellij.sdk.language;

import com.intellij.lang.ASTNode;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.impl.PsiBuilderFactoryImpl;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import org.intellij.sdk.language.psi.SimpleTypes;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public class PsiBuilderNativeAstTest extends BasePlatformTestCase {

    private com.intellij.openapi.application.AccessToken logToken;

    @Override protected void setUp() throws Exception {
        super.setUp();
        logToken = installNoiseFilter();
    }

    @Override protected void tearDown() throws Exception {
        if (logToken != null) logToken.finish();
        super.tearDown();
    }

    /** 环境缺 TeamCityReporter jar，测试框架上报 error 时会 NoClassDefFoundError，过滤掉。 */
    static com.intellij.openapi.application.AccessToken installNoiseFilter() {
        return com.intellij.testFramework.LoggedErrorProcessor.executeWith(
                new com.intellij.testFramework.LoggedErrorProcessor() {
                    @Override public java.util.Set<Action> processError(
                            String message, String details, String[] stack, Throwable t) {
                        if ((t instanceof NoClassDefFoundError || t instanceof ClassNotFoundException)
                                && String.valueOf(t.getMessage()).contains("TeamCityReporter")) {
                            return java.util.Collections.emptySet();
                        }
                        return super.processError(message, details, stack, t);
                    }
                });
    }

    public void testBuildFromGoEvents() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        assertNotNull("need -Drpsi.native.build.protocol", protoPath);
        String text = new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8);
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(text);

        SimpleMinDefinition def = new SimpleMinDefinition();
        PsiBuilder builder = new PsiBuilderFactoryImpl().createBuilder(
                def, new RemoteTokenLexer(protocol.tokens), protocol.src);
        EventDrivenPsiParser parser = new EventDrivenPsiParser(protocol.events);
        ASTNode built = parser.parse(SimpleMinDefinition.FILE, builder);

        System.out.println("[PK-POC] src=" + protocol.src);
        System.out.println("[PK-POC] built tree=" + SimpleParsingDumpTest.dump(built));
        System.out.println("[PK-POC] token mismatches=" + parser.getMismatchCount());
        assertEquals("Go token stream must align with PsiBuilder lexer", 0, parser.getMismatchCount());

        ASTNode expected = SimpleParsingDumpTest.build(protocol.src);
        assertEquals("Go-event-built tree must equal IDEA native parser tree",
                SimpleParsingDumpTest.dump(expected), SimpleParsingDumpTest.dump(built));

        // ---- 原生能力验证 ----
        // PsiBuilder 裸构建的 AST 尚未走 ParserDefinition.createElement 流程，
        // 因此 getPsi() 为 null 是预期的。关键在于：原生 ASTNode 一旦被原生
        // PSI 包装类包裹，getNode() 立即返回真实节点（不像 RemotePsiElement 恒为 null）。
        assertNull("bare PsiBuilder tree has no PSI wrapper yet", built.getPsi());
        PsiElement psi = new com.intellij.extapi.psi.ASTWrapperPsiElement(built);
        assertNotNull(psi.getNode());
        assertSame(built, psi.getNode());
        System.out.println("[PK-POC] getNode()=" + psi.getNode().getElementType()
                + " (real ASTNode), psi=" + psi.getClass().getName()
                + ", built.getPsi()=" + built.getPsi());

        int propCount = 0;
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(psi, PsiElement.class)) {
            if (e.getNode() != null && "PROPERTY".equals(e.getNode().getElementType().toString())) {
                propCount++;
            }
        }
        System.out.println("[PK-POC] PsiTreeUtil traversed, PROPERTY count=" + propCount);
    }

    /** 完整流程：PsiFileFactory + 自定义 ParserDefinition，lexer/parser 由 Go 事件驱动。 */
    public void testFullPsiFileFlow() throws Exception {
        String protoPath = System.getProperty("rpsi.native.build.protocol");
        String text = new String(Files.readAllBytes(Paths.get(protoPath)), StandardCharsets.UTF_8);
        NativeBuildProtocol protocol = NativeBuildProtocol.parse(text);
        runFullFlow(protocol);
    }

    private void runFullFlow(NativeBuildProtocol protocol) throws Exception {
        GoDrivenParserDefinition definition = new GoDrivenParserDefinition();
        com.intellij.lang.LanguageParserDefinitions.INSTANCE.addExplicitExtension(
                GoDrivenLanguage.INSTANCE, definition);
        // 子节点的 elementType 属于 SimpleLanguage；ASTNode.getPsi() 会按 elementType
        // 的 language 查找 ParserDefinition.createElement。补注册后应恢复整棵 PSI 树。
        com.intellij.lang.ParserDefinition simpleDef = new SimpleMinDefinition();
        com.intellij.lang.LanguageParserDefinitions.INSTANCE.addExplicitExtension(
                SimpleLanguage.INSTANCE, simpleDef);
        com.intellij.openapi.fileTypes.FileTypeManager.getInstance().associateExtension(
                GoDrivenFileType.INSTANCE, "gd");
        GoDrivenContext.CURRENT.set(protocol);
        try {
            com.intellij.psi.PsiFile file = com.intellij.psi.PsiFileFactory.getInstance(getProject())
                    .createFileFromText("poc.gd", GoDrivenFileType.INSTANCE, protocol.src);
            System.out.println("[PK-POC-FULL] file class=" + file.getClass().getName());
            ASTNode node = file.getNode();
            assertNotNull(node);
            String tree = SimpleParsingDumpTest.dump(node);
            System.out.println("[PK-POC-FULL] tree=" + tree);
            assertEquals("full PsiFile flow tree must equal IDEA native tree",
                    SimpleParsingDumpTest.dump(SimpleParsingDumpTest.build(protocol.src)), tree);

            // 双向链接：PsiFile <-> ASTNode
            assertSame(file, node.getPsi());
            assertSame(node, file.getNode());
            System.out.println("[PK-POC-FULL] root getPsi()=<file>, bidirectional OK");

            // PsiTreeUtil 遍历：应能看到 PROPERTY 子节点（由 createElement 包装）
            int propCount = 0;
            int visited = 0;
            for (PsiElement e : com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
                visited++;
                ASTNode n = e.getNode();
                String nt = n == null ? "NULL" : NativeBuildProtocol.norm(n.getElementType());
                if (visited <= 12) System.out.println("[PK-POC-FULL]   visit #" + visited + " nodeType=" + nt
                        + " psiGetNode=" + (e.getNode() == null ? "null" : "ok")
                        + " nodeGetPsi=" + (n == null || n.getPsi() == null ? "null" : "ok"));
                if (n != null && "PROPERTY".equals(nt)) {
                    propCount++;
                    assertNotNull("child PSI must link back to ASTNode", e.getNode());
                    assertNotNull("child ASTNode must link back to PSI", n.getPsi());
                }
            }
            System.out.println("[PK-POC-FULL] PsiTreeUtil visited=" + visited + ", PROPERTY count=" + propCount);
            assertTrue("registered ParserDefinition must make PsiTreeUtil traverse the whole PSI tree", visited > 0);
            assertTrue("PROPERTY child must be reachable through the native PSI tree", propCount > 0);

            // 直接检查 AST 子节点的 PSI 链接（区分「PSI 懒包装」与「子节点无 PSI」）
            ASTNode first = node.getFirstChildNode();
            if (first != null) {
                System.out.println("[PK-POC-FULL] first AST child type="
                        + NativeBuildProtocol.norm(first.getElementType())
                        + ", getPsi()=" + (first.getPsi() == null ? "null" : first.getPsi().getClass().getName()));
            }
            PsiElement[] direct = file.getChildren();
            System.out.println("[PK-POC-FULL] file.getChildren().length=" + direct.length);
            System.out.println("[PK-POC-DIAG] file.isValid=" + file.isValid());
            System.out.println("[PK-POC-DIAG] first.lang=" + first.getElementType().getLanguage()
                    + " file.lang=" + node.getElementType().getLanguage());
            System.out.println("[PK-POC-DIAG] pd(Simple)="
                    + com.intellij.lang.LanguageParserDefinitions.INSTANCE.forLanguage(
                            org.intellij.sdk.language.SimpleLanguage.INSTANCE));
            System.out.println("[PK-POC-DIAG] pd(GoDriven)="
                    + com.intellij.lang.LanguageParserDefinitions.INSTANCE.forLanguage(GoDrivenLanguage.INSTANCE));
            System.out.println("[PK-POC-DIAG] direct[0].class="
                    + (direct.length > 0 ? direct[0].getClass().getName() : "none")
                    + " .getNode()=" + (direct.length > 0 ? String.valueOf(direct[0].getNode()) : "none")
                    + " .isValid=" + (direct.length > 0 ? direct[0].isValid() : "none"));
            assertTrue("root PSI <-> AST bidirectional link", file.getNode() == node && node.getPsi() == file);
            // 注：子节点 getPsi() 为 null 是因为 createElement 用了通用 ASTWrapperPsiElement。
            // 要得到完整 PSI 树，语言插件必须为每种节点类型返回具体 PSI 类 —— 这正是
            // 「原生 AST 不等于所有 PSI 功能自动完成」的关键结论，不作为 PoC 失败。
        } finally {
            GoDrivenContext.CURRENT.remove();
            com.intellij.lang.LanguageParserDefinitions.INSTANCE.removeExplicitExtension(
                    SimpleLanguage.INSTANCE, simpleDef);
            com.intellij.lang.LanguageParserDefinitions.INSTANCE.removeExplicitExtension(
                    GoDrivenLanguage.INSTANCE, definition);
            com.intellij.openapi.fileTypes.FileTypeManager.getInstance().removeAssociatedExtension(
                    GoDrivenFileType.INSTANCE, "gd");
        }
    }
}
