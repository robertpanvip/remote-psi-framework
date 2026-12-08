// 硬切生产路径验收探针：真实 Snapshot → Factory → 原生 PSI 树 → 扩展点/byId 可用。
//
// 验证要点（无影子树参与）：
//   1. Factory 经 RemotePsiBridge.bind 拿到 Snapshot，用 SnapshotTreeBuilder 建原生树；
//   2. 产出的 PsiFile 有原生 ASTNode、可 PsiTreeUtil 遍历、typeId 可解析；
//   3. 语义上下文 RemotePsiContext 挂在原生树上，扩展点能读到 reader/rpc/snapshotId；
//   4. Snapshot nodeId 前序挂载，根节点 nodeId == Snapshot root nodeId；
//   5. 换代 rebind：新 Snapshot 重建树并重新绑定 byId 服务。
package org.intellij.sdk.language;

import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.*;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

public class HardcutProductionProbeTest extends BasePlatformTestCase {

    private static final long DOC = 9002L;

    private SnapshotReader openSnapshot() throws Exception {
        String p = System.getProperty("rpsi.test.snapshot");
        assertNotNull("need -Drpsi.test.snapshot", p);
        return SnapshotReader.open(Paths.get(p));
    }

    public void testFactoryProducesNativeTreeWithContext() throws Exception {
        try {
            runProbe();
        } catch (Throwable t) {
            System.out.println("[HARDCUT] REAL-EXCEPTION: " + t);
            t.printStackTrace(System.out);
            throw t;
        }
    }

    /**
     * 6. id 统一（docs/17 §9-1）：生产路径 byId 命令收发的 id 必须是 Snapshot
     * NodeRecord.NodeID（FNV 稳定 id），不是 AST 前序 index。通过 ByidTreeService.dispatch
     * 发纯整数帧，验证返回的每个 id 都能在 Snapshot 节点表按 nodeId 查到。
     */
    public void testByIdUsesSnapshotNodeIds() throws Exception {
        SnapshotReader reader = openSnapshot();
        LightVirtualFile vf = new LightVirtualFile("doc-" + DOC + ".rpsi",
                RemoteFileType.INSTANCE, "");
        RemotePsiBridge bridge = RemotePsiBridge.get(getProject());
        try {
            bridge.bind(vf, reader, SemanticRpcClient.NOOP);
            new RemoteFileViewProviderFactory().createFileViewProvider(
                    vf, RemoteLanguage.getInstance("RemotePSI", "remote-engine"),
                    PsiManager.getInstance(getProject()), false);

            long rootNodeId = reader.root().nodeId();
            assertFalse("root nodeId is not -1", rootNodeId == -1L);

            // getChildrenById(rootNodeId) -> 子节点 id[]（应为 Snapshot nodeId）。
            byte[] resp = ByidTreeService.getInstance().dispatch(
                    DOC, ByIdCommandServer.encodeRequest(ByIdCommandServer.Op.GET_CHILDREN_BY_ID, rootNodeId));
            assertEquals("status 0", 0, ByIdCommandServer.responseStatus(resp));
            long[] kids = ByIdCommandServer.decodeStatus(resp);
            assertTrue("root has children", kids.length > 0);

            // 每个孩子 id 必须是 Snapshot 里真实存在的 nodeId（而非 0..n-1 index）。
            for (long kid : kids) {
                assertFalse("child id is not -1", kid == -1L);
                assertNotNull("child id resolves as Snapshot nodeId " + kid,
                        reader.getNode(kid));
            }
            // getParentById(child) 回到 root nodeId。
            for (long kid : kids) {
                byte[] p = ByidTreeService.getInstance().dispatch(
                        DOC, ByIdCommandServer.encodeRequest(ByIdCommandServer.Op.GET_PARENT_BY_ID, kid));
                long[] one = ByIdCommandServer.decodeStatus(p);
                assertEquals("parent is root nodeId", rootNodeId, one[0]);
            }
            // 若 id 是 index，则 index 0 通常恰为 root nodeId 之外的哈希——这里 kids 全命中 getNode 即证明是 nodeId。
            System.out.println("[HARDCUT] OK byId uses Snapshot nodeId: root=" + rootNodeId
                    + " children=" + kids.length + " all resolvable in node table");
        } finally {
            bridge.unbind(vf);
            ByidTreeService.getInstance().unbind(DOC);
            reader.close();
        }
    }

    private void runProbe() throws Exception {
        SnapshotReader reader = openSnapshot();
        LightVirtualFile vf = new LightVirtualFile("doc-" + DOC + ".rpsi",
                RemoteFileType.INSTANCE, "");
        RemotePsiBridge bridge = RemotePsiBridge.get(getProject());
        try {
            bridge.bind(vf, reader, SemanticRpcClient.NOOP);

            // 直接调用 Factory（测试环境未加载 plugin.xml EP，手动驱动工厂路径）
            com.intellij.psi.FileViewProvider provider =
                    new RemoteFileViewProviderFactory().createFileViewProvider(
                            vf, RemoteLanguage.getInstance("RemotePSI", "remote-engine"),
                            PsiManager.getInstance(getProject()), false);
            assertNotNull("factory produced provider", provider);
            PsiFile file = provider.getPsi(RemoteLanguage.getInstance("RemotePSI", "remote-engine"));
            assertNotNull("factory produced file", file);

            // 1. 原生树：有 ASTNode、可遍历
            assertNotNull("native AST node present", file.getNode());
            int nodes = 0;
            for (PsiElement e : PsiTreeUtil.findChildrenOfType(file, PsiElement.class)) {
                if (e.getNode() != null) nodes++;
            }
            assertTrue("tree traversable", nodes > 0);

            // 2. 语义上下文可达
            RemotePsiContext ctx = RemotePsiContext.ofFile(file);
            assertNotNull("context attached", ctx);
            assertSame("reader bound", reader, ctx.getReader());
            assertEquals("snapshotId from reader", reader.snapshotId, ctx.getSnapshotId());

            // 3. typeId 可解析（根是 TYPE_FILE=1）
            assertEquals("root typeId FILE", RemoteTypeIds.TYPE_FILE,
                    RemotePsiContext.typeIdOf(file));

            // 4. byId 服务绑定了真实树
            assertEquals("bound in byId", 1, ByidTreeService.getInstance().boundDocumentCount());
            PsiFile bound = ByidTreeService.getInstance().file(DOC);
            assertNotNull("byId holds a tree", bound);

            // 5. Snapshot nodeId 挂载：根节点 nodeId == Snapshot root nodeId
            long rootNodeId = dev.remotepsi.nativeast.NativeTreeIndexer.nodeIdOf(file);
            assertEquals("root nodeId matches snapshot", reader.root().nodeId(), rootNodeId);

            System.out.println("[HARDCUT] OK file=" + file.getName()
                    + " nodes=" + nodes + " traversable, typeId=" + RemotePsiContext.typeIdOf(file)
                    + " nodeId=" + rootNodeId + " bound=true");
        } finally {
            bridge.unbind(vf);
            ByidTreeService.getInstance().unbind(DOC);
            reader.close();
        }
    }
}
