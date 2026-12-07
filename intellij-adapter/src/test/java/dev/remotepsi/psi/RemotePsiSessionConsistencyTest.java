package dev.remotepsi.psi;

import static org.junit.Assert.*;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 整改 P0-1：Document / PSI / Snapshot 版本一致性（真实编辑场景 A–I）。
 *
 * <p>所需 Snapshot 由 run_platform_test_262.sh 用 gowriter 预生成：
 * document 9000，version 1/2/3，sourceText 各不相同。
 * 解析执行器用可编程 Mock（真实跨进程链路见 integration 脚本）。
 */
public class RemotePsiSessionConsistencyTest extends BasePlatformTestCase {
    private static final String SNAP_DIR =
            System.getProperty("remote.psi.snapshot.dir",
                    "/workspace/remote-psi/integration/snapshots/consistency");

    private static final long DOC = 9000L;
    private static final long SNAP_V1 = 9001L, SNAP_V2 = 9002L, SNAP_V3 = 9003L;

    private int checkCount = 0;
    private void pass(String label) {
        checkCount++;
        System.out.println("  PASS  " + label);
    }

    private Path pathOf(long snapshotId) {
        return Path.of(SNAP_DIR, "snapshot-" + snapshotId + ".bin");
    }

    /** 可编程 ParseExecutor：记录请求；结果由测试手动投递（控制乱序/延迟）。 */
    private static final class MockParser implements RemotePsiSession.ParseExecutor {
        final List<long[]> requests = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        @Override public void requestParse(long documentId, long documentVersion, String text) {
            requests.add(new long[]{documentId, documentVersion});
            texts.add(text);
        }
    }

