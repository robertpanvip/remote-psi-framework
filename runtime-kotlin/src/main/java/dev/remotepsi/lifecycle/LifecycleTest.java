package dev.remotepsi.lifecycle;

import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Phase 5 跨进程生命周期验证（独立进程）。
 *
 * <p>通过真实 Go lifecycleserver 子进程作为控制面权威，验证：
 * <ol>
 *   <li>多版本共存：新版本发布后，旧版本 Reader 仍可读、内容不变（无旧 PSI 污染）。</li>
 *   <li>乱序丢弃：旧 version 的语义结果被 isStale 判定为丢弃。</li>
 *   <li>租约回收：Release 后旧版本 Reader 关闭；Go 侧 lease 归零且非当前 -> 回收。</li>
 *   <li>会话心跳超时：tick 推进后未心跳会话的租约被 Go 侧清理。</li>
 *   <li>崩溃恢复：孤儿 .tmp 被清理，已发布 .bin 始终保留。</li>
 *   <li>多 Reader 并发压测：多线程并发 open/query/release，状态一致。</li>
 * </ol>
 *
 * 参数：arg0=lifecycleserver 路径, arg1=快照目录, arg2..=snapshotId:version:filename 三元组
 */
public final class LifecycleTest {
    private static int pass = 0, fail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) { pass++; System.out.println("  [PASS] " + msg); }
        else { fail++; System.out.println("  [FAIL] " + msg); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: LifecycleTest <lifecycleserver> <snapshot-dir> <snapId:version:file>...");
            System.exit(2);
        }
        String serverBin = args[0];
        Path dir = Path.of(args[1]);
        List<String[]> snaps = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            snaps.add(args[i].split(":"));
        }

        System.out.println("=== Phase 5 跨进程生命周期验证 ===");
        ControlChannel channel = new ControlChannel(serverBin);
        try {
            SnapshotLifecycle life = new SnapshotLifecycle(channel, 9001L);
            long docId = 100L, treeId = 1001L;

            // --- 1. 发布 V1 + ACQUIRE + 记录内容 ---
            String[] v1 = snaps.get(0);
            long s1 = Long.parseLong(v1[0]), ver1 = Long.parseLong(v1[1]);
            Path p1 = dir.resolve(v1[2]);
            check(life.publish(docId, treeId, s1, ver1, v1[2]), "PUBLISH V1 accepted");
            SnapshotReader r1 = life.open(p1, docId);
            String v1Text = r1.sourceText();
            check(v1Text.contains("加法"), "V1 内容含中文标识符（原值）");
            check(life.reader(s1) == r1, "V1 Reader 被会话持有");

            // --- 2. 发布 V2：V1 仍可读且内容不变；current 指向 V2 ---
            String[] v2 = snaps.get(1);
            long s2 = Long.parseLong(v2[0]), ver2 = Long.parseLong(v2[1]);
            Path p2 = dir.resolve(v2[2]);
            check(life.publish(docId, treeId, s2, ver2, v2[2]), "PUBLISH V2 accepted");
            SnapshotReader r2 = life.open(p2, docId);
            check(life.currentSnapshot(docId) == s2, "当前版本指针指向 V2");
            check(r1.isAlive() && r1.sourceText().equals(v1Text), "V1 内容未被 V2 污染（不可变）");
            check(!r1.sourceText().equals(r2.sourceText()), "V1/V2 内容确实不同");

            // --- 3. 乱序丢弃：V1 的 (snapshotId, version) 相对当前 V2 应 stale ---
            check(life.isStale(docId, s1, ver1), "旧版本 V1 语义结果被判定 stale");
            check(!life.isStale(docId, s2, ver2), "当前版本 V2 不被判定 stale");
            check(life.isStale(docId, s2, ver1 - 1), "落后 version 的结果被判定 stale");

            // --- 4. 发布 V3（旧版本 V2 仍有租约），随后释放 V1 ---
            String[] v3 = snaps.get(2);
            long s3 = Long.parseLong(v3[0]), ver3 = Long.parseLong(v3[1]);
            Path p3 = dir.resolve(v3[2]);
            check(life.publish(docId, treeId, s3, ver3, v3[2]), "PUBLISH V3 accepted");
            SnapshotReader r3 = life.open(p3, docId);

            // 乱序 PUBLISH（version 回退）应被 Go 侧拒绝
            boolean acceptedStale = life.publish(docId, treeId, 9999L, ver1 - 1, "stale.bin");
            check(!acceptedStale, "乱序 PUBLISH 被 Go 侧拒绝");

            check(life.release(s1), "RELEASE V1 租约成功");
            check(!r1.isAlive(), "V1 Reader 关闭后 isAlive=false（旧 PSI 将失效）");
            check(!life.isStale(docId, s3, ver3), "V3 仍为当前");

            // Go 侧权威状态：V1 已回收，V2/V3 仍被跟踪
            Map<String, Object> q = life.query(docId);
            check(Json.asLong(q.get("current")) == s3, "Go 侧 current=V3");
            List<Long> liveSnapIds = new ArrayList<>();
            for (Object o : Json.asArray(q.get("snapshots"))) {
                liveSnapIds.add(Json.asLong(Json.asObject(o).get("snapshotId")));
            }
            check(!liveSnapIds.contains(s1), "Go 侧已回收 V1");
            check(liveSnapIds.contains(s2) && liveSnapIds.contains(s3), "Go 侧仍跟踪 V2/V3");

            // --- 5. 会话心跳超时清理（用第二个会话持有 V2，然后让它超时） ---
            ControlChannel ch2 = new ControlChannel(serverBin);
            SnapshotLifecycle life2 = new SnapshotLifecycle(ch2, 9002L);
            // 该会话在独立 server 进程，无法直接共享 V2；用其自身 server 验证心跳语义
            life2.heartbeat();
            long c0 = life2.tick();
            life2.heartbeat();
            long c1 = life2.tick();
            check(c1 == c0 + 1, "逻辑时钟 tick 单调递增");
            // 推进超过默认超时（5 tick）但不心跳 -> 会话应被回收
            for (int i = 0; i < 6; i++) life2.tick();
            Map<String, Object> reclaimed = life2.reclaimExpired();
            check(Json.asArray(reclaimed.get("expired")).size() == 1, "超时会话被 Go 侧清理");
            ch2.close();

            // --- 6. 崩溃恢复：孤儿 .tmp 清理，.bin 保留 ---
            // 快照目录中的 .bin 是已发布文件；构造一个孤儿 .tmp
            Path orphan = dir.resolve("snapshot-9999.tmp");
            java.nio.file.Files.writeString(orphan, "half-written");
            List<String> removed = life.cleanupOrphans(dir.toString());
            check(!removed.isEmpty() && removed.stream().anyMatch(x -> x.endsWith("snapshot-9999.tmp")),
                    "崩溃恢复：孤儿 .tmp 被清理");
            check(java.nio.file.Files.exists(dir.resolve(v3[2])), "崩溃恢复：已发布 .bin 保留");

            // --- 7. 多 Reader 并发压测 ---
            int threads = 8;
            Thread[] ts = new Thread[threads];
            boolean[] ok = new boolean[threads];
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                ts[i] = new Thread(() -> {
                    boolean localOk = true;
                    try {
                        SnapshotReader r = SnapshotReader.open(p3);
                        localOk &= r.nodeTableCount > 0;
                        // offset 8 命中叶子参数"甲"（offset 1 落在 func 关键字，非叶子，属正常）
                        SnapshotReader.NodeView leaf = r.findElementAt(8);
                        localOk &= leaf != null && "甲".equals(leaf.name());
                        localOk &= r.sourceText().contains("加法");
                        r.close();
                    } catch (Exception e) {
                        localOk = false;
                    }
                    ok[idx] = localOk;
                });
                ts[i].start();
            }
            for (Thread t : ts) t.join();
            int okCount = 0;
            for (boolean b : ok) if (b) okCount++;
            check(okCount == threads, "多 Reader 并发压测：" + okCount + "/" + threads + " 线程一致");

            // 清理本会话租约
            life.close();
            check(life.heldReaderCount() == 0, "会话关闭后本地租约全部释放");

        } finally {
            channel.close();
        }

        System.out.println("");
        System.out.println("结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
