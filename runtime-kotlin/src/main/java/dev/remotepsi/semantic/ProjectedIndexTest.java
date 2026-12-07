package dev.remotepsi.semantic;

import dev.remotepsi.lifecycle.Json;

import java.util.List;
import java.util.Map;

/**
 * Phase 11 路线① 端到端：Go 跨文档投影索引 + Java 本地零 RPC 查询。
 *
 * <p>启动 semanticserver（独立进程），OPEN 三个文档（doc1 定义 add，
 * doc2/doc3 引用 add），Java 一次性拉投影快照到内存，随后：
 *   - 跨文档 resolve / findUsages 全在本地完成；
 *   - 关闭 TCP 通道后本地查询仍可用（证明零 RPC）；
 *   - 全局符号搜索（按名字/前缀）。
 */
public final class ProjectedIndexTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
        System.out.println("  PASS " + msg);
    }

    public static void main(String[] args) throws Exception {
        String serverBinary = args.length > 0 ? args[0] : "integration/semanticserver";
        System.out.println("============================================================");
        System.out.println(" Phase 11 跨文档投影索引 (Go index <-> Java local query)");
        System.out.println("============================================================");

        TcpRpcChannel channel = new TcpRpcChannel(serverBinary);
        TcpSemanticRpcClient client = new TcpSemanticRpcClient(channel, 1);
        try {
            // OPEN 三个文档；doc2/doc3 的 add 引用 nodeId 会碰撞（结构路径相同），
            // 但 (documentId,nodeId) 身份不同——这正是投影索引要隔离的。
            channel.call(Json.cmd("OPEN", "documentId", 1, "source", "func add(a) { return a; }",
                    "snapshotId", 10, "version", 1));
            channel.call(Json.cmd("OPEN", "documentId", 2, "source", "func c1() { return add; }",
                    "snapshotId", 20, "version", 1));
            channel.call(Json.cmd("OPEN", "documentId", 3, "source", "func c2() { return add; }",
                    "snapshotId", 30, "version", 1));

            long addRefDoc2 = 0, addDefDoc1 = 0;
            for (Object o : Json.asArray(channel.call(Json.cmd("SYMBOLS", "documentId", 2)).get("symbols"))) {
                Map<String, Object> m = Json.asObject(o);
                if ("add".equals(String.valueOf(m.get("name"))) && Json.asLong(m.get("kind")) == 2)
                    addRefDoc2 = Json.asLong(m.get("nodeId"));
            }
            for (Object o : Json.asArray(channel.call(Json.cmd("SYMBOLS", "documentId", 1)).get("symbols"))) {
                Map<String, Object> m = Json.asObject(o);
                if ("add".equals(String.valueOf(m.get("name"))) && Json.asLong(m.get("kind")) == 1)
                    addDefDoc1 = Json.asLong(m.get("nodeId"));
            }
            check(addRefDoc2 != 0 && addDefDoc1 != 0, "found add ref(doc2) and def(doc1) nodeIds");

            int n = client.prefetchProjectIndex().get();
            check(n > 0, "prefetch built local inverted index (" + n + " entries)");
            check(client.projectGeneration() > 0, "generation advanced after prefetch");

            ProjectedIndex pi = client.projectIndex();
            // 跨文档解析：doc2 的 add 引用 -> doc1 的定义
            ProjectedIndex.Entry target = pi.resolve(2, addRefDoc2);
            check(target != null && target.documentId == 1 && target.nodeId == addDefDoc1,
                    "cross-doc resolve: doc2 ref -> doc1 def (local, zero RPC)");

            // 跨文档查找引用：doc1 的 add 定义 -> doc2/doc3 两处引用
            List<ProjectedIndex.Entry> usages = pi.findUsages(1, addDefDoc1);
            check(usages.size() == 2, "cross-doc findUsages returns 2 refs");
            long docs = 0;
            for (ProjectedIndex.Entry e : usages) docs |= (1L << e.documentId);
            check((docs & (1L << 2)) != 0 && (docs & (1L << 3)) != 0,
                    "usages span doc2 and doc3");

            // 全局符号搜索（按名字/前缀）
            check(pi.lookup("add").size() >= 3, "global lookup(name) finds all docs' symbols");
            check(!pi.searchByName("ad", true).isEmpty(), "prefix symbol search works");

            // 换代作废：Go 侧再 OPEN 一次使 generation 前进，旧投影仍持有旧数据；
            // 用客户端 switchSnapshot 后投影应清空（零 RPC 可观测）。
            long genBefore = client.projectGeneration();
            channel.call(Json.cmd("OPEN", "documentId", 4, "source", "func add(x) { return x; }",
                    "snapshotId", 40, "version", 1));
            int n2 = client.prefetchProjectIndex().get();
            check(client.projectGeneration() > genBefore && n2 > n,
                    "generation advanced on换代 (" + genBefore + " -> " + client.projectGeneration() + ")");
            client.switchSnapshot(99, 1);
            check(client.projectIndex().isEmpty(), "switchSnapshot invalidates stale projection");

            // 零 RPC 证明：重新预取后关闭 TCP 通道，本地查询仍可用。
            client.prefetchProjectIndex().get();
            ProjectedIndex localAfter = client.projectIndex();
            channel.call(Json.cmd("SHUTDOWN"));
            channel.close();
            ProjectedIndex.Entry still = localAfter.resolve(2, addRefDoc2);
            check(still != null && still.documentId == 1,
                    "local query still works after TCP closed (zero RPC)");
        } finally {
            try { client.close(); } catch (Exception ignored) {}
        }

        System.out.println("============================================================");
        System.out.println(" Phase 11 跨文档投影索引测试通过 (" + passed + " checks)");
        System.out.println("============================================================");
    }
}
