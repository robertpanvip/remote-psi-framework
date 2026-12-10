// 评审阶段 3：原生 AST 换代会话（真实增量编辑）实测。
//
// 覆盖评审清单：
//   - Go 增量解析发布新 Snapshot（预生成 v1/v2/v3 多版本快照，模拟 Go 换代产物）
//   - JVM 原生 AST 换代（buildFromSnapshot 重建 + ByidTreeService 原子 rebind）
//   - DocumentVersion 一致性（dv 单调递增，版本闸门只接受 == 当前 dv）
//   - 快速连续编辑 / 乱序结果丢弃（过期结果不覆盖新版本）
//   - 旧 PSI 继续绑定旧 Snapshot（不可变绑定，(docId, snapshotId) 隔离不串代）
//   - 撤销/重做语义（dv 单调递增，文本回退只触发新一轮换代，不回退版本）
//   - 只读模式（无 executor：编辑进 DIRTY，不发请求）
//   - GenerationListener 换代回调 + isSemanticStale 版本校验
package org.intellij.sdk.language;

import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.psi.ByidTreeService;
import dev.remotepsi.psi.NativePsiSession;
import dev.remotepsi.psi.RemotePsiContext;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class NativePsiSessionTest extends BasePlatformTestCase {
    private static final String SNAP_DIR = System.getProperty("remote.psi.snapshot.dir",
            "/workspace/remote-psi/integration/snapshots/consistency");
    private static final long DOC = 9000L;
    private static final long SNAP_V1 = 9001L, SNAP_V2 = 9002L, SNAP_V3 = 9003L;

    private int checkCount = 0;
    private void pass(String label) { checkCount++; System.out.println("  PASS  " + label); }

    private Path pathOf(long id) { return Path.of(SNAP_DIR, "snapshot-" + id + ".bin"); }

    /** 可编程 executor：记录请求，结果由测试手动投递（控制乱序/延迟/快速连续）。 */
    private static final class MockParser implements NativePsiSession.ParseExecutor {
        final List<long[]> requests = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        @Override public void requestParse(long docId, long dv, String text) {
            requests.add(new long[]{docId, dv});
            texts.add(text);
        }
    }

    private NativePsiSession newSession(MockParser parser, ByidTreeService svc) {
        return new NativePsiSession(DOC, getProject(), null, svc, parser);
    }

    private SnapshotReader open(long id) throws Exception {
        return SnapshotReader.open(pathOf(id));
    }

    // A. 初始绑定原生 AST：dv=1、generation=0、CURRENT、PsiFile 已挂载上下文。
    public void testA_BindInitialNativeAst() throws Exception {
        MockParser p = new MockParser();
        ByidTreeService svc = new ByidTreeService();
        NativePsiSession s = newSession(p, svc);
        try (SnapshotReader v1 = open(SNAP_V1)) {
            PsiFile file = s.bindInitial(v1);
            assertNotNull(file);
            assertEquals(SNAP_V1, s.currentSnapshotId());
            assertEquals(1, s.documentVersion());
            assertEquals(0, s.psiGeneration());
            assertEquals(NativePsiSession.State.CURRENT, s.state());
            assertSame(file, s.currentFile());
            assertEquals(SNAP_V1, s.snapshotIdOf(file));
            assertEquals(SNAP_V1, RemotePsiContext.of(file).getSnapshotId());
            assertSame(file, svc.file(DOC));
            pass("A: 初始绑定原生 AST（当前代 = v1，byId 指向新树）");
        }
    }

    // B/C. 编辑后 dv++，新 Snapshot 未返回时旧 PSI 不污染。
    public void testBC_EditKeepsOldPsiBoundToOldSnapshot() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1)) {
            PsiFile oldFile = s.bindInitial(v1);
            long dv = s.onDocumentEdited("func sum(m, n) { return m; }");
            assertEquals(2, dv);
            assertEquals(NativePsiSession.State.PARSING, s.state());
            assertEquals(1, p.requests.size());
            assertEquals(DOC, p.requests.get(0)[0]);
            assertEquals(2, p.requests.get(0)[1]); // 请求携带 dv
            // 旧 PSI 仍绑定旧 Snapshot（内容/身份不变）
            assertSame(oldFile, s.currentFile());
            assertEquals(SNAP_V1, s.snapshotIdOf(oldFile));
            assertTrue(oldFile.getText().contains("add"));
            pass("B/C: 编辑后旧 PSI 仍读旧 Snapshot（dv=2，旧树不污染）");
        }
    }

    // D/E/F. 新 Snapshot 返回 → 换代 → 新查询读新树，旧 PSI 读旧树，byId 指向新树。
    public void testDEF_SwitchBoundaryAndGenerationIsolation() throws Exception {
        MockParser p = new MockParser();
        ByidTreeService svc = new ByidTreeService();
        NativePsiSession s = newSession(p, svc);
        try (SnapshotReader v1 = open(SNAP_V1); SnapshotReader v2 = open(SNAP_V2)) {
            PsiFile oldFile = s.bindInitial(v1);
            s.onDocumentEdited("func sum(m, n) { return m; }"); // dv=2
            boolean accepted = s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2));
            assertTrue(accepted);
            assertEquals(NativePsiSession.State.CURRENT, s.state());
            assertEquals(SNAP_V2, s.currentSnapshotId());
            assertEquals(1, s.psiGeneration());
            assertEquals(2, s.documentVersion());
            PsiFile newFile = s.currentFile();
            assertNotSame(oldFile, newFile);
            assertTrue(newFile.getText().contains("sum"));
            // 旧代不可变绑定
            assertEquals(SNAP_V1, s.snapshotIdOf(oldFile));
            assertEquals(SNAP_V2, s.snapshotIdOf(newFile));
            assertTrue(oldFile.getText().contains("add"));
            // byId 原子换代：当前入口指向新树
            assertSame(newFile, svc.file(DOC));
            // 代数：两代 PsiFile 都保活
            assertEquals(2, s.generationCount());
            assertEquals(2, s.generationFiles().size());
            pass("D/E/F: 换代后新查询读 v2，旧 PSI 读 v1，byId 原子指向新树");
        }
    }

    // G. 快速连续编辑：每次 dv +1，多次请求携带各版本。
    public void testG_RapidEdits() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1)) {
            s.bindInitial(v1);
            s.onDocumentEdited("edit-2");
            s.onDocumentEdited("edit-3");
            s.onDocumentEdited("edit-4");
            assertEquals(4, s.documentVersion());
            assertEquals(3, p.requests.size());
            assertEquals(2, p.requests.get(0)[1]);
            assertEquals(3, p.requests.get(1)[1]);
            assertEquals(4, p.requests.get(2)[1]);
            assertEquals(NativePsiSession.State.PARSING, s.state());
            assertEquals(4, s.latestParseVersion());
            pass("G: 快速连续编辑 dv=4，三次解析请求携带 dv=2/3/4");
        }
    }

    // H/I. 乱序结果：v3 先返回被接受，v2 迟到被丢弃且不覆盖。
    public void testHI_OutOfOrderNeverOverwrites() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1); SnapshotReader v2 = open(SNAP_V2);
             SnapshotReader v3 = open(SNAP_V3)) {
            s.bindInitial(v1);
            s.onDocumentEdited("v2 text"); // dv=2
            s.onDocumentEdited("v3 text"); // dv=3
            assertTrue(s.onSnapshotReady(3, SNAP_V3, pathOf(SNAP_V3))); // v3 先到（接受）
            assertEquals(SNAP_V3, s.currentSnapshotId());
            boolean late = s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)); // v2 迟到
            assertFalse(late);
            assertEquals(SNAP_V3, s.currentSnapshotId()); // 未覆盖
            assertEquals(3, s.documentVersion());
            assertEquals(1, s.staleParseDiscardedCount());
            assertEquals(1, s.psiGeneration());
            assertTrue(s.currentFile().getText().contains("v3"));
            pass("H/I: 乱序迟到 v2 被丢弃，v3 不被覆盖");
        }
    }

    // 撤销/重做：文本回退只触发新一轮换代，dv 单调递增不回退。
    public void testUndoRedoMonotonicVersion() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1); SnapshotReader v2 = open(SNAP_V2)) {
            s.bindInitial(v1);
            s.onDocumentEdited("func sum(m, n) { return m; }"); // dv=2 编辑
            assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)));
            // 撤销：文本回到 add 内容，但版本继续 +1，用 v1 源码内容的新快照模拟
            s.onDocumentEdited("func add(a, b) { return a; }"); // dv=3 撤销
            assertEquals(3, s.documentVersion());
            assertEquals(2, p.requests.size()); // 两次编辑（dv=2 编辑 + dv=3 撤销）
            assertEquals(NativePsiSession.State.PARSING, s.state());
            assertEquals(SNAP_V2, s.currentSnapshotId()); // 换代前旧树仍是 v2
            pass("撤销/重做: dv 单调递增不回退，文本回退触发新一轮换代");
        }
    }

    // 只读模式：无 executor，编辑进 DIRTY 不发请求。
    public void testReadOnlyModeNoRequest() throws Exception {
        NativePsiSession s = newSession(null, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1)) {
            s.bindInitial(v1);
            assertFalse(s.hasParseExecutor());
            assertEquals(-1, s.onDocumentEdited("edit"));
            assertEquals(NativePsiSession.State.DIRTY, s.state());
            assertEquals(2, s.documentVersion());
            pass("只读模式: 无 executor 编辑进 DIRTY，dv 仍递增");
        }
    }

    // GenerationListener + isSemanticStale：换代回调与语义结果版本校验。
    public void testGenerationListenerAndSemanticStale() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        AtomicLong switchedDv = new AtomicLong(), switchedGen = new AtomicLong();
        s.addGenerationListener((docId, dv, snapId, gen) -> {
            switchedDv.set(dv); switchedGen.set(gen);
        });
        try (SnapshotReader v1 = open(SNAP_V1); SnapshotReader v2 = open(SNAP_V2)) {
            s.bindInitial(v1);
            assertFalse(s.isSemanticStale(SNAP_V1, 1));
            assertTrue(s.isSemanticStale(SNAP_V2, 2));
            s.onDocumentEdited("sum");
            assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)));
            assertEquals(2, switchedDv.get());
            assertEquals(1, switchedGen.get());
            assertFalse(s.isSemanticStale(SNAP_V2, 2));
            assertTrue(s.isSemanticStale(SNAP_V1, 1));
            pass("GenerationListener 换代回调 + isSemanticStale 版本校验");
        }
    }

    // 格式化：仅空白变化，Go 增量解析 nodeId 全部复用；换代后新树 nodeId 与旧树一致。
    public void testFormatReusesStableNodeIds() throws Exception {
        MockParser p = new MockParser();
        NativePsiSession s = newSession(p, new ByidTreeService());
        try (SnapshotReader v1 = open(SNAP_V1)) {
            PsiFile oldFile = s.bindInitial(v1);
            long rootOld = dev.remotepsi.nativeast.NativeTreeIndexer.nodeIdOf(oldFile);
            s.onDocumentEdited("func add(a,b){return a;}"); // dv=2 格式化
            assertTrue(s.onSnapshotReady(2, 9004L, pathOf(9004L)));
            PsiFile newFile = s.currentFile();
            long rootNew = dev.remotepsi.nativeast.NativeTreeIndexer.nodeIdOf(newFile);
            assertEquals(rootOld, rootNew); // 结构未变 → 稳定 nodeId 复用
            assertEquals(2, s.documentVersion());
            assertEquals(1, s.psiGeneration());
            assertEquals("func add(a,b){return a;}", newFile.getText());
            pass("格式化: 仅空白变化，nodeId 复用，换代正常");
        }
    }

    // 异步桥端到端：MockRuntime 经 NATIVE 桥驱动 edit→requestParse→EDT换代。
    // 验证桥把后台结果 marshal 回 EDT 并真实换代（DocumentVersion 一致）。
    public void testAsyncBridgeEndToEnd() throws Exception {
        dev.remotepsi.runtime.MockRemoteRuntime rt = new dev.remotepsi.runtime.MockRemoteRuntime();
        rt.start();
        try {
            MockParser unused = new MockParser();
            NativePsiSession s = newSession(unused, new ByidTreeService());
            try (SnapshotReader v1 = open(SNAP_V1)) {
                s.bindInitial(v1);
                // 接真实异步桥（覆盖测试的 MockParser）
                dev.remotepsi.psi.NativeRuntimeParseBridge bridge =
                    new dev.remotepsi.psi.NativeRuntimeParseBridge(
                        rt, s, getProject(), pathOf(SNAP_V1).getParent(), null);
                s.attachParseExecutor(bridge);
                assertTrue(s.hasParseExecutor());

                // 脚本：dv=2 的 Snapshot 延迟 0ms 返回
                rt.enqueueSnapshot(0, new dev.remotepsi.runtime.RuntimeSupport.SnapshotDescriptor(
                    DOC, 9001, 2, SNAP_V2, pathOf(SNAP_V2)));
                long dv = s.onDocumentEdited("func sum(m, n) { return m; }");
                assertEquals(2, dv);
                assertEquals(1, rt.updateRequests().size());

                // 后台完成 + 桥 invokeLater 回 EDT：有界循环泵事件队列直到换代完成
                long deadline = System.currentTimeMillis() + 8000;
                while (s.currentSnapshotId() != SNAP_V2 && System.currentTimeMillis() < deadline) {
                    com.intellij.testFramework.PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
                    Thread.sleep(20);
                }
                assertEquals("async bridge switched to v2", SNAP_V2, s.currentSnapshotId());
                assertEquals(2, s.documentVersion());
                assertEquals(1, s.psiGeneration());
                assertEquals(NativePsiSession.State.CURRENT, s.state());
                assertTrue(s.currentFile().getText().contains("sum"));
                pass("异步桥端到端: 后台解析结果经 EDT 换代，dv=2 一致");
            }
        } finally {
            rt.close();
        }
    }

    @Override protected void tearDown() throws Exception {
        System.out.println("[NativePsiSessionTest] checks passed = " + checkCount);
        super.tearDown();
    }
}
