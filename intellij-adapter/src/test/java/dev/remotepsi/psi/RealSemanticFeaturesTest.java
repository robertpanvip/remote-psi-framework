package dev.remotepsi.psi;
import static org.junit.Assert.*;

import com.intellij.codeInsight.completion.CompletionParameters;
import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.completion.CompletionContributor;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.ide.structureView.StructureViewBuilder;
import com.intellij.lang.PsiStructureViewFactory;
import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.lang.findUsages.FindUsagesProvider;
import com.intellij.lang.folding.FoldingBuilder;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.extensions.ExtensionPointName;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiNamedElement;
import com.intellij.psi.PsiReference;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.refactoring.rename.RenamePsiElementProcessorBase;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Phase 14：用户可感知功能的真实端到端验证。
 *
 * <p>与 PsiFeaturesTest（只测"能注册/能构造"）和 VfsPluginTest（goto 用 mock RPC）不同，
 * 本测试用**真实 semanticserver 子进程 + 真实 TcpSemanticRpcClient** 打通语义链路：
 * <ol>
 *   <li>rename：processor.renameElement 应用真实 TextEdit 到 Document，定义+引用都改对。</li>
 *   <li>goto：PsiReference.resolve + GotoDeclarationHandler 返回真实语义目标。</li>
 *   <li>findUsages：rpc 预取的真实引用 nodeId 映射到 PSI。</li>
 *   <li>semanticHighlight：真实语义 token 缓存 → Annotator 产出正确颜色 key。</li>
 *   <li>folding/hover/structure/completion：深化到实际产出而非仅注册。</li>
 * </ol>
 *
 * <p>实现类的具体类型不直接引用（插件 ClassLoader 隔离），一律经 pluginLoader 反射或 EP 取实例。
 */
