package dev.remotepsi.psi;

import static org.junit.Assert.*;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.runtime.MockRemoteRuntime;
import dev.remotepsi.runtime.RemoteRuntime;
import dev.remotepsi.runtime.RemoteRuntimeLoader;
import dev.remotepsi.runtime.RuntimeSupport;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 整改 P1-5 测试：Runtime SPI 可替换性——
 * Adapter 通过 {@link RemoteRuntimeLoader} 拿 Mock Runtime（非 Go 进程），
 * 经 {@link RuntimeParseBridge} 驱动 {@link RemotePsiSession}，
 * 证明 PSI/会话逻辑不依赖 Go 具体实现。
 */
public class RuntimeSpiTest extends BasePlatformTestCase {
    private static final String SNAP_DIR =
            System.getProperty("remote.psi.snapshot.dir",
                    "/workspace/remote-psi/integration/snapshots/consistency");
    private static final long DOC = 9100L;
    private static final long SNAP_V2 = 9102L, SNAP_V3 = 9103L;

    private int checkCount = 0;
    private void pass(String label) {
        checkCount++;
        System.out.println("  PASS  " + label);
    }

    private Path pathOf(long snapshotId) {
        return Path.of(SNAP_DIR, "snapshot-" + snapshotId + ".bin");
    }

    /** 通过 Loader 创建 Mock Runtime（证明 SPI 加载路径可用）。 */
    private MockRemoteRuntime newMockRuntime() {
        RemoteRuntimeLoader.registerMock();
        RemoteRuntime rt = RemoteRuntimeLoader.create("mock", Map.of());
        assertTrue("loader returns MockRemoteRuntime for id=mock", rt instanceof MockRemoteRuntime);
        return (MockRemoteRuntime) rt;
    }

    /** SPI + 桥接端到端：编辑 -> requestSnapshot -> 过期丢弃 -> 切换（模拟乱序）。 */
    public void testSessionDrivenBySpiMockRuntime() throws Exception {
        MockRemoteRuntime rt = newMockRuntime();
        rt.start();
        try {
            RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                    RemoteLanguage.getInstance("remotepsi.test", "test-engine"),
                    SemanticRpcClient.NOOP, null);
            RuntimeParseBridge bridge = new RuntimeParseBridge(rt, DOC, Path.of(SNAP_DIR), null);
            RemotePsiSession session = new RemotePsiSession(DOC, mgr, null, bridge);
            bridge.attach(session);
            // 初始绑定（v1，documentVersion=1）
            RemotePsiFile v1File = session.bindInitial(
                    Path.of(SNAP_DIR, "snapshot-9001.bin"), "spi.rpsi");
            assertEquals(1, session.documentVersion());
            pass("SPI: Session 经 bridge 绑定初始 Snapshot");

            // 乱序脚本：v3 延迟 50ms，v2 延迟 250ms（v2 结果晚于 v3 返回）
            rt.enqueueSnapshot(50, new RuntimeSupport.SnapshotDescriptor(
                    DOC, 0, 3, SNAP_V3, pathOf(SNAP_V3)));
            rt.enqueueSnapshot(250, new RuntimeSupport.SnapshotDescriptor(
                    DOC, 0, 2, SNAP_V2, pathOf(SNAP_V2)));

            // 连续两次编辑（Session 同步记录 dv，bridge 异步投递）
            session.onDocumentEdited("v2");
            session.onDocumentEdited("v3");
            assertEquals(3, session.documentVersion());
            assertEquals(2, rt.updateRequests().size());

            // 等脚本结果全部投递完毕（最长 5s）：先等 v3 被接受，再等 v2 迟到结果
            // 投递（250ms 延迟）——过早断言会因结果仍在路上而假失败
            long deadline = System.currentTimeMillis() + 5000;
            while (session.currentSnapshotId() != SNAP_V3 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            while (session.staleParseDiscardedCount() < 1 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            // v3 被接受；v2 结果迟到必须被丢弃
            assertEquals("v3 accepted", SNAP_V3, session.currentSnapshotId());
            assertEquals("v2 stale result discarded", 1, session.staleParseDiscardedCount());
            assertEquals(RemotePsiSession.State.CURRENT, session.state());
            assertTrue(session.currentFile().getText().contains("v3"));
            pass("SPI: 乱序结果经 bridge 正确丢弃（v2 不覆盖 v3）");
        } finally {
            rt.close();
        }
    }

    /** Runtime 崩溃模拟：requestSnapshot 失败 -> Session 不切换、状态不污染。 */
    public void testRuntimeFailureKeepsSessionConsistent() throws Exception {
        MockRemoteRuntime rt = newMockRuntime();
        rt.start();
        try {
            RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                    RemoteLanguage.getInstance("remotepsi.test", "test-engine"),
                    SemanticRpcClient.NOOP, null);
            RuntimeParseBridge bridge = new RuntimeParseBridge(rt, DOC, Path.of(SNAP_DIR),
                    msg -> { /* 错误sink：模拟日志 */ });
            RemotePsiSession session = new RemotePsiSession(DOC, mgr, null, bridge);
            bridge.attach(session);
            session.bindInitial(Path.of(SNAP_DIR, "snapshot-9001.bin"), "spi.rpsi");

            rt.failNextUpdate(10, "simulated runtime crash");
            session.onDocumentEdited("edited");
            long dv = session.documentVersion();

            // 等失败回调传播
            long deadline = System.currentTimeMillis() + 3000;
            while (bridge.failureCount() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(1, bridge.failureCount());
            assertEquals("snapshot unchanged after runtime failure", 9001L, session.currentSnapshotId());
            assertEquals("documentVersion preserved", dv, session.documentVersion());
            assertNotEquals(RemotePsiSession.State.SWITCHING, session.state());
            pass("SPI: Runtime 崩溃后 Session 保持一致（不切换、不污染）");
        } finally {
            rt.close();
        }
    }

    /** isAlive 生命周期：crash/restart 模拟。 */
    public void testRuntimeAliveLifecycle() {
        MockRemoteRuntime rt = newMockRuntime();
        rt.start();
        assertTrue(rt.isAlive());
        rt.crash();
        assertFalse(rt.isAlive());
        rt.restart();
        assertTrue(rt.isAlive());
        rt.close();
        pass("SPI: Runtime 存活状态可观测（crash/restart 模拟）");
    }

    /** 未知 runtime id 必须明确失败，不得静默降级。 */
    public void testUnknownRuntimeIdFails() {
        try {
            RemoteRuntimeLoader.create("nonexistent-runtime", Map.of());
            fail("unknown runtime id must fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("nonexistent-runtime"));
        }
        pass("SPI: 未知实现 id 明确失败（无静默降级）");
    }
}
