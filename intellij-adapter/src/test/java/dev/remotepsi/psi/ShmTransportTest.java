package dev.remotepsi.psi;

import static org.junit.Assert.*;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.runtime.RemoteRuntime;
import dev.remotepsi.runtime.RemoteRuntimeLoader;
import dev.remotepsi.runtime.RuntimeSupport;
import dev.remotepsi.shm.ShmRemoteRuntime;
import dev.remotepsi.shm.ShmSnapshotSource;
import dev.remotepsi.shm.ShmCommandChannel;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Phase 10 第二阶段第 ① 步：SharedMemory arena 作为真正的 Runtime transport
 * 接入 RemotePsiSession 换代框架（真实 IDEA 2026.2 平台测试）。
 *
 * <p>验证：
 * <ol>
 *   <li>Loader 按 id 加载 shm-arena Runtime（可替换 SPI 路径）。</li>
 *   <li>bindInitial(source) + 编辑 → RuntimeParseBridge → requestSnapshot 等待
 *       下一新代 → Session 换代；版本/身份断言与文件 transport 一致。</li>
 *   <li>旧 PSI 仍指向旧代（不可变绑定），语义过期判定正确。</li>
 *   <li>slot 轮转复用后历史 ShmSnapshotSource 立即失效（ABA 防线）。</li>
 * </ol>
 */
public class ShmTransportTest extends BasePlatformTestCase {
    private static final String ARENA = System.getProperty("remote.psi.shm.arena");
    private static final String CMD_ARENA = System.getProperty("remote.psi.shm.cmd.arena");
    private static final long DOC = 9300L;
    private static final long TREE = 9301L;

