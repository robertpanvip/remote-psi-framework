package dev.remotepsi.psi;

import com.intellij.lang.folding.FoldingDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiManager;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import com.intellij.psi.impl.source.tree.SharedImplUtil;
import com.intellij.psi.impl.source.tree.TreeUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.util.IncorrectOperationException;
import dev.remotepsi.reader.SnapshotReader;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Phase 9 第一阶段：ASTNode 平台契约核对（真实 IntelliJ 2026.2 平台运行）。
 *
 * <p>目的：用只读 {@link ProbeAstNode}（implements ASTNode，不继承任何平台内部类）
 * 逐项探测平台高频入口对外部 ASTNode 实现的真实要求，产出"兼容矩阵"。
 * 与 Phase 4 门控同一原则：先验证能力，再宣称支持。
 *
 * <p>静态反汇编证据（docs/10 已记录）：
 * <ul>
 *   <li>FoldingDescriptor：内部零 cast，只调 getText()/getPsi() → 预期兼容；</li>
 *   <li>SharedImplUtil.getParent/findFileElement：checkcast TreeElement/FileASTNode → 预期 CCE；</li>
 *   <li>TreeUtil：14 处 cast 内部树类型 → 预期 CCE；</li>
 *   <li>智能指针包：无内部树类型 cast → 预期兼容（动态验证）。</li>
 * </ul>
 *
 * <p>断言语义：每个用例断言"平台实际行为与静态分析预期一致"。
 * 若平台行为漂移（例如某入口突然不再 cast），测试失败提醒我们更新矩阵。
 * 兼容矩阵逐条打印在测试输出（[CONTRACT] 行），作为 docs/10 的证据源。
 */
