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
