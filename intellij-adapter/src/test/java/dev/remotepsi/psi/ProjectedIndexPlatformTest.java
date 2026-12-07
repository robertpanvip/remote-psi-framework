package dev.remotepsi.psi;

import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import dev.remotepsi.reader.SnapshotReader;
import dev.remotepsi.semantic.ProjectedIndex;
import org.junit.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 11 路线① 消费端平台测试：投影索引作为纯数据类被 PSI 层消费。
 *
 * <p>不依赖 semanticserver 子进程——用模拟的 Go 快照响应构造 ProjectedIndex，
 * 验证 (documentId,nodeId) 身份隔离、跨文档解析、全局符号搜索。真实 Go↔Java
 * 链路由 integration/run_projected_index.sh 覆盖。
 */
public class ProjectedIndexPlatformTest extends BasePlatformTestCase {
    private static final String SNAP = System.getProperty("remote.psi.snapshot",
            "/workspace/remote-psi/integration/snapshots/snapshot-5001.bin");

    private SnapshotReader reader;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        reader = SnapshotReader.open(Path.of(SNAP));
    }

    @Override
    protected void tearDown() throws Exception {
        if (reader != null) reader.close();
        super.tearDown();
    }

    private static void pass(String m) { System.out.println("[PROJIDX] " + m); }

    /** 模拟 Go PROJECT_SNAPSHOT 响应：doc1 定义 add，doc2/doc3 引用 add（nodeId 碰撞）。 */
    private static Map<String, Object> goSnapshot() {
        Map<String, Object> r = new HashMap<>();
        r.put("ok", true);
        r.put("generation", 7L);
        java.util.List<Object> entries = new java.util.ArrayList<>();
        entries.add(entry(1, 100, "add", 1, 4, 7));   // def in doc1
        entries.add(entry(2, 100, "add", 2, 14, 17)); // ref in doc2, same nodeId on purpose
        entries.add(entry(3, 100, "add", 2, 14, 17)); // ref in doc3, same nodeId
        entries.add(entry(1, 200, "a", 1, 9, 10));    // param def
        r.put("projectEntries", entries);
        return r;
    }

    private static Map<String, Object> entry(long doc, long node, String name, int kind, int s, int e) {
        Map<String, Object> m = new HashMap<>();
        m.put("documentId", doc);
        m.put("nodeId", node);
        m.put("name", name);
        m.put("kind", kind);
        m.put("startUtf16", s);
        m.put("endUtf16", e);
        return m;
    }

    /** 1. fromResponse 正确构建倒排表；身份键含 documentId，nodeId 碰撞不丢数据。 */
    @Test
    public void testFromResponseAndCollisionIsolation() {
        ProjectedIndex pi = ProjectedIndex.fromResponse(goSnapshot());
        assertEquals("generation", 7L, pi.generation());
        assertEquals("4 entries", 4, pi.size());
        List<ProjectedIndex.Entry> adds = pi.lookup("add");
        assertEquals("3 add symbols across docs", 3, adds.size());
        pass("fromResponse + (documentId,nodeId) collision isolation");
    }

    /** 2. 跨文档解析：doc2 的 add 引用 -> doc1 的定义（本地零 RPC）。 */
    @Test
    public void testCrossDocResolve() {
        ProjectedIndex pi = ProjectedIndex.fromResponse(goSnapshot());
        ProjectedIndex.Entry t = pi.resolve(2, 100);
        assertNotNull("doc2 ref resolves", t);
        assertEquals("target doc", 1L, t.documentId);
        assertEquals("target is definition", ProjectedIndex.KIND_DEFINITION, t.kind);
        // doc1 的同 nodeId 定义不是引用，不应被解析
        assertNull("doc1 definition is not a reference", pi.resolve(1, 100));
        pass("cross-doc resolve doc2.ref -> doc1.def");
    }

    /** 3. 跨文档查找引用：doc1 的 add 定义 -> doc2/doc3 两处。 */
    @Test
    public void testCrossDocFindUsages() {
        ProjectedIndex pi = ProjectedIndex.fromResponse(goSnapshot());
        List<ProjectedIndex.Entry> usages = pi.findUsages(1, 100);
        assertEquals("2 cross-doc usages", 2, usages.size());
        long docs = 0;
        for (ProjectedIndex.Entry e : usages) docs |= (1L << e.documentId);
        assertTrue("usages in doc2", (docs & (1L << 2)) != 0);
        assertTrue("usages in doc3", (docs & (1L << 3)) != 0);
        pass("cross-doc findUsages spans doc2/doc3");
    }

    /** 4. 全局符号搜索（按名字/前缀）。 */
    @Test
    public void testGlobalSymbolSearch() {
        ProjectedIndex pi = ProjectedIndex.fromResponse(goSnapshot());
        assertEquals("definitions(add) = 1", 1, pi.definitions("add").size());
        assertFalse("prefix search 'ad' hits", pi.searchByName("ad", true).isEmpty());
        assertTrue("prefix search 'zz' misses", pi.searchByName("zz", true).isEmpty());
        pass("global symbol search (name + prefix)");
    }

    /** 5. 消费端：factory 通过 rpc.projectIndex() 暴露本地投影；默认 NOOP 为空。 */
    @Test
    public void testFactoryConsumesProjection() {
        // 必须与平台已注册的 RemoteLanguage 子类单例同 ID——平台不允许同一
        // Language 子类注册多个实例（ImplementationConflictException）。
        RemoteLanguage lang = RemoteLanguage.getInstance("remotepsi.test", "test-engine");
        // 默认 NOOP：投影为空（零 RPC 回退语义）
        RemotePsiFactory f1 = new RemotePsiFactory(getPsiManager(), lang, reader,
                SemanticRpcClient.NOOP, "p1.rpsi", null);
        assertTrue("NOOP projection is empty", f1.projectedIndex().isEmpty());

        // 注入带投影的 rpc：factory 能读取本地表做符号搜索
        ProjectedIndex pi = ProjectedIndex.fromResponse(goSnapshot());
        SemanticRpcClient withProjection = new SemanticRpcClient() {
            @Override public Long resolve(long s, long v, long n) { return null; }
            @Override public long[] findUsages(long s, long v, long n) { return new long[0]; }
            @Override public TextEdit[] rename(long s, long v, long n, String name) { return new TextEdit[0]; }
            @Override public ProjectedIndex projectIndex() { return pi; }
        };
        RemotePsiFactory f2 = new RemotePsiFactory(getPsiManager(), lang, reader,
                withProjection, "p2.rpsi", null);
        assertFalse("injected projection non-empty", f2.projectedIndex().isEmpty());
        assertEquals("factory can serve cross-doc lookup", 3, f2.projectedIndex().lookup("add").size());
        pass("factory consumes local projection (zero RPC)");
    }
}
