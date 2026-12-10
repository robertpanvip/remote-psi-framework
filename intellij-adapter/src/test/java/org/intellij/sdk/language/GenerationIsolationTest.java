// 评审阶段 2：旧 PSI 与新 Snapshot 换代隔离。
//
// 用户锁定架构：PSI 不可变绑定——新一代 Snapshot 建新原生 PSI 树并 rebind，
// 旧 PsiFile 仍指向旧 Snapshot（userData/reader 不变），byNodeId 反查按
// (documentId, snapshotId) 隔离，只解析各自代的元素，绝不串代。
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.nativeast.NativeTreeIndexer;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.psi.RemotePsiContext;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Paths;

import static org.junit.Assert.*;

public class GenerationIsolationTest extends com.intellij.testFramework.fixtures.BasePlatformTestCase {

    private SnapshotReader open(String prop) throws Exception {
        String p = System.getProperty(prop);
        assertNotNull("need " + prop, p);
        return SnapshotReader.open(Paths.get(p));
    }

    /** 同一文档两代快照：旧 PSI 的 context/nodeId 归属旧代，反查按代隔离不串。 */
    public void testOldPsiStaysBoundToOldSnapshotAfterRebind() throws Exception {
        SnapshotReader gen1 = open("rpsi.test.snapshot");      // documentId=9002, snapshotId=88003
        SnapshotReader gen2 = open("rpsi.test.snapshot.gen2"); // documentId=9022, snapshotId=88023
        try {
            // 两份快照源码相同 → 节点数相同 → 可各自 attach。
            assertEquals("同源码节点数应相同", gen1.nodeTableCount, gen2.nodeTableCount);
            assertNotEquals("两代 snapshotId 必须不同", gen1.snapshotId, gen2.snapshotId);
            long rootId1 = gen1.root().nodeId();
            long rootId2 = gen2.root().nodeId();
            assertEquals("同源码根 nodeId 应相同", rootId1, rootId2);

            ByidTreeService service = new ByidTreeService();
            NativeAstBuilder builder = new NativeAstBuilder();

            // 第一代：建树 + 注上下文 + attach nodeId
            NativeBuildResult built1 = builder.buildFromSnapshot(getProject(), gen1.documentId, gen1, service);
            PsiFile file1 = built1.getPsiFile();
            RemotePsiContext.attach(file1, new RemotePsiContext(gen1, dev.remotepsi.psi.SemanticRpcClient.NOOP, gen1.documentId));
            NativeTreeIndexer.attach(file1, gen1);

            // 第二代：同文档换代 rebind（用 service.rebind；同 documentId 用 gen2 的 documentId 代表同一逻辑文档）
            NativeBuildResult built2 = builder.buildFromSnapshot(getProject(), gen2.documentId, gen2, service);
            PsiFile file2 = built2.getPsiFile();
            RemotePsiContext.attach(file2, new RemotePsiContext(gen2, dev.remotepsi.psi.SemanticRpcClient.NOOP, gen2.documentId));
            NativeTreeIndexer.attach(file2, gen2);
            service.rebind(gen2.documentId, file2, gen2);

            // 旧 file 的上下文仍指向旧 reader / 旧 snapshotId（不可变绑定）
            RemotePsiContext ctx1 = RemotePsiContext.ofFile(file1);
            assertNotNull("old file context present", ctx1);
            assertSame("old file still bound to old reader", gen1, ctx1.getReader());
            assertEquals("old file snapshotId unchanged", gen1.snapshotId, ctx1.getSnapshotId());
            assertEquals("old file nodeId unchanged", rootId1,
                    NativeTreeIndexer.nodeIdOf(file1));

            // 新 file 指向新 reader
            RemotePsiContext ctx2 = RemotePsiContext.ofFile(file2);
            assertNotNull("new file context present", ctx2);
            assertSame("new file bound to new reader", gen2, ctx2.getReader());

            // 反查按 (documentId, snapshotId) 隔离：旧代查旧代、新代查新代，互不串。
            com.intellij.psi.PsiElement oldEl = NativeTreeIndexer.elementOfNodeId(
                    gen1.documentId, gen1.snapshotId, rootId1);
            com.intellij.psi.PsiElement newEl = NativeTreeIndexer.elementOfNodeId(
                    gen2.documentId, gen2.snapshotId, rootId2);
            assertNotNull("old generation resolves", oldEl);
            assertNotNull("new generation resolves", newEl);
            assertSame("old generation resolves to old file", file1, oldEl.getContainingFile());
            assertSame("new generation resolves to new file", file2, newEl.getContainingFile());

            // 交叉代（用旧 snapshotId + 新 documentId）查不到 → 不串代
            assertNull("cross-generation lookup must not resolve",
                    NativeTreeIndexer.elementOfNodeId(gen2.documentId, gen1.snapshotId, rootId1));

            // byId 服务当前入口指向新树
            assertSame("byId bound to new tree", file2, service.file(gen2.documentId));
        } finally {
            gen1.close();
            gen2.close();
        }
    }

    /** unbind 联动清理：清掉该文档的反查表，旧/新代均不再可反查，避免陈旧元素泄漏。 */
    public void testUnbindCleansGenerationTables() throws Exception {
        SnapshotReader a = open("rpsi.test.snapshot");
        ByidTreeService service = new ByidTreeService();
        try {
            NativeBuildResult built = new NativeAstBuilder().buildFromSnapshot(
                    getProject(), a.documentId, a, service);
            PsiFile file = built.getPsiFile();
            long rootId = a.root().nodeId();
            NativeTreeIndexer.attach(file, a);
            assertNotNull("attached before unbind",
                    NativeTreeIndexer.elementOfNodeId(a.documentId, a.snapshotId, rootId));

            service.unbind(a.documentId);
            assertNull("after unbind lookup cleared",
                    NativeTreeIndexer.elementOfNodeId(a.documentId, a.snapshotId, rootId));
            assertEquals("byId unbound", 0, service.boundDocumentCount());
        } finally {
            a.close();
        }
    }
}
