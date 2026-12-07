package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.ide.FileIconProvider;
import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.ide.structureView.StructureViewBuilder;
import com.intellij.lang.BracePair;
import com.intellij.lang.folding.FoldingBuilder;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.lexer.Lexer;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.extensions.ExtensionPointName;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileTypes.SyntaxHighlighter;
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.lang.PsiStructureViewFactory;
import com.intellij.lang.findUsages.FindUsagesProvider;
import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.refactoring.rename.RenamePsiElementProcessorBase;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 方案 A：用户可感知 PSI 功能的真实 IDE 平台验证。
 *
 * <p>实现类由插件 ClassLoader 加载，本测试通过 EP 拿实例，只用平台接口断言，
 * 避免 ClassLoader 隔离导致的同名类误判。所有被测能力零 RPC。
 */
public class PsiFeaturesTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");
    private static final String PLUGIN_ID = "dev.remotepsi.runtime";

    private ClassLoader pluginLoader;
    private Object reader;
    private VirtualFile file;
    private int passCount;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        pluginLoader = PluginManagerCore.getPlugin(PluginId.getId(PLUGIN_ID)).getPluginClassLoader();
        assertNotNull("plugin classloader", pluginLoader);
        reader = openPluginReader(Path.of(SNAP));
        file = physicalFile("rpsi-feature-", ".rpsi");
        Object noop = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient")
                .getField("NOOP").get(null);
        bind(file, reader, noop);
    }

    @Override
    protected void tearDown() throws Exception {
        if (pluginLoader != null && file != null) {
            Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
            Object bridge = getProject().getService(bridgeClass);
            bridgeClass.getMethod("unbind", VirtualFile.class).invoke(bridge, file);
        }
        closePluginReader(reader);
        if (file != null) Files.deleteIfExists(Path.of(file.getPath()));
        super.tearDown();
    }

    private void pass(String label) { passCount++; System.out.println("  PASS  " + label); }

    private SyntaxHighlighter highlighter() {
        com.intellij.lang.Language lang = com.intellij.lang.Language.findLanguageByID("RemotePSI");
        return SyntaxHighlighterFactory.getSyntaxHighlighter(lang, getProject(), file);
    }

    private Object openPluginReader(Path p) throws Exception {
        Class<?> c = pluginLoader.loadClass("dev.remotepsi.reader.SnapshotReader");
        return c.getMethod("open", Path.class).invoke(null, p);
    }
    private String sourceText() throws Exception {
        return (String) reader.getClass().getMethod("sourceText").invoke(reader);
    }
    private void closePluginReader(Object r) throws Exception {
        if (r != null) r.getClass().getMethod("close").invoke(r);
    }
    private VirtualFile physicalFile(String prefix, String suffix) throws Exception {
        Path p = Files.createTempFile(prefix, suffix);
        VirtualFile vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(p);
        assertNotNull("physical VFS file", vf);
        return vf;
    }
    private void bind(VirtualFile f, Object r, Object rpc) throws Exception {
        Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
        Object bridge = getProject().getService(bridgeClass);
        Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
        bridgeClass.getMethod("bind", VirtualFile.class, r.getClass(), rpcClass).invoke(bridge, f, r, rpc);
    }

    /** 1. 所有方案 A EP 均由 plugin.xml 注册到真实 IDE。 */
    public void testAllFeatureExtensionsRegistered() {
        // 通过工厂取高亮：平台会从插件 EP 找到 RemoteSyntaxHighlighterFactory
        com.intellij.lang.Language lang = com.intellij.lang.Language.findLanguageByID("RemotePSI");
        assertNotNull("RemotePSI language", lang);
        SyntaxHighlighter hl = SyntaxHighlighterFactory.getSyntaxHighlighter(
                lang, getProject(), file);
        assertNotNull("syntax highlighter from plugin", hl);
        assertTrue("highlighter loaded by plugin classloader",
                hl.getClass().getClassLoader() == pluginLoader);
        pass("syntaxHighlighterFactory registered & loaded");

        // 括号匹配 EP
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<com.intellij.lang.PairedBraceMatcher>> bep =
                ExtensionPointName.create("com.intellij.lang.braceMatcher");
        boolean brace = false;
        for (var bean : bep.getExtensionList()) {
            brace |= "dev.remotepsi.psi.RemoteBraceMatcher".equals(bean.implementationClass);
        }
        assertTrue("braceMatcher from plugin.xml", brace);
        pass("braceMatcher registered");

        // 折叠 EP（Phase 9 第二阶段架构决策变更）：
        // 旧的"方案 A 不注册"结论基于 getNode()=null → FoldingDescriptor 无 ASTNode；
        // Phase 9 契约矩阵（docs/10 §6）实测 FoldingDescriptor 只调 getText/getPsi、
        // 零 cast，且 FoldingBuilderEx 直接吃 PsiElement 不碰 getNode()——外部影子
        // ASTNode 可用。现通过 FoldingBuilderEx + getRemoteNode() 显式入口注册。
        // 这里把断言从"未注册"翻转为"已注册"，验证强度不变（仍是精确类名匹配）。
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<FoldingBuilder>> fep =
                ExtensionPointName.create("com.intellij.lang.foldingBuilder");
        boolean fold = fep.getExtensionList().stream()
                .anyMatch(b -> "dev.remotepsi.psi.RemoteFoldingBuilder".equals(b.implementationClass));
        assertTrue("foldingBuilder registered (Phase 9 shadow ASTNode, FoldingBuilderEx)", fold);
        pass("foldingBuilder registered via FoldingBuilderEx + shadow ASTNode");

        // 结构视图 / 查找引用 / 文档 / 重命名 / 图标 EP
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<PsiStructureViewFactory>> sep =
                ExtensionPointName.create("com.intellij.lang.psiStructureViewFactory");
        assertTrue("structureViewFactory", sep.getExtensionList().stream()
                .anyMatch(b -> "dev.remotepsi.psi.RemoteStructureViewFactory".equals(b.implementationClass)));
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<FindUsagesProvider>> uep =
                ExtensionPointName.create("com.intellij.lang.findUsagesProvider");
        assertTrue("findUsagesProvider", uep.getExtensionList().stream()
                .anyMatch(b -> "dev.remotepsi.psi.RemoteFindUsagesProvider".equals(b.implementationClass)));
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<DocumentationProvider>> dep =
                ExtensionPointName.create("com.intellij.lang.documentationProvider");
        assertTrue("documentationProvider", dep.getExtensionList().stream()
                .anyMatch(b -> "dev.remotepsi.psi.RemoteDocumentationProvider".equals(b.implementationClass)));
        assertTrue("renameProcessor", RenamePsiElementProcessorBase.EP_NAME.getExtensionList().stream()
                .anyMatch(p -> "dev.remotepsi.psi.RemoteRenameProcessor".equals(p.getClass().getName())));
        assertTrue("fileIconProvider", FileIconProvider.EP_NAME.getExtensionList().stream()
                .anyMatch(p -> "dev.remotepsi.psi.RemoteFileIconProvider".equals(p.getClass().getName())));
        pass("structureView/findUsages/documentation/rename/fileIcon EPs registered");
    }

    /** 2. 语法高亮：词法扫描 func/return 关键字、标识符、数字、括号，UTF-16 偏移正确。 */
    public void testSyntaxHighlightingTokens() throws Exception {
        SyntaxHighlighter hl = highlighter();
        Lexer lexer = hl.getHighlightingLexer();
        String src = "func 加法(甲) { return 42; }";
        lexer.start(src);
        int keywords = 0, identifiers = 0, numbers = 0, braces = 0;
        while (lexer.getTokenType() != null) {
            String text = lexer.getTokenText();
            String typeName = lexer.getTokenType().toString();
            if (typeName.contains("KEYWORD")) {
                assertTrue("keyword is func/return", "func".equals(text) || "return".equals(text));
                keywords++;
            } else if (typeName.contains("IDENTIFIER")) identifiers++;
            else if (typeName.contains("NUMBER")) { assertTrue("number is 42", "42".equals(text)); numbers++; }
            else if (typeName.contains("BRACE")) braces++;
            assertTrue("token range valid", lexer.getTokenStart() >= 0
                    && lexer.getTokenEnd() >= lexer.getTokenStart());
            lexer.advance();
        }
        assertEquals("func + return keywords", 2, keywords);
        assertTrue("identifiers present", identifiers >= 2);
        assertEquals("one number", 1, numbers);
        assertEquals("two braces", 2, braces);
        pass("syntax highlighting tokens (keywords/identifiers/number/braces)");
    }

    /** 3. 中文 UTF-16 偏移：高亮 token 区间与 Snapshot 文本一致。 */
    public void testHighlightUtf16OffsetsWithChinese() throws Exception {
        String src = sourceText(); // func 加法(甲, 乙) { return 甲; }
        SyntaxHighlighter hl = highlighter();
        Lexer lexer = hl.getHighlightingLexer();
        lexer.start(src);
        while (lexer.getTokenType() != null) {
            String text = lexer.getTokenText();
            assertEquals("token text matches source slice",
                    src.substring(lexer.getTokenStart(), lexer.getTokenEnd()), text);
            lexer.advance();
        }
        pass("UTF-16 token offsets match source (Chinese snapshot)");
    }

    /** 4. 括号匹配：{} () [] 三对，structural。 */
    public void testBracePairs() throws Exception {
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<com.intellij.lang.PairedBraceMatcher>> bep =
                ExtensionPointName.create("com.intellij.lang.braceMatcher");
        com.intellij.lang.PairedBraceMatcher matcher = null;
        for (var bean : bep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteBraceMatcher".equals(bean.implementationClass)) {
                matcher = bean.getInstance();
            }
        }
        assertNotNull("brace matcher instance", matcher);
        BracePair[] pairs = matcher.getPairs();
        assertEquals("3 brace pairs", 3, pairs.length);
        for (BracePair p : pairs) assertTrue("structural pair", p.isStructural());
        pass("paired brace matcher (3 structural pairs)");
    }

    /** 6. 结构视图：从 Snapshot PSI 生成 StructureViewBuilder。 */
    public void testStructureViewBuilder() throws Exception {
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<PsiStructureViewFactory>> sep =
                ExtensionPointName.create("com.intellij.lang.psiStructureViewFactory");
        PsiStructureViewFactory factory = null;
        for (var bean : sep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteStructureViewFactory".equals(bean.implementationClass)) {
                factory = bean.getInstance();
            }
        }
        assertNotNull("structure view factory instance", factory);
        PsiFile psi = getPsiManager().findFile(file);
        StructureViewBuilder builder = factory.getStructureViewBuilder(psi);
        assertNotNull("structure view builder", builder);
        pass("structure view builder from snapshot PSI");
    }

    /** 7. 文档 + 查找引用 + 重命名：基于 Snapshot 已知信息，零 RPC。 */
    public void testSemanticFeatureProviders() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        PsiNamedElement fn = null;
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(psi, PsiNamedElement.class)) {
            if ("加法".equals(((PsiNamedElement) e).getName())) { fn = (PsiNamedElement) e; break; }
        }
        assertNotNull("named function 加法", fn);

        // 文档
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<DocumentationProvider>> dep =
                ExtensionPointName.create("com.intellij.lang.documentationProvider");
        DocumentationProvider docProvider = null;
        for (var bean : dep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteDocumentationProvider".equals(bean.implementationClass)) {
                docProvider = bean.getInstance();
            }
        }
        assertNotNull("doc provider", docProvider);
        String doc = docProvider.getQuickNavigateInfo((PsiElement) fn, null);
        assertNotNull("quick navigate doc", doc);
        assertTrue("doc shows function kind", doc.contains("function"));
        pass("documentation provider (snapshot info, zero RPC)");

        // 查找引用
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<FindUsagesProvider>> uep =
                ExtensionPointName.create("com.intellij.lang.findUsagesProvider");
        FindUsagesProvider usageProvider = null;
        for (var bean : uep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteFindUsagesProvider".equals(bean.implementationClass)) {
                usageProvider = bean.getInstance();
            }
        }
        assertNotNull("find usages provider", usageProvider);
        assertTrue("can find usages for named element", usageProvider.canFindUsagesFor((PsiElement) fn));
        assertEquals("descriptive name", "加法", usageProvider.getDescriptiveName((PsiElement) fn));
        pass("find usages provider (named element)");

        // 重命名处理器
        RenamePsiElementProcessorBase processor = null;
        for (var p : RenamePsiElementProcessorBase.EP_NAME.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteRenameProcessor".equals(p.getClass().getName())) processor = p;
        }
        assertNotNull("rename processor", processor);
        assertTrue("can process remote named element", processor.canProcessElement((PsiElement) fn));
        pass("rename processor (canProcessElement)");
    }

    /** 8. P0 编辑闭环：Document 可取、文本与 Snapshot 一致、编辑后版本自增（零 RPC/EDT 不阻塞）。 */
    public void testDocumentBridge() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        Document doc = psi.getViewProvider().getDocument();
        assertNotNull("view provider exposes real Document", doc);
        // 整改 A4：初始文本写入为非阻塞（invokeLater 调度，绝不 invokeAndWait），
        // 断言内容不变，但需轮询等待异步写入完成（超时 5s 视为失败）。
        // 每轮用平台测试工具泵 IdeEventQueue，让排队的 setText 得以执行
        long deadline = System.currentTimeMillis() + 5000;
        while (!sourceText().equals(doc.getText()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            com.intellij.testFramework.PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
        }
        assertEquals("Document text == Snapshot text", sourceText(), doc.getText());

        long docId = readLongField(reader, "documentId");
        Class<?> syncClass = pluginLoader.loadClass("dev.remotepsi.psi.RemoteDocumentSync");
        Method versionOf = syncClass.getMethod("documentVersion", long.class);
        long before = (Long) versionOf.invoke(null, docId);
        assertTrue("version tracked (>=0)", before >= 0);

        // 在 WriteCommandAction 内编辑 Document，验证版本自增 + 最新文本可观测
        com.intellij.openapi.application.ApplicationManager.getApplication()
                .invokeAndWait(() -> com.intellij.openapi.command.WriteCommandAction
                        .runWriteCommandAction(getProject(), () -> doc.setText("func x() { return 1; }")));
        long after = (Long) versionOf.invoke(null, docId);
        assertTrue("version incremented after edit", after > before);
        Method latestOf = syncClass.getMethod("latestText", long.class);
        assertEquals("latest text observable for Go reparse", "func x() { return 1; }",
                latestOf.invoke(null, docId));
        pass("Document bridge: text synced + edit version tracked (zero RPC)");
    }

    private long readLongField(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getField(name);
        return f.getLong(target);
    }
}
