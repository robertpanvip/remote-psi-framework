package dev.remotepsi.psi;

import com.intellij.lang.ASTNode;
import com.intellij.lang.FileASTNode;
import com.intellij.lang.folding.FoldingBuilder;
import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiManager;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;

/**
 * Phase 9 第二阶段：正式 {@link RemoteAstNode} 端到端验证（真实 IDEA 2026.2）。
 *
 * <p>覆盖 docs/10 §6.4 的三个前置条件：
 * <ol>
 *   <li>PSI 节点级映射（getPsi() 返回本节点，非文件根）；</li>
 *   <li>对象缓存 + 换代作废（同代同节点同一对象，不同 factory 不复用）；</li>
 *   <li>FoldingBuilderEx 端到端 + VFS 绑定文件的智能指针重测。</li>
 * </ol>
 *
 * <p>同时守住红线：{@code getNode()} 仍强断言为 null（Light PSI 契约，不因新实现而改动）。
 */
public class RemoteAstNodeTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");

    private SnapshotReader reader;
    private RemotePsiFile remoteFile;
    private RemotePsiFactory factory;
    private RemoteLanguage lang;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        reader = SnapshotReader.open(Path.of(SNAP));
        lang = RemoteLanguage.getInstance("remotepsi.test", "test-engine");
        factory = new RemotePsiFactory(getPsiManager(), lang, reader,
                SemanticRpcClient.NOOP, "integration.rpsi", null);
        remoteFile = factory.getFile();
    }

    @Override
    protected void tearDown() throws Exception {
        if (reader != null) reader.close();
        super.tearDown();
    }

    private static void pass(String m) { System.out.println("[ASTNODE] " + m); }

    /** 1. 节点级 PSI 映射：非根节点的 getPsi() 返回自身 PSI，不再是文件根。 */
    @Test
    public void testNodeLevelPsiMapping() {
        List<SnapshotReader.NodeView> kids = reader.children(reader.root().index());
        assertFalse("snapshot root must have children", kids.isEmpty());
        SnapshotReader.NodeView child = kids.get(0);
        ASTNode ast = factory.getAstNode(child);
        assertTrue("non-root node is RemoteAstNode", ast instanceof RemoteAstNode);
        assertSame("getPsi() maps to this node's PSI element",
                factory.create(child, remoteFile), ast.getPsi());
        assertTrue("PSI element is not the file root", ast.getPsi() != remoteFile);
        pass("node-level PSI mapping (getPsi() returns own element, not file root)");
    }

    /** 2. 对象身份缓存：同代同节点同一 ASTNode；根节点为 FileASTNode。 */
    @Test
    public void testAstNodeIdentityCache() {
        ASTNode a = factory.getAstNode(reader.root());
        ASTNode b = factory.getAstNode(reader.root());
        assertSame("same (snapshotId,nodeId) returns same ASTNode", a, b);
        assertTrue("root node is FileASTNode", a instanceof FileASTNode);

        SnapshotReader.NodeView kid = reader.children(reader.root().index()).get(0);
        ASTNode c = factory.getAstNode(kid);
        ASTNode d = factory.getAstNode(kid);
        assertSame("child ASTNode cached", c, d);
        assertTrue("cachedAstNodeCount >= 2", factory.cachedAstNodeCount() >= 2);
        pass("ASTNode identity cache (root=FileASTNode, children cached)");
    }

    /** 3. 换代作废：不同 factory（不同代）不复用 ASTNode，旧代整棵随 factory 作废。 */
    @Test
    public void testGenerationInvalidation() throws Exception {
        ASTNode oldRoot = factory.getFileAstNode();
        SnapshotReader reader2 = SnapshotReader.open(Path.of(SNAP));
        RemotePsiFactory factory2 = new RemotePsiFactory(getPsiManager(), lang, reader2,
                SemanticRpcClient.NOOP, "integration.rpsi", null);
        try {
            ASTNode newRoot = factory2.getFileAstNode();
            assertTrue("old root is RemoteFileAstNode", oldRoot instanceof RemoteFileAstNode);
            assertTrue("new root is RemoteFileAstNode", newRoot instanceof RemoteFileAstNode);
            assertNotSame("different generation must not share ASTNode", oldRoot, newRoot);
            assertEquals("same ABI text across generations",
                    oldRoot.getText(), newRoot.getText());
            pass("generation invalidation (old/new factory never share ASTNode)");
        } finally {
            reader2.close();
        }
    }

    /** 4. 只读契约：修改类操作全部拒绝（编辑走 Document → Go 重解析 → 换代）。 */
    @Test
    public void testImmutableMutations() {
        ASTNode node = factory.getAstNode(reader.root());
        try { node.addChild(node); fail("addChild must be rejected"); }
        catch (IncorrectOperationException expected) { }
        try { node.replaceChild(node, node); fail("replaceChild must be rejected"); }
        catch (IncorrectOperationException expected) { }
        try { node.removeChild(node); fail("removeChild must be rejected"); }
        catch (IncorrectOperationException expected) { }
        pass("immutable mutations rejected (addChild/replaceChild/removeChild)");
    }

    /** 5. 折叠端到端：FoldingBuilderEx 吃 PsiElement（不碰 getNode()），影子 ASTNode 构造 Descriptor。 */
    @Test
    public void testFoldingBuilderEndToEnd() {
        // 红线守住：getNode() 仍为 null，不因折叠实现而改动。
        assertNull("getNode() stays null (Light PSI contract)", remoteFile.getNode());

        FoldingBuilder builder = new RemoteFoldingBuilder();
        assertTrue("builder is FoldingBuilderEx (bypasses getNode())",
                builder instanceof com.intellij.lang.folding.FoldingBuilderEx);

        // 显式入口拿影子 FileASTNode，构造 FoldingDescriptor（docs/10 §6.1 兼容路径）。
        FileASTNode shadow = remoteFile.getRemoteFileNode();
        assertNotNull("shadow FileASTNode available", shadow);
        FoldingDescriptor d = new FoldingDescriptor(shadow, shadow.getTextRange());
        assertEquals("descriptor range matches shadow node",
                shadow.getTextRange(), d.getRange());
        assertSame("descriptor.getPsi() maps to file root", remoteFile, d.getElement().getPsi());
        pass("FoldingDescriptor built from shadow ASTNode (no getNode() involvement)");
    }

    /** 6. VFS 绑定文件的智能指针重测（docs/10 §6.3 第二阶段待办）。
     *  必须走真实 VFS + RemotePsiBridge + PsiManager.findFile——手工 LightVirtualFile
     *  不会让平台建立 ViewProvider 关联，智能指针的 findViewProvider 会抛 NPE。 */
    @Test
    public void testSmartPointerOnVfsBoundFile() throws Exception {
        java.nio.file.Path path = java.nio.file.Files.createTempFile("phase9b-bound-", ".rpsi");
        com.intellij.openapi.vfs.VirtualFile vf =
                com.intellij.openapi.vfs.LocalFileSystem.getInstance()
                        .refreshAndFindFileByNioFile(path);
        assertNotNull("physical VFS file", vf);
        // 插件类由 PluginClassLoader 加载，测试类由 PathClassLoader 加载——
        // 静态类型直接引用会 CCE（两个同名类不同 loader），按 VfsPluginTest 用反射。
        ClassLoader pluginLoader = com.intellij.ide.plugins.PluginManagerCore
                .getPlugin(com.intellij.openapi.extensions.PluginId.getId("dev.remotepsi.runtime"))
                .getPluginClassLoader();
        Class<?> bridgeClass = pluginLoader.loadClass("dev.remotepsi.psi.RemotePsiBridge");
        Object bridge = getProject().getService(bridgeClass);
        assertNotNull("bridge service from plugin loader", bridge);
        Object pluginReader = null;
        try {
            Object noop = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient")
                    .getField("NOOP").get(null);
            Class<?> rpcClass = pluginLoader.loadClass("dev.remotepsi.psi.SemanticRpcClient");
            Class<?> readerClass = pluginLoader.loadClass("dev.remotepsi.reader.SnapshotReader");
            // reader 必须也由 plugin loader 构造（bind 参数是 plugin 侧的 SnapshotReader 类型）。
            pluginReader = readerClass.getMethod("open", java.nio.file.Path.class)
                    .invoke(null, java.nio.file.Path.of(SNAP));
            bridgeClass.getMethod("bind", com.intellij.openapi.vfs.VirtualFile.class,
                    readerClass, rpcClass).invoke(bridge, vf, pluginReader, noop);

            PsiElement bound = getPsiManager().findFile(vf);
            assertNotNull("PsiManager.findFile via VFS binding", bound);
            assertEquals("bound file has our language", "RemotePSI",
                    bound.getLanguage().getID());

            SmartPointerManager mgr = SmartPointerManager.getInstance(getProject());
            SmartPsiElementPointer<PsiElement> ptr = mgr.createSmartPsiElementPointer(bound);
            assertNotNull("smart pointer created on VFS-bound file", ptr);
            assertEquals("pointer resolves to bound file", bound, ptr.getElement());
            pass("smart pointer works on VFS-bound file (view provider present)");
        } finally {
            bridgeClass.getMethod("unbind", com.intellij.openapi.vfs.VirtualFile.class)
                    .invoke(bridge, vf);
            if (pluginReader != null) {
                pluginReader.getClass().getMethod("close").invoke(pluginReader);
            }
            java.nio.file.Files.deleteIfExists(path);
        }
    }

    /** 7. LighterAST 补全：getLighterAST() 不再返回 null，轻量树结构直读 Snapshot（Phase 9 第三阶段）。 */
    @Test
    public void testLighterAstBackedBySnapshot() {
        FileASTNode shadow = remoteFile.getRemoteFileNode();
        assertNotNull("shadow FileASTNode", shadow);
        com.intellij.lang.LighterAST lighter = shadow.getLighterAST();
        assertNotNull("getLighterAST() no longer null", lighter);

        com.intellij.lang.LighterASTNode root = lighter.getRoot();
        assertNotNull("lighter root", root);
        assertEquals("lighter root offset = ABI root offset",
                reader.root().startUtf16(), root.getStartOffset());
        assertEquals("lighter root end = ABI root end",
                reader.root().endUtf16(), root.getEndOffset());

        List<com.intellij.lang.LighterASTNode> kids = lighter.getChildren(root);
        assertFalse("lighter root has children", kids.isEmpty());
        com.intellij.lang.LighterASTNode kid = kids.get(0);
        assertSame("lighter getParent roundtrips", root, lighter.getParent(kid));
        assertTrue("lighter child is LighterASTTokenNode",
                kid instanceof com.intellij.lang.LighterASTTokenNode);
        assertEquals("lighter child text from Snapshot",
                reader.textOf(reader.children(reader.root().index()).get(0)),
                ((com.intellij.lang.LighterASTTokenNode) kid).getText().toString());

        // 同一文件的轻量树复用同一实例（volatile 缓存）。
        assertSame("lighter AST cached per file node", lighter, shadow.getLighterAST());
        pass("LighterAST backed by Snapshot (root/parent/children + non-null)");
    }

    /** 8. findChildByType 的 anchor 语义：从 anchor 之后开始找（之前被简化忽略）。 */
    @Test
    public void testFindChildByTypeAnchorSemantics() {
        // snapshot-5001: idx2 (PARAM_LIST) 有两个同类型 type=4 的孩子 idx3/idx4。
        SnapshotReader.NodeView paramList = reader.nodeAt(2);
        ASTNode plNode = factory.getAstNode(paramList);
        List<ASTNode> kids = List.of(plNode.getChildren(null));
        assertEquals("param list has two children", 2, kids.size());
        ASTNode first = kids.get(0), second = kids.get(1);
        com.intellij.psi.tree.IElementType t = first.getElementType();
        assertEquals("both children share type", t, second.getElementType());

        // anchor = 第一个孩子：只能命中它之后的第二个，绝不返回 anchor 自己。
        ASTNode afterAnchor = plNode.findChildByType(t, first);
        assertSame("anchor-exclusive search returns the later sibling", second, afterAnchor);
        // anchor = 第二个（最后一个）：之后再无同类型 → null。
        assertNull("no match after last anchor", plNode.findChildByType(t, second));
        // anchor = null：从头找，命中第一个。
        assertSame("null anchor searches from head", first, plNode.findChildByType(t, null));
        pass("findChildByType anchor semantics (exclusive from anchor, null from head)");
    }
}