    private void waitFor(java.util.function.BooleanSupplier cond, long timeoutMs, String label)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) Thread.sleep(25);
        assertTrue("timeout waiting for " + label, cond.getAsBoolean());
    }

    public void testShmTransportDrivesSessionGenerations() throws Exception {
        assertNotNull("runner must pass -Dremote.psi.shm.arena", ARENA);
        RemoteRuntimeLoader.registerShm();
        RemoteRuntime rt = RemoteRuntimeLoader.create("shm-arena", Map.of("arenaPath", ARENA));
        assertTrue(rt instanceof ShmRemoteRuntime);
        rt.start();
        try {
            assertTrue("server heartbeat alive", rt.isAlive());
            RemotePsiManager mgr = new RemotePsiManager(getPsiManager(),
                    RemoteLanguage.getInstance("remotepsi.test", "shm-engine"),
                    SemanticRpcClient.NOOP, null);
            RuntimeParseBridge bridge = new RuntimeParseBridge(rt, DOC, Path.of("/tmp"), err -> fail("bridge error: " + err));
            RemotePsiSession session = new RemotePsiSession(DOC, mgr, null, bridge);
            bridge.attach(session);

            RuntimeSupport.SnapshotDescriptor desc = rt.openDocument(DOC, TREE, "", 0, Path.of("/tmp"));
            assertTrue("descriptor must carry shm source", desc.source instanceof ShmSnapshotSource);
            assertNull("no file path in shm descriptor", desc.snapshotPath);
            long snap0 = desc.snapshotId;
            RemotePsiFile gen0File = session.bindInitial(desc.source, "shm.rpsi");
            assertEquals(snap0, session.currentSnapshotId());
            assertTrue(gen0File.getText().contains("func gen"));
            long dv0 = session.documentVersion();
            long psiGen0 = session.psiGeneration();
            assertTrue("initial dv >= 1", dv0 >= 1);

            // 编辑 → 异步新代 → 状态机换代（与文件 transport 完全同一条路径）
            long dv1 = session.onDocumentEdited(gen0File.getText() + "\n// edited");
            assertEquals(dv0 + 1, dv1);
            waitFor(() -> session.psiGeneration() > psiGen0, 20_000, "shm generation switch");
            assertEquals(RemotePsiSession.State.CURRENT, session.state());
            assertEquals(dv1, session.documentVersion());
            assertNotEquals(snap0, session.currentSnapshotId());
            assertTrue(session.currentFile().getText().contains("func gen"));
            assertEquals(0, bridge.failureCount());

            // 不可变绑定：旧 PSI 仍有效且指向旧代
            assertTrue("old PSI still valid", gen0File.isValid());
            assertEquals(snap0, session.generations().get(0).getSnapshotId());
            assertTrue("semantic result from old gen is stale",
                    session.isSemanticStale(snap0, dv0));
            assertFalse("semantic result from current gen is fresh",
                    session.isSemanticStale(session.currentSnapshotId(), dv1));
        } finally {
            rt.close();
        }
    }

    /** 不可变性硬验证：旧代 Reader 映射期间即使 slot 被复用，其内容也必须保持不变。 */
    public void testOldGenerationMappingIsImmutableAcrossSlotReuse() throws Exception {
        ShmRemoteRuntime rt = new ShmRemoteRuntime(Path.of(ARENA));
        rt.start();
        try {
            RuntimeSupport.SnapshotDescriptor d0 = rt.openDocument(DOC, TREE, "", 0, Path.of("/tmp"));
            try (dev.remotepsi.reader.SnapshotReader r0 = d0.source.open()) {
                long snap0 = r0.snapshotId;
                String text0 = r0.sourceText();
                // 连续触发 8 次新代（>4 slot，强制轮转复用 d0 所在 slot）
                for (int i = 0; i < 8; i++) {
                    rt.requestSnapshot(DOC, d0.documentVersion + i + 1, "", Path.of("/tmp"))
                            .get(20, TimeUnit.SECONDS);
                }
                assertEquals("old reader snapshotId must not change when slot reused",
                        snap0, r0.snapshotId);
                assertEquals("old reader text must not change when slot reused",
                        text0, r0.sourceText());
            }
        } finally {
            rt.close();
        }
    }

    public void testSlotReuseInvalidatesOldSnapshotSource() throws Exception {
        ShmRemoteRuntime rt = new ShmRemoteRuntime(Path.of(ARENA));
        rt.start();
        try {
            RuntimeSupport.SnapshotDescriptor d0 = rt.openDocument(DOC, TREE, "", 0, Path.of("/tmp"));
            ShmSnapshotSource old = (ShmSnapshotSource) d0.source;
            assertEquals("shm:" + Path.of(ARENA) + "#slot" + old.slot + "@epoch" + old.epoch
                    + "/snap" + Long.toUnsignedString(d0.snapshotId), old.describe());

            // 等下一新代发布：旧 slot 可能被轮转复用
            RuntimeSupport.SnapshotDescriptor d1 = rt.requestSnapshot(DOC, d0.documentVersion + 1,
                    "", Path.of("/tmp")).get(20, TimeUnit.SECONDS);
            assertTrue(d1.snapshotId > d0.snapshotId || d1.source != null);
            waitFor(() -> {
                try { return d1.snapshotId != old.snapshotId; }
                catch (Throwable t) { return false; }
            }, 2000, "new generation distinct from old");

            // 确定性 ABA 防线：伪造一个 epoch 不匹配的来源（模拟 slot 已被复用），
            // open() 必须拒绝，绝不能静默映射到当前代数据。
            ShmSnapshotSource forged = new ShmSnapshotSource(
                    Path.of(ARENA), old.slot, old.epoch + 1000, old.snapshotId);
            try (dev.remotepsi.reader.SnapshotReader ignored = forged.open()) {
                fail("forged epoch must be rejected (ABA defense)");
            } catch (IOException expected) {
                assertTrue("must reject as reused: " + expected.getMessage(),
                        expected.getMessage() != null && expected.getMessage().contains("reused"));
            }
            System.out.println("  PASS  forged/stale epoch rejected (ABA defense)");
        } finally {
            rt.close();
        }
    }

    /**
     * Phase 10 第二阶段②：SPSC 命令环让 shm transport 支持写回（updateDocument）。
     * 真实平台验证：命令通道探测 → CHANGE_DOCUMENT 经共享内存发送 → Go 发布新代 →
     * Session 换代；PSI 文本含 Go 权威编辑结果（零 TCP、零 RPC）。
     */
    public void testCommandChannelDrivesUpdateDocument() throws Exception {
        assertNotNull("runner must pass -Dremote.psi.shm.cmd.arena", CMD_ARENA);
        RemoteRuntime rt = new ShmRemoteRuntime(Path.of(CMD_ARENA), 15_000);
        rt.start();
        try {
            assertTrue("command rings must be detected", ((ShmRemoteRuntime) rt).hasCommandChannel());
            // 命令模式 server 的 docId=9400；用 QUERY 直连通道校验往返
            try (ShmCommandChannel ch = ShmCommandChannel.open(Path.of(CMD_ARENA), 5000)) {
                Map<String, Object> pong = ch.call("{\"op\":\"PING\"}");
                assertEquals("PONG", String.valueOf(pong.get("sourceText")));
            }
            RuntimeSupport.SnapshotDescriptor d0 = rt.openDocument(9400, 9401, "", 0, Path.of("/tmp"));
            // updateDocument 走命令环发 CHANGE_DOCUMENT，等 Go 发布新代
            RuntimeSupport.RemoteTextEdit edit =
                    new RuntimeSupport.RemoteTextEdit(0, 0, "// shm-cmd-edit ");
            RuntimeSupport.SnapshotDescriptor d1 = rt.updateDocument(9400, 2,
                    java.util.List.of(edit), Path.of("/tmp")).get(20, TimeUnit.SECONDS);
            assertTrue("new snapshot after command", d1.snapshotId > d0.snapshotId);
            assertEquals(2, d1.documentVersion);
            assertTrue("descriptor carries shm source", d1.source instanceof ShmSnapshotSource);
            try (dev.remotepsi.reader.SnapshotReader r = d1.source.open()) {
                assertTrue("Go applied the edit via command ring: " + r.sourceText(),
                        r.sourceText().startsWith("// shm-cmd-edit "));
                assertEquals(d1.snapshotId, r.snapshotId);
            }
        } finally {
            rt.close();
        }
    }
}
