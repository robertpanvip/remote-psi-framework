// 评审 P1-2 回归：Snapshot/PSI 节点数不符必须显式失败（不再静默降级为前序 index），
// 以及 byNodeId 反查表按 (documentId, snapshotId) 隔离，不跨文档覆盖。
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.nativeast.NativeAstBuilder;
import dev.remotepsi.nativeast.NativeBuildResult;
import dev.remotepsi.nativeast.NativeTreeIndexer;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.psi.RemoteFileType;
import dev.remotepsi.psi.RemoteLanguage;
import dev.remotepsi.reader.SnapshotReader;
import org.intellij.sdk.language.semantic.RealPsiByIdExecutor;

import java.nio.file.Paths;

import static org.junit.Assert.*;

public class NodeIdContractTest extends BasePlatformTestCase {

    private SnapshotReader open(String prop) throws Exception {
        String p = System.getProperty(prop);
        assertNotNull("need " + prop, p);
        return SnapshotReader.open(Paths.get(p));
    }

    /**
     * 生产路径：用 readerA 建一棵原生树（节点数 = A），再用节点数不同的 readerB
     * 调 NativeTreeIndexer.attach → 必须抛 IllegalStateException，消息带上下文。
     */
    public void testAttachRejectsNodeCountMismatchExplicitly() throws Exception {
        SnapshotReader a = open("rpsi.test.snapshot");
        SnapshotReader b = open("rpsi.test.snapshot.other");
        try {
            assertNotEquals("两份快照节点数必须不同（测试前置）",
                    a.nodeTableCount, b.nodeTableCount);

            // 用 a 正常建树（生产路径）
            NativeBuildResult built = new NativeAstBuilder().buildFromSnapshot(
                    getProject(), a.documentId, a, new ByidTreeService(), "doc-a.rpsi");
            PsiFile fileA = built.getPsiFile();

            // 用节点数不符的 b 去 attach → 显式失败
            try {
                NativeTreeIndexer.attach(fileA, b);
                fail("节点数不符必须抛异常，不能静默降级");
            } catch (IllegalStateException e) {
                String msg = e.getMessage();
                assertTrue("消息应含 node count mismatch: " + msg, msg.contains("node count mismatch"));
                assertTrue("应记录 snapshotNodes: " + msg, msg.contains("snapshotNodes="));
                assertTrue("应记录 psiNodes: " + msg, msg.contains("psiNodes="));
                assertTrue("应记录 documentId: " + msg, msg.contains("documentId="));
                assertTrue("应记录 snapshotId: " + msg, msg.contains("snapshotId="));
            }
        } finally {
            a.close();
            b.close();
        }
    }

    /** RealPsiByIdExecutor 生产路径同样显式拒绝数量不符。 */
    public void testExecutorRejectsNodeCountMismatchExplicitly() throws Exception {
        SnapshotReader a = open("rpsi.test.snapshot");
        SnapshotReader b = open("rpsi.test.snapshot.other");
        try {
            assertNotEquals(a.nodeTableCount, b.nodeTableCount);
            NativeBuildResult built = new NativeAstBuilder().buildFromSnapshot(
                    getProject(), a.documentId, a, new ByidTreeService(), "doc-a.rpsi");
            PsiFile fileA = built.getPsiFile();

            try {
                new RealPsiByIdExecutor(fileA, e -> new com.intellij.psi.PsiReference[0], b);
                fail("executor 构造时节点数不符必须抛异常");
            } catch (IllegalStateException e) {
                assertTrue("应记录 Snapshot/PSI 节点数: " + e.getMessage(),
                        e.getMessage().contains("node count mismatch"));
            }
        } finally {
            a.close();
            b.close();
        }
    }

    /**
     * 测试路径（无 reader）保留恒等 index 降级，旧行为零回归。
     * 用 buildFromProtocol 建一棵空协议树（该路径天然无 Snapshot reader）。
     */
    public void testNoReaderPathKeepsIdentityIds() throws Exception {
        String proto = "SRC\teA==\nEVT\tSTART\tSIMPLE_FILE\t0\t1\nEVT\tEND\tSIMPLE_FILE\t0\t1\n";
        NativeBuildResult built = new NativeAstBuilder().buildFromProtocol(
                getProject(), 99001L, proto, new ByidTreeService(), "t.rpsi");
        PsiFile file = built.getPsiFile();
        // 无 reader：externalIds 应为前序 index，root id = 0，usesNodeId=false
        RealPsiByIdExecutor exec = new RealPsiByIdExecutor(file, e -> new com.intellij.psi.PsiReference[0]);
        assertEquals("无 Snapshot 时 root id = 0", 0L, exec.boundRootId());
        assertFalse("无 Snapshot 不启用 nodeId", exec.usesNodeId());
    }

    /** byNodeId 反查表按 document 清理：clear(documentId) 只清该文档。 */
    public void testClearByDocumentIsolates() throws Exception {
        SnapshotReader a = open("rpsi.test.snapshot");
        try {
            NativeBuildResult built = new NativeAstBuilder().buildFromSnapshot(
                    getProject(), a.documentId, a, new ByidTreeService(), "doc-a.rpsi");
            PsiFile file = built.getPsiFile();
            long rootId = a.root().nodeId();
            NativeTreeIndexer.attach(file, a);
            assertNotNull("attach 后可反查", NativeTreeIndexer.elementOfNodeId(
                    a.documentId, a.snapshotId, rootId));

            NativeTreeIndexer.clear(a.documentId);
            assertNull("清理后该文档反查为空", NativeTreeIndexer.elementOfNodeId(
                    a.documentId, a.snapshotId, rootId));
        } finally {
            a.close();
        }
    }
}
