package dev.remotepsi.shm;

import dev.remotepsi.reader.SnapshotReader;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * SharedMemory Core 观察测试（集成验证的一部分，由 integration/verify_shm.py 编排）。
 *
 * 场景：
 *  1. attach:    打开 arena（server 已在发布/保活），等待首次发布并打开 active snapshot
 *  2. observe:   轮询 activeSlot/publishEpoch，观察到 expectGens 次不同的代，
 *                每代做五层校验 + 提取 (snapshotId, version, rootNodeId, sourceUtf16Len, nodeCount)
 *                输出 key=value 行供 python 比对
 *  3. identity:  校验 nodeId 唯一性（validator 已做）+ root 可遍历
 *
 * 用法：java dev.remotepsi.shm.ShmArenaReadTest arena=/dev/shm/... expectGens=5 timeoutMs=8000 mode=observe|attach
 *   mode=attach   仅验证打开当前 active 代并输出其内容，然后退出（崩溃恢复场景用）
 *   mode=observe  连续观察 expectGens 次代切换（server 存活窗口内）
 */
public final class ShmArenaReadTest {

    public static void main(String[] args) throws Exception {
        String arenaPath = null;
        int expectGens = 3, timeoutMs = 8000;
        String mode = "observe";
        for (String a : args) {
            if (a.startsWith("arena=")) arenaPath = a.substring(6);
            else if (a.startsWith("expectGens=")) expectGens = Integer.parseInt(a.substring(11));
            else if (a.startsWith("timeoutMs=")) timeoutMs = Integer.parseInt(a.substring(10));
            else if (a.startsWith("mode=")) mode = a.substring(5);
        }
        if (arenaPath == null) {
            System.err.println("arena=<path> required");
            System.exit(2);
        }

        try (ShmArenaReader arena = openWithRetry(Path.of(arenaPath), timeoutMs)) {
            if (mode.equals("attach")) {
                attachOnce(arena, timeoutMs);
            } else {
                observe(arena, expectGens, timeoutMs);
            }
        }
    }

    /** 读者先于 server 启动时等待 arena 创建（NoSuchFileException 重试）。 */
    private static ShmArenaReader openWithRetry(Path p, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        java.io.IOException last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return ShmArenaReader.open(p);
            } catch (java.nio.file.NoSuchFileException e) {
                last = e;
                Thread.sleep(20);
            }
        }
        throw last != null ? last : new java.io.IOException("arena not available: " + p);
    }

    /** 崩溃恢复场景：打开最后已发布的代，输出其内容（expect JSON 由 python 与 server 输出比对）。 */
    private static void attachOnce(ShmArenaReader arena, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        SnapshotReader found = null;
        while (found == null && System.currentTimeMillis() < deadline) {
            found = arena.openActive();
            if (found == null) Thread.sleep(20);
        }
        if (found == null) {
            System.out.println("FAIL no published snapshot");
            System.exit(1);
        }
        try (SnapshotReader r = found) {
            dump(r);
        }
        System.out.println("ATTACH_OK");
    }

    /** 观察模式：等待 expectGens 个不同的 (slot,epoch) 代，逐代校验并输出。 */
    private static void observe(ShmArenaReader arena, int expectGens, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Set<String> seen = new LinkedHashSet<>();
        int genIndex = 0;
        while (seen.size() < expectGens && System.currentTimeMillis() < deadline) {
            long slot = arena.activeSlotAcquire();
            long epoch = arena.publishEpochAcquire();
            if (slot == ShmArenaReader.NO_SLOT) {
                Thread.sleep(20);
                continue;
            }
            String key = slot + ":" + epoch;
            if (!seen.add(key)) {
                Thread.sleep(5);
                continue;
            }
            try (SnapshotReader r = arena.openActive()) {
                if (r == null) continue;
                dump(r);
                genIndex++;
            } catch (SnapshotReader.InvalidSnapshotException | IOException e) {
                System.out.println("FAIL gen=" + genIndex + " slot=" + slot + " " + e);
                System.exit(1);
            }
        }
        if (seen.size() < expectGens) {
            System.out.println("FAIL only saw " + seen.size() + "/" + expectGens + " generations in window");
            System.exit(1);
        }
        System.out.println("OBSERVE_OK gens=" + seen.size());
    }

    private static void dump(SnapshotReader r) {
        // openActive 已完成五层校验（Header/Section/Node/Tree/Text），此处输出观察值供 python 比对
        long nodes = countNodes(r);
        System.out.println("GEN snapshotId=" + r.snapshotId
                + " version=" + r.documentVersion
                + " docId=" + r.documentId
                + " rootNodeIndex=" + r.rootNodeIndex
                + " sourceUtf16=" + r.sourceTextSize
                + " nodes=" + nodes
                + " sessionId=" + r.sessionId);
        System.out.println("OBS_DONE");
    }

    /** 迭代 DFS 全树：真实走零 IPC 的 mmap 读取路径，返回可达节点数。 */
    private static long countNodes(SnapshotReader r) {
        java.util.ArrayDeque<Long> stack = new java.util.ArrayDeque<>();
        stack.push(r.rootNodeIndex);
        long count = 0;
        while (!stack.isEmpty()) {
            long idx = stack.pop();
            count++;
            for (SnapshotReader.NodeView c : r.children(idx)) {
                stack.push(c.index());
            }
        }
        return count;
    }
}