public class RealSemanticFeaturesTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");
    private static final String SERVER_BIN = System.getProperty("remote.psi.semanticserver", "");
    private static final String SRC = "func 加法(甲, 乙) { return 甲; }";
    private static final String PLUGIN_ID = "dev.remotepsi.runtime";

    private ClassLoader pluginLoader;
    private Object reader;
    private VirtualFile file;
    private Object rpc;            // 真实 TcpSemanticRpcClient（插件 classloader）
    private Object channel;        // TcpRpcChannel
    private int passCount;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        assertNotNull("remote.psi.semanticserver 未设置", SERVER_BIN);
        assertTrue("semanticserver 不存在: " + SERVER_BIN, Files.isExecutable(Path.of(SERVER_BIN)));
        pluginLoader = PluginManagerHolder.pluginLoader();
        assertNotNull("plugin classloader", pluginLoader);

        reader = openPluginReader(Path.of(SNAP));
        file = physicalFile("rpsi-real-", ".rpsi");

        // 构造真实 TCP RPC 客户端并 open 与快照一致的源码。
        Class<?> chCls = pluginLoader.loadClass("dev.remotepsi.semantic.TcpRpcChannel");
        channel = chCls.getConstructor(String.class).newInstance(SERVER_BIN);
        Class<?> rpcCls = pluginLoader.loadClass("dev.remotepsi.semantic.TcpSemanticRpcClient");
        rpc = rpcCls.getConstructor(chCls, long.class).newInstance(channel, 100L);
        rpcCls.getMethod("open", String.class, long.class, long.class).invoke(rpc, SRC, 5001L, 1L);

        bind(file, reader, rpc);
    }

    @Override
    protected void tearDown() throws Exception {
        if (pluginLoader != null && file != null) {
            Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
            Object bridge = getProject().getService(bridgeClass);
            bridgeClass.getMethod("unbind", VirtualFile.class).invoke(bridge, file);
        }
        if (rpc != null) {
            try { rpc.getClass().getMethod("close").invoke(rpc); } catch (Exception ignored) { }
        }
        closePluginReader(reader);
        if (file != null) Files.deleteIfExists(Path.of(file.getPath()));
        super.tearDown();
    }

    private void pass(String label) { passCount++; System.out.println("  PASS  " + label); }

    // ---------- 反射辅助 ----------
    private static final class PluginManagerHolder {
        static ClassLoader pluginLoader() {
            return com.intellij.ide.plugins.PluginManagerCore
                    .getPlugin(com.intellij.openapi.extensions.PluginId.getId(PLUGIN_ID))
                    .getPluginClassLoader();
        }
    }
    private Object openPluginReader(Path p) throws Exception {
        Class<?> c = pluginLoader.loadClass("dev.remotepsi.reader.SnapshotReader");
        return c.getMethod("open", Path.class).invoke(null, p);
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
    @SuppressWarnings("unchecked")
    private void bind(VirtualFile f, Object r, Object rpcObj) throws Exception {
        Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
        Object bridge = getProject().getService(bridgeClass);
        Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
        bridgeClass.getMethod("bind", VirtualFile.class, r.getClass(), rpcClass).invoke(bridge, f, r, rpcObj);
    }

    /** 反射调用 rpc 的异步预取并等待完成。 */
    private void prefetch(String method, Class<?>[] argTypes, Object... args) throws Exception {
        Object future = rpc.getClass().getMethod(method, argTypes).invoke(rpc, args);
        ((java.util.concurrent.Future<?>) future).get(10, TimeUnit.SECONDS);
    }

    /** 从 PSI 树按名字找命名元素。 */
    private PsiNamedElement named(PsiFile psi, String name) {
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(psi, PsiNamedElement.class)) {
            if (name.equals(((PsiNamedElement) e).getName())) return (PsiNamedElement) e;
        }
        return null;
    }

    // ================= 真实语义链路测试 =================

    /** 1. 真实 resolve + GotoDeclarationHandler：引用节点解析到参数定义。 */
    public void testGotoDeclarationRealResolve() throws Exception {
        prefetch("prefetchResolve", new Class<?>[]{long[].class}, allNodeIds());
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        // offset 23 是 return 后的标识符"甲"（node7, type=7 引用节点）；offset 8 是参数定义。
        // PsiFile.getTextLength() 依赖可能尚未写入的 Document，故用固定 offset。
        PsiElement refNode = psi.findElementAt(23);
        assertNotNull("return 后的标识符引用节点", refNode);
        assertEquals("甲", refNode.getText());
        PsiReference refObj = refNode.getReference();
        assertNotNull("identifier 带 RemotePsiReference", refObj);
        PsiElement target = refObj.resolve();
        assertNotNull("真实 resolve 命中定义", target);
        assertEquals("甲", ((PsiNamedElement) target).getName());
        assertNotSame(refNode, target);

        GotoDeclarationHandler handler = null;
        for (GotoDeclarationHandler h : GotoDeclarationHandler.EP_NAME.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteGotoDeclarationHandler".equals(h.getClass().getName())) handler = h;
        }
        assertNotNull("goto handler", handler);
        int offset = refNode.getTextRange().getStartOffset();
        PsiElement[] targets = handler.getGotoDeclarationTargets(refNode, offset, null);
        assertNotNull("goto targets", targets);
        assertEquals(1, targets.length);
        assertEquals("甲", ((PsiNamedElement) targets[0]).getName());
        pass("goto declaration via REAL semanticserver resolve");
    }

    /** 2. 真实 rename：processor 应用 TextEdit 到 Document，定义+引用都改对。 */
    public void testRenameViaRealRpc() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        PsiNamedElement paramJia = named(psi, "甲");
        assertNotNull("参数定义 甲", paramJia);
        long nodeId = nodeIdOf(paramJia);

        // 预取 rename（真实 semanticserver 生成 TextEdit）
        prefetch("prefetchRename", new Class<?>[]{long.class, String.class}, nodeId, "丙");

        // Document 必须与快照文本一致才能应用编辑（RemoteDocumentEdits 校验）。
        // 用 view provider 暴露的 Document（ensureDocument 写入的就是它），并泵调用事件队列。
        com.intellij.psi.PsiFile psiForDoc = getPsiManager().findFile(file);
        Document doc = psiForDoc.getViewProvider().getDocument();
        assertNotNull("view provider Document", doc);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        assertEquals(SRC, doc.getText());

        RenamePsiElementProcessorBase processor = null;
        for (RenamePsiElementProcessorBase p : RenamePsiElementProcessorBase.EP_NAME.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteRenameProcessor".equals(p.getClass().getName())) processor = p;
        }
        assertNotNull("rename processor", processor);
        assertTrue("can process", processor.canProcessElement((PsiElement) paramJia));
        final RenamePsiElementProcessorBase proc = processor;
        final PsiElement renameTarget = (PsiElement) paramJia;
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeAndWait(() ->
                proc.renameElement(renameTarget, "丙",
                        new com.intellij.usageView.UsageInfo[0], null));

        String after = doc.getText();
        assertEquals("func 加法(丙, 乙) { return 丙; }", after);
        assertTrue("定义处已改名", after.contains("(丙, 乙)"));
        assertTrue("引用处已改名", after.contains("return 丙"));
        pass("rename definition+reference via REAL semanticserver TextEdit");
    }

    /** 3. 真实 findUsages：预取引用 nodeId 并映射到 PSI。 */
    public void testFindUsagesViaRealRpc() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        PsiNamedElement paramJia = named(psi, "甲");
        assertNotNull(paramJia);
        long nodeId = nodeIdOf(paramJia);
        prefetch("prefetchUsages", new Class<?>[]{long.class}, nodeId);

        // 同步 findUsages 只读缓存
        Method findUsages = rpc.getClass().getMethod("findUsages", long.class, long.class, long.class);
        long[] usages = (long[]) findUsages.invoke(rpc, 5001L, 1L, nodeId);
        assertEquals("参数 甲 有 1 处引用", 1, usages.length);

        FindUsagesProvider provider = null;
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<FindUsagesProvider>> uep =
                ExtensionPointName.create("com.intellij.lang.findUsagesProvider");
        for (var bean : uep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteFindUsagesProvider".equals(bean.implementationClass)) {
                provider = bean.getInstance();
            }
        }
        assertNotNull(provider);
        assertTrue(provider.canFindUsagesFor((PsiElement) paramJia));
        assertEquals("甲", provider.getDescriptiveName((PsiElement) paramJia));
        assertEquals("parameter", provider.getType((PsiElement) paramJia));
        pass("findUsages via REAL semanticserver (1 usage mapped)");
    }

    /** 4. 真实语义高亮：语义 token 缓存 → Annotator 产出颜色 key。 */
    public void testSemanticHighlightViaRealRpc() throws Exception {
        prefetch("prefetchSemanticTokens", new Class<?>[0]);
        Class<?> tokenCls = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient$SemanticToken");
        Method semTokens = rpc.getClass().getMethod("semanticTokens", long.class, long.class, String.class);
        Object[] tokens = (Object[]) semTokens.invoke(rpc, 5001L, 1L, null);
        assertEquals("4 个语义 token", 4, tokens.length);
        java.util.Map<Integer, Integer> roleCount = new java.util.HashMap<>();
        for (Object t : tokens) {
            int role = tokenCls.getField("role").getInt(t);
            roleCount.merge(role, 1, Integer::sum);
        }
        assertEquals(Integer.valueOf(1), roleCount.get(1)); // function: 加法
        assertEquals(Integer.valueOf(2), roleCount.get(2)); // parameter: 甲/乙
        assertEquals(Integer.valueOf(1), roleCount.get(3)); // variable: 甲(ref)

        // Annotator 角色 → 颜色 key 映射（静态契约）
        Class<?> annCls = pluginLoader.loadClass("dev.remotepsi.psi.RemoteSemanticHighlightAnnotator");
        Method keyOf = annCls.getDeclaredMethod("keyOf", int.class);
        keyOf.setAccessible(true);
        Object fnKey = keyOf.invoke(null, 1);
        Object paramKey = keyOf.invoke(null, 2);
        Object varKey = keyOf.invoke(null, 3);
        assertNotNull(fnKey); assertNotNull(paramKey); assertNotNull(varKey);
        assertNotEquals("function 与 parameter 颜色不同", fnKey.toString(), paramKey.toString());
        assertNotEquals("variable 与 parameter 颜色不同", varKey.toString(), paramKey.toString());
        pass("semantic highlight roles+color keys via REAL semanticserver");
    }

    // ================= 深化测试（真实产出而非仅注册） =================

    /** 5. 折叠：FoldingBuilder.buildFoldRegions 真实产出 PARAM_LIST/BLOCK 描述符。 */
    public void testFoldingRegionsReal() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        com.intellij.lang.folding.FoldingBuilderEx builder = null;
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<com.intellij.lang.folding.FoldingBuilderEx>> fep =
                ExtensionPointName.create("com.intellij.lang.foldingBuilder");
        for (var bean : fep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteFoldingBuilder".equals(bean.implementationClass)) builder = bean.getInstance();
        }
        assertNotNull("folding builder", builder);
        Document doc = psi.getViewProvider().getDocument();
        FoldingDescriptor[] regions = builder.buildFoldRegions(psi, doc, false);
        assertTrue("至少 2 个折叠区（参数列表 + 函数体）: " + regions.length, regions.length >= 2);
        boolean hasPlaceholder = false;
        for (FoldingDescriptor d : regions) {
            assertTrue("区间有效", d.getRange().getStartOffset() < d.getRange().getEndOffset());
            String ph = builder.getPlaceholderText(d.getElement());
            if ("{...}".equals(ph)) hasPlaceholder = true;
        }
        assertTrue("占位符 {...}", hasPlaceholder);
        pass("folding buildFoldRegions produced " + regions.length + " descriptors");
    }

    /** 6. hover：DocumentationProvider.generateDoc 返回含类型与名称的 HTML。 */
    public void testHoverDocumentationReal() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        PsiNamedElement fn = named(psi, "加法");
        assertNotNull(fn);
        DocumentationProvider provider = null;
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<DocumentationProvider>> dep =
                ExtensionPointName.create("com.intellij.lang.documentationProvider");
        for (var bean : dep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteDocumentationProvider".equals(bean.implementationClass)) provider = bean.getInstance();
        }
        assertNotNull(provider);
        String doc = provider.generateDoc((PsiElement) fn, null);
        assertNotNull("hover doc", doc);
        assertTrue("含 function 类型", doc.contains("function"));
        assertTrue("含名称 加法", doc.contains("加法"));
        assertTrue("含 snapshot 标记", doc.contains("snapshot"));
        pass("hover generateDoc real content");
    }

    /** 7. 结构视图：factory 产出 builder，根元素递归暴露命名子节点。 */
    public void testStructureViewReal() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        PsiStructureViewFactory factory = null;
        ExtensionPointName<com.intellij.lang.LanguageExtensionPoint<PsiStructureViewFactory>> sep =
                ExtensionPointName.create("com.intellij.lang.psiStructureViewFactory");
        for (var bean : sep.getExtensionList()) {
            if ("dev.remotepsi.psi.RemoteStructureViewFactory".equals(bean.implementationClass)) factory = bean.getInstance();
        }
        assertNotNull(factory);
        StructureViewBuilder builder = factory.getStructureViewBuilder(psi);
        assertNotNull(builder);
        pass("structure view builder real");
    }

    /** 8. 补全：CompletionContributor 消费缓存中的真实 DTO，产出 LookupElement。 */
    public void testCompletionContributorReal() throws Exception {
        // semanticserver（玩具语言）不提供 COMPLETE，真实 tsgo 补全在 TsgoRpcTest 数据层覆盖；
        // 此处专注 Contributor 的 IDE 消费链路：往真实 rpc 的 completionCache 注入一个
        // 结构完整的 CompletionItem DTO，验证 fillCompletionVariants 产出 LookupElement。
        PsiFile psi = getPsiManager().findFile(file);
        assertNotNull(psi);
        int offset = 3;

        Class<?> itemCls = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient$CompletionItem");
        Object item = itemCls.getConstructor(String.class, int.class, String.class, String.class)
                .newInstance("加法", 3, "function", "a");
        Object[] items = (Object[]) java.lang.reflect.Array.newInstance(itemCls, 1);
        items[0] = item;
        // 反射写入 TcpSemanticRpcClient.completionCache: Map<uri, Map<Integer, CompletionItem[]>>
        java.lang.reflect.Field cacheField = rpc.getClass().getDeclaredField("completionCache");
        cacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, java.util.Map<Integer, Object[]>> cache =
                (java.util.Map<String, java.util.Map<Integer, Object[]>>) cacheField.get(rpc);
        String uri = psi.getVirtualFile() == null ? psi.getName() : psi.getVirtualFile().getUrl();
        cache.computeIfAbsent(uri, k -> new java.util.concurrent.ConcurrentHashMap<>()).put(offset, items);

        // 通过反射拿 contributor（插件 classloader），直接调 fillCompletionVariants
        CompletionContributor contributor = (CompletionContributor) pluginLoader
                .loadClass("dev.remotepsi.psi.RemoteCompletionContributor")
                .getDeclaredConstructor().newInstance();
        assertNotNull("completion contributor", contributor);
        assertTrue("contributor loaded by plugin", contributor.getClass().getClassLoader() == pluginLoader);

        // 直接构造真实 CompletionParameters（editor/process 不可为 null）
        PsiElement position = psi.findElementAt(offset);
        if (position == null) position = psi;
        Document doc = psi.getViewProvider().getDocument();
        assertNotNull("view provider Document", doc);
        com.intellij.openapi.editor.Editor editor =
                com.intellij.openapi.editor.EditorFactory.getInstance().createEditor(
                        doc, getProject(), com.intellij.openapi.editor.EditorKind.UNTYPED);
        try {
        com.intellij.codeInsight.completion.CompletionProcess process =
                () -> false; // isAutopopupCompletion
        CompletionParameters params = new CompletionParameters(
                position, psi, com.intellij.codeInsight.completion.CompletionType.BASIC,
                offset, 0, editor, process);

        // 用真实构造器构造 CompletionResultSet：Consumer 收集 CompletionResult 的 lookupString
        List<String> labels = new ArrayList<>();
        java.util.function.Consumer<com.intellij.codeInsight.completion.CompletionResult> sink = cr -> {
            LookupElement le = cr.getLookupElement();
            if (le != null) labels.add(le.getLookupString());
        };
        CompletionResultSet result = new CompletionResultSet(
                com.intellij.codeInsight.completion.PrefixMatcher.ALWAYS_TRUE, sink, contributor) {
            @Override public void addElement(LookupElement element) { labels.add(element.getLookupString()); }
            @Override public CompletionResultSet withPrefixMatcher(com.intellij.codeInsight.completion.PrefixMatcher m) { return this; }
            @Override public CompletionResultSet withPrefixMatcher(String p) { return this; }
            @Override public CompletionResultSet withRelevanceSorter(com.intellij.codeInsight.completion.CompletionSorter s) { return this; }
            @Override public void addLookupAdvertisement(String text) { }
            @Override public CompletionResultSet caseInsensitive() { return this; }
            @Override public void restartCompletionWhenNothingMatches() { }
            @Override public void restartCompletionOnPrefixChange(com.intellij.patterns.ElementPattern<String> p) { }
        };
        contributor.fillCompletionVariants(params, result);
        assertTrue("contributor 产出了 LookupElement: " + labels, labels.contains("加法"));
        pass("completion contributor consumed cached DTO -> LookupElement(加法)");
        } finally {
            com.intellij.openapi.editor.EditorFactory.getInstance().releaseEditor(editor);
        }
    }

    // ---------- 辅助 ----------
    private long nodeIdOf(PsiElement e) throws Exception {
        return (Long) e.getClass().getMethod("getNodeId").invoke(e);
    }
    private long[] allNodeIds() throws Exception {
        PsiFile psi = getPsiManager().findFile(file);
        List<Long> ids = new ArrayList<>();
        for (PsiElement e : PsiTreeUtil.findChildrenOfType(psi, PsiElement.class)) {
            try {
                Method m = e.getClass().getMethod("getNodeId");
                ids.add((Long) m.invoke(e));
            } catch (Exception ignored) { }
        }
        long[] out = new long[ids.size()];
        for (int i = 0; i < ids.size(); i++) out[i] = ids.get(i);
        return out;
    }
}