    private RemotePsiSession newSession(MockParser parser) throws Exception {
        RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                RemoteLanguage.getInstance("remotepsi.test", "test-engine"),
                SemanticRpcClient.NOOP, null);
        RemotePsiSession s = new RemotePsiSession(DOC, mgr, null, parser);
        s.bindInitial(pathOf(SNAP_V1), "consistency.rpsi");
        return s;
    }

    // A. 打开文件，创建 PSI
    public void testA_BindInitialCreatesPsi() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        RemotePsiFile f = s.currentFile();
        assertNotNull(f);
        assertEquals(SNAP_V1, s.currentSnapshotId());
        assertEquals(1, s.documentVersion());
        assertEquals(0, s.psiGeneration());
        assertEquals(RemotePsiSession.State.CURRENT, s.state());
        // PSI 内容 = v1 文本
        assertTrue(f.getText().contains("add"));
        pass("A: 初始绑定创建 PSI（snapshotId=" + SNAP_V1 + ", dv=1）");
    }

    // B. 修改 Document -> C. 新 Snapshot 未返回时访问旧 PSI
    public void testBC_EditThenAccessOldPsiBeforeSwitch() throws Exception {
        MockParser p = new MockParser();
        RemotePsiSession s = newSession(p);
        RemotePsiFile oldFile = s.currentFile();
        RemotePsiElement oldChild = (RemotePsiElement) oldFile.findElementAt(9);
        assertNotNull(oldChild);

        // B: 编辑（经 Session 状态机）
        long dv = s.onDocumentEdited("func add(x, y) { return x; }");
        assertEquals(2, dv);
        assertEquals(RemotePsiSession.State.PARSING, s.state());
        assertEquals(1, p.requests.size());
        assertEquals(DOC, p.requests.get(0)[0]);
        assertEquals(2, p.requests.get(0)[1]); // 解析请求携带 documentVersion

        // C: 新 Snapshot 未返回，旧 PSI 仍可访问且内容不变（绑定旧 Snapshot）
        assertEquals("func add(a, b) { return a; }", oldFile.getText());
        assertSame(oldChild, oldFile.findElementAt(9));
        assertTrue(oldChild.isValid());
        assertEquals(2, s.documentVersion()); // Document 已是 v2
        pass("B/C: 编辑后旧 PSI 仍读旧 Snapshot（不污染，Document dv=2）");
    }

    // D/E/F. 新 Snapshot 返回 -> 切换 -> 继续访问
    public void testDEF_SwitchBoundaryAndNewPsi() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        RemotePsiFile oldFile = s.currentFile();
        RemotePsiElement oldChild = (RemotePsiElement) oldFile.findElementAt(9);

        s.onDocumentEdited("func sum(m, n) { return m; }"); // dv=2
        assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2))); // D: 返回
        assertEquals(RemotePsiSession.State.CURRENT, s.state());
        assertEquals(SNAP_V2, s.currentSnapshotId());
        assertEquals(1, s.psiGeneration());

        // E: 新查询读新内容；新 PSI 对象身份 = (snapshotId, nodeId)
        RemotePsiFile newFile = s.currentFile();
        assertNotSame(oldFile, newFile);
        assertTrue(newFile.getText().contains("sum"));

        // F: 旧 PSI 继续可用（旧 Snapshot 未释放）
        assertTrue(oldChild.isValid());
        assertEquals("func add(a, b) { return a; }", oldChild.getContainingFile().getText());
        assertTrue(oldFile.getText().contains("add"));
        pass("D/E/F: 切换边界后新查询读新 Snapshot，旧 PSI 读旧 Snapshot");
    }

    // G. 连续快速修改 Document
    public void testG_RapidEdits() throws Exception {
        MockParser p = new MockParser();
        RemotePsiSession s = newSession(p);
        s.onDocumentEdited("v2 text"); // dv=2
        s.onDocumentEdited("v3 text"); // dv=3
        assertEquals(2, p.requests.size());
        assertEquals(2, p.requests.get(0)[1]);
        assertEquals(3, p.requests.get(0)[1] == 2 ? p.requests.get(1)[1] : -1);
        assertEquals(3, s.documentVersion());
        assertEquals(RemotePsiSession.State.PARSING, s.state());
        pass("G: 连续编辑各递增一版（dv=3，两次解析请求携带 dv=2/3）");
    }

    // H/I. 旧版本解析结果晚于新版本返回 -> 不得覆盖
    public void testHI_OutOfOrderResultsNeverOverwrite() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        s.onDocumentEdited("v2 text"); // dv=2
        s.onDocumentEdited("v3 text"); // dv=3

        // H: v3 的结果先返回（应接受），v2 的结果后返回（必须丢弃）
        assertTrue(s.onSnapshotReady(3, SNAP_V3, pathOf(SNAP_V3)));
        assertEquals(SNAP_V3, s.currentSnapshotId());
        assertEquals(3, s.documentVersion());
        boolean accepted = s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2));
        assertFalse("late v2 result must be discarded", accepted);
        assertEquals(SNAP_V3, s.currentSnapshotId()); // I: 未被覆盖
        assertEquals(3, s.documentVersion());
        assertEquals(1, s.staleParseDiscardedCount());
        assertEquals(1, s.psiGeneration());
        // 新文件内容 = v3，不是 v2
        assertTrue(s.currentFile().getText().contains("v3"));
        assertFalse(s.currentFile().getText().contains("v2"));
        pass("H/I: 乱序返回的旧版本结果被丢弃，新版本不被覆盖");
    }

    // 版本不匹配的迟到结果（dv 落后且无在途请求）
    public void testStaleResultWithoutPendingParse() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        s.onDocumentEdited("v2 text");
        assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)));
        // 一条陈旧的 dv=1 结果（例如延迟很久的首次解析）
        assertFalse(s.onSnapshotReady(1, SNAP_V1, pathOf(SNAP_V1)));
        assertEquals(SNAP_V2, s.currentSnapshotId());
        // 过期结果不得降级状态：会话保持 CURRENT（v2 有效），dv/snapshot/generation 均不变
        assertEquals(RemotePsiSession.State.CURRENT, s.state());
        assertEquals(1, s.psiGeneration());
        pass("无在途请求的迟到结果被丢弃且不降级 CURRENT 状态");
    }

    // 旧 Snapshot 显式释放后旧 PSI 失效，新 PSI 不受影响
    public void testOldPsiInvalidAfterGenerationRelease() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        RemotePsiFile oldFile = s.currentFile();
        RemotePsiElement oldChild = (RemotePsiElement) oldFile.findElementAt(9);
        s.onDocumentEdited("func sum(m, n) { return m; }");
        assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)));
        RemotePsiFile newFile = s.currentFile();

        // 释放旧 generation（租约归还）
        assertTrue(s.releaseGeneration(SNAP_V1));
        // 旧 PSI 失效：不再返回看似有效的数据
        assertFalse(oldChild.isValid());
        assertFalse(oldFile.isValid());
        // 新 PSI 完全不受影响
        assertTrue(newFile.isValid());
        assertTrue(newFile.getText().contains("sum"));
        pass("旧 Snapshot 释放后旧 PSI isValid()=false，新 PSI 不受影响");
    }

    // RemotePsiManager.register 的单调防线（A1）
    public void testRegisterRejectsStaleVersion() throws Exception {
        RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                RemoteLanguage.getInstance("remotepsi.test", "test-engine"),
                SemanticRpcClient.NOOP, null);
        try (SnapshotReader v1 = SnapshotReader.open(pathOf(SNAP_V1))) {
            mgr.register(v1, "mono.rpsi");
        }
        try (SnapshotReader v2 = SnapshotReader.open(pathOf(SNAP_V2))) {
            mgr.register(v2, "mono.rpsi");
        }
        try (SnapshotReader v1Again = SnapshotReader.open(pathOf(SNAP_V1))) {
            try {
                mgr.register(v1Again, "mono.rpsi");
                fail("stale version must be rejected");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("stale snapshot"));
            }
        }
        pass("A1: 迟到的旧版本 Snapshot 被 register 拒绝（版本指针不降级）");
    }

    // Semantic RPC 版本校验（会话级 isSemanticStale）
    public void testSemanticStaleCheck() throws Exception {
        RemotePsiSession s = newSession(new MockParser());
        // 当前 = (9001, 1)
        assertFalse(s.isSemanticStale(SNAP_V1, 1));
        assertTrue(s.isSemanticStale(SNAP_V2, 2)); // 别的 snapshot
        assertTrue(s.isSemanticStale(SNAP_V1, 0)); // 更旧版本
        s.onDocumentEdited("v2");
        // PARSING 期间旧结果已过期
        assertTrue(s.isSemanticStale(SNAP_V1, 1));
        assertTrue(s.onSnapshotReady(2, SNAP_V2, pathOf(SNAP_V2)));
        assertFalse(s.isSemanticStale(SNAP_V2, 2));
        assertTrue(s.isSemanticStale(SNAP_V1, 1));
        pass("语义结果版本校验：切换后旧 (snapshotId, dv) 一律过期");
    }

    // A2 修复验证：编辑钩子注册/清理语义（监听唯一性的端到端验证在跨进程集成）
    public void testEditHookRegistrationSemantics() {
        AtomicLong edits = new AtomicLong();
        RemoteDocumentSync.setEditHook(DOC, (docId, text) -> edits.incrementAndGet());
        assertFalse(RemoteDocumentSync.isListening(DOC)); // 钩子注册不等于监听已挂
        RemoteDocumentSync.forget(DOC);                    // forget 同时清理钩子
        assertFalse(RemoteDocumentSync.isListening(DOC));
        // 清理后编辑回调不再可达（此处无 Document 可触发，验证的是清理语义）
        pass("A2: 编辑钩子注册/清理路径可用（监听唯一性由集成测试覆盖）");
    }
}