public class AstNodeContractTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");

    private SnapshotReader reader;
    private RemotePsiFile remoteFile;
    private RemotePsiFactory factory;
    private ProbeAstNode probe;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        PsiManager psiManager = getPsiManager();
        Project project = getProject();
        assertNotNull("real PsiManagerImpl must exist", psiManager);
        assertNotNull("real Project must exist", project);

        reader = SnapshotReader.open(Path.of(SNAP));
        RemoteLanguage lang = RemoteLanguage.getInstance("remotepsi.test", "test-engine");
        factory = new RemotePsiFactory(psiManager, lang, reader,
                SemanticRpcClient.NOOP, "integration.rpsi", null);
        remoteFile = factory.getFile();
        probe = new ProbeAstNode(reader, reader.root(), lang, remoteFile);
    }

    @Override
    protected void tearDown() throws Exception {
        if (reader != null) reader.close();
        super.tearDown();
    }

    /**
     * 观测平台行为并断言与静态分析预期一致。
     * contract 取值: OK / CCE / REJECTED / OTHER:详情；expected="ANY" 表示
     * 先观察记录（契约尚未固化，用于首轮探测）。
     */
    private void contract(String label, String expected, Callable<Object> op) {
        String observed;
        try {
            Object result = op.call();
            observed = "OK" + (result != null ? "" : "(null)");
        } catch (ClassCastException e) {
            observed = "CCE:" + e.getMessage();
        } catch (IncorrectOperationException e) {
            observed = "REJECTED";
        } catch (Throwable t) {
            observed = "OTHER:" + t.getClass().getSimpleName() + ":" + t.getMessage();
        }
        System.out.println("[CONTRACT] " + label + " | expected=" + expected + " | observed=" + observed);
        if ("ANY".equals(expected)) return;
        assertTrue("契约漂移: " + label + " 预期 " + expected + " 实测 " + observed,
                observed.startsWith(expected) || observed.startsWith(expected + ":"));
    }

    @Test
    public void testFoldingDescriptorAcceptsExternalAstNode() {
        // FoldingDescriptor 构造器 checkNotNull(ASTNode)（R24 已实测），
        // 内部（反汇编）只调 getText()/getPsi()，无内部树类型 cast。
        // 注：单参构造 FoldingDescriptor(ASTNode) 已在 2026.2 移除（API 演进，非兼容性问题）。
        contract("FoldingDescriptor(node,range) construct", "OK",
                () -> new FoldingDescriptor(probe, probe.getTextRange()));
        final FoldingDescriptor d = new FoldingDescriptor(probe, probe.getTextRange());
        contract("FoldingDescriptor.getRange()", "OK", d::getRange);
        contract("FoldingDescriptor.getGroup()", "OK", d::getGroup);
    }

    @Test
    public void testSmartPointerAcceptsExternalAstNode() {
        // 2026.2 SmartPointerManager 已移除 createSmartASTNodePointer（ASTNode 指针 API 消失），
        // 只剩 PsiElement 指针。本轮先观察：独立构造（未绑定 VFS/ViewProvider）的
        // RemotePsiFile 在指针路径的表现；Phase 9 第二阶段用 VFS 绑定文件重测固化。
        contract("createSmartPsiElementPointer(remoteFile, unbound)", "ANY", () ->
                SmartPointerManager.getInstance(getProject()).createSmartPsiElementPointer(remoteFile));
    }

    @Test
    public void testSharedImplUtilCastsToInternalTreeElement() {
        // 反汇编机制（2026.2 实测确认）：SharedImplUtil 内部用 instanceof 防御而非裸 cast——
        //   getParent: node.getTreeParent() → SourceTreeToPsiMap.treeElementToPsi（instanceof TreeElement，非内部实现返回 null）
        //   findFileElement: TreeUtil.findTopmostParent（纯接口遍历）→ instanceof FileASTNode 防御 → null
        // 结论：外部 ASTNode 经过 SharedImplUtil 不会崩溃，但得到静默 null——
        // 平台"AST 视图"对外部实现是空视图。此类入口是 ASTWrapperPsiElement 基座，
        // 我们走 LightElement 不经过它们；影子 ASTNode 不得依赖这些工具。
        contract("SharedImplUtil.getParent(root)", "OK", () -> SharedImplUtil.getParent(probe));
        SnapshotReader.NodeView kid = reader.children(reader.root().index()).get(0);
        ProbeAstNode childNode = new ProbeAstNode(reader, kid,
                RemoteLanguage.getInstance("remotepsi.test", "test-engine"), remoteFile);
        contract("SharedImplUtil.getParent(child)", "OK", () -> SharedImplUtil.getParent(childNode));
        contract("SharedImplUtil.findFileElement(node)", "OK", () -> SharedImplUtil.findFileElement(probe));
    }

    @Test
    public void testTreeUtilMixedContract() {
        // 反汇编机制：findFirstLeaf 用 instanceof LeafElement 判定叶子——外部实现
        // 不 instanceof 内部类，叶子递归终止时静默返回 null（checkcast null 通过）。
        // findTopmostParent/findCommonParent 只调接口方法，真兼容（返回本节点）。
        contract("TreeUtil.findFirstLeaf(node)", "OK", () -> TreeUtil.findFirstLeaf(probe));
        contract("TreeUtil.findTopmostParent(node)", "OK", () -> {
            assertEquals(probe, TreeUtil.findTopmostParent(probe));
            return probe;
        });
        contract("TreeUtil.findCommonParent(node,node)", "OK", () ->
                TreeUtil.findCommonParent(probe, probe));
    }

    @Test
    public void testUserDataContract() {
        Key<String> k = Key.create("remotepsi.probe.userData");
        Key<String> ck = Key.create("remotepsi.probe.copyable");
        contract("putUserData/getUserData roundtrip", "OK", () -> {
            probe.putUserData(k, "v1");
            return probe.getUserData(k);
        });
        contract("putCopyableUserData/getCopyableUserData roundtrip", "OK", () -> {
            probe.putCopyableUserData(ck, "c1");
            return probe.getCopyableUserData(ck);
        });
        assertEquals("v1", probe.getUserData(k));
        assertEquals("c1", probe.getCopyableUserData(ck));
    }

    @Test
    public void testPsiBindingContract() {
        contract("node.getPsi() returns bound psi", "OK", () -> {
            assertEquals(remoteFile, probe.getPsi());
            return remoteFile;
        });
        contract("node.getPsi(RemotePsiFile.class)", "OK", () -> {
            assertEquals(remoteFile, probe.getPsi(RemotePsiFile.class));
            return remoteFile;
        });
    }

    @Test
    public void testTreeStructureFromAbi() {
        // 影子树结构与 SnapshotReader 直接读取一致（同一 ABI，零 IPC）。
        List<SnapshotReader.NodeView> kids = reader.children(reader.root().index());
        contract("getTreeParent() null for root", "OK", probe::getTreeParent);
        contract("getFirstChildNode() matches ABI", "OK", () -> {
            com.intellij.lang.ASTNode c = probe.getFirstChildNode();
            assertNotNull(c);
            return c;
        });
        if (kids.size() > 1) {
            assertNotNull("sibling chain must mirror ABI", probe.getFirstChildNode().getTreeNext());
        }
        contract("findLeafElementAt consistent with reader", "OK", () -> {
            // 行为一致性而非命中假设：probe 与 reader 直读结果必须一致
            SnapshotReader.NodeView expect = reader.findElementAt(9);
            com.intellij.lang.ASTNode got = probe.findLeafElementAt(9);
            assertEquals(expect != null, got != null);
            return got != null ? got : "(both null)";
        });
    }

    @Test
    public void testMutationContractRejected() {
        // 只读契约：修改类操作全部拒绝（编辑走 Document → Go 重解析 → 换代）。
        contract("addChild rejected", "REJECTED", () -> {
            probe.addChild(probe);
            return null;
        });
        contract("replaceChild rejected", "REJECTED", () -> {
            probe.replaceChild(probe, probe);
            return null;
        });
        contract("removeChild rejected", "REJECTED", () -> {
            probe.removeChild(probe);
            return null;
        });
        contract("copyElement rejected", "REJECTED", probe::copyElement);
        contract("clone rejected", "REJECTED", () -> probe.clone());
    }
}
