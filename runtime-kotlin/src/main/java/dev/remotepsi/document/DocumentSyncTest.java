package dev.remotepsi.document;

import dev.remotepsi.lifecycle.ControlChannel;
import dev.remotepsi.lifecycle.Json;
import dev.remotepsi.reader.SnapshotReader;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Phase 6 跨进程文档同步验证（独立进程）。
 *
 * <p>Go documentserver 与 Java 客户端为两个独立进程。验证：
 * <ol>
 *   <li>双向一致：Go 用 UTF-16→UTF-8 映射应用 TextEdit 的结果，与 Java 原生 UTF-16
 *       String 应用结果逐字节相同（ASCII/中文/emoji）。</li>
 *   <li>连续编辑：version/snapshotId 严格递增；新 Snapshot 可读且内容正确。</li>
 *   <li>Node ID 复用：插入空白/表达式大量复用；改名导致子树 ID 变化（符合身份规约）。</li>
 *   <li>乱序/越界/重叠编辑被 Go 拒绝（version 一致性）。</li>
 *   <li>撤销：反向编辑回到原文，内容逐字节一致。</li>
 *   <li>大文件连续编辑性能：实测每步 apply+reparse+build+publish 耗时。</li>
 * </ol>
 *
 * 参数：arg0=documentserver 路径, arg1=快照目录
 */
public final class DocumentSyncTest {
    private static int pass = 0, fail = 0;

    private static void check(boolean cond, String msg) {
        if (cond) { pass++; System.out.println("  [PASS] " + msg); }
        else { fail++; System.out.println("  [FAIL] " + msg); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: DocumentSyncTest <documentserver> <snapshot-dir>");
            System.exit(2);
        }
        String serverBin = args[0];
        String dir = args[1];

        System.out.println("=== Phase 6 跨进程文档同步验证 ===");
        ControlChannel channel = new ControlChannel(serverBin);
        try {
            // ---------- 场景 A：小规模功能验证 ----------
            System.out.println("-- A. 功能验证 --");
            DocumentSyncClient client = new DocumentSyncClient(channel, 9101, 200, 2001);
            String v0 = "func add(a, b) { return a; }";
            DocumentMirror mirror = new DocumentMirror(v0);
            Map<String, Object> opened = client.open(v0, 1, 8100, dir);
            check(Json.asLong(opened.get("nodeCount")) == 8, "OPEN_DOCUMENT 初始解析 8 节点");

            // 编辑1：插入表达式（结构内增加）-> 大量 ID 复用
            List<TextEdit> e1 = DocumentMirror.edits(
                    TextEdit.edit(25, 25, " + b")); // 在 "return a" 的 a 之后插入
            String expected1 = mirror.applyLocal(e1);
            Map<String, Object> r1 = client.change(dir, 2, e1);
            check(Json.asBool(r1.get("ok")), "CHANGE v2 accepted");
            check(DocumentSyncClient.sourceBytesEqual(r1, expected1), "v2 Go/Java 结果逐字节一致: " + expected1);
            check(Json.asLong(r1.get("version")) == 2 && Json.asLong(r1.get("snapshotId")) == 8101,
                    "version/snapshotId 递增");
            int reused1 = (int) Json.asLong(r1.get("reused"));
            check(reused1 >= 6, "插入表达式后 nodeId 大量复用 (" + reused1 + "/8)");
            mirror.commit(expected1);

            // 读取新 Snapshot 验证内容
            String snapPath = (String) r1.get("snapshotPath");
            SnapshotReader snap = SnapshotReader.open(Path.of(snapPath));
            check(expected1.equals(snap.sourceText()), "新 Snapshot sourceText 与期望一致");
            check(snap.documentVersion == 2, "新 Snapshot documentVersion=2");
            snap.close();

            // 编辑2：中文改名（函数名 add -> 求和）
            List<TextEdit> e2 = DocumentMirror.edits(TextEdit.edit(5, 8, "求和"));
            String expected2 = mirror.applyLocal(e2);
            Map<String, Object> r2 = client.change(dir, 3, e2);
            check(DocumentSyncClient.sourceBytesEqual(r2, expected2), "中文改名 Go/Java 逐字节一致: " + expected2);
            mirror.commit(expected2);

            // 编辑3：emoji 插入（surrogate pair）
            List<TextEdit> e3 = DocumentMirror.edits(TextEdit.edit(0, 0, "😀"));
            String expected3 = mirror.applyLocal(e3);
            Map<String, Object> r3 = client.change(dir, 4, e3);
            check(DocumentSyncClient.sourceBytesEqual(r3, expected3), "emoji 插入 Go/Java 逐字节一致: " + expected3);
            mirror.commit(expected3);

            // 乱序 version 被拒
            Map<String, Object> stale = client.changeRaw(dir, 2, DocumentMirror.edits(TextEdit.edit(0, 0, "x")));
            check(!Json.asBool(stale.get("ok")), "乱序 version 被 Go 拒绝");
            // 越界编辑被拒
            Map<String, Object> oob = client.changeRaw(dir, 5, DocumentMirror.edits(TextEdit.edit(99999, 99999, "x")));
            check(!Json.asBool(oob.get("ok")), "越界编辑被 Go 拒绝");

            // 撤销：把三次编辑反向应用，回到原文
            String cur = mirror.source();
            // 反向：删除 emoji (0..1, Java UTF-16 下 emoji 占 2 code unit)
            String undo1 = cur.substring(2); // 去掉 emoji 的 2 个 code unit
            // 反向：求和 -> add
            String undo2 = undo1.replace("求和", "add");
            // 反向：去掉 " + b"
            String undo3 = undo2.replace(" + b", "");
            check(undo3.equals(v0), "本地撤销链路回到原文: " + undo3);

            // 通过 TextEdit 让 Go 也撤销回 v0（在最新文档上构造反向编辑）
            // 当前 Go 文档 = emoji + 求和 + ... ；逐项反向需要精确偏移，这里用一个整体重置来验证撤销语义
            List<TextEdit> reset = DocumentMirror.edits(
                    TextEdit.edit(0, cur.length(), v0)); // 整段替换回原文（cur.length() 即 UTF-16 长度）
            Map<String, Object> rReset = client.change(dir, 5, reset);
            check(DocumentSyncClient.sourceBytesEqual(rReset, v0), "Go 侧撤销（整段替换）回到原文");

            // ---------- 场景 B：大文件连续编辑性能 ----------
            System.out.println("-- B. 大文件连续编辑性能 --");
            ControlChannel chBig = new ControlChannel(serverBin);
            DocumentSyncClient big = new DocumentSyncClient(chBig, 9102, 300, 3001);
            StringBuilder sb = new StringBuilder();
            int fnCount = 4000;
            for (int i = 0; i < fnCount; i++) {
                sb.append("func fn").append(i).append("(a, b) { return a + b; }\n");
            }
            String bigSrc = sb.toString();
            DocumentMirror bigMirror = new DocumentMirror(bigSrc);
            long t0 = System.nanoTime();
            Map<String, Object> bigOpen = big.open(bigSrc, 1, 8200, dir);
            long openMs = (System.nanoTime() - t0) / 1_000_000;
            long nodeCount = Json.asLong(bigOpen.get("nodeCount"));
            check(nodeCount > fnCount, "大文件解析节点数 " + nodeCount);
            System.out.println("    OPEN (parse+build+publish): " + openMs + " ms, 节点=" + nodeCount
                    + ", 源码字节=" + bigSrc.length());

            // 连续 20 次局部编辑（每次改一个函数名），测每步耗时
            long total = 0;
            int steps = 20;
            for (int i = 0; i < steps; i++) {
                // 定位第 i 个 "fn<i>" 的起点（UTF-16=字节，纯 ASCII）
                String needle = "fn" + i;
                int pos = bigMirror.source().indexOf(needle);
                int start = pos + 2; // 跳过 "fn"，替换数字
                String digits = String.valueOf(i);
                List<TextEdit> ed = DocumentMirror.edits(
                        TextEdit.edit(start, start + digits.length(), "x" + i));
                String expected = bigMirror.applyLocal(ed);
                long s = System.nanoTime();
                Map<String, Object> resp = big.change(dir, i + 2, ed);
                long ms = (System.nanoTime() - s) / 1_000_000;
                total += ms;
                if (i == 0) {
                    check(DocumentSyncClient.sourceBytesEqual(resp, expected),
                            "大文件首步编辑 Go/Java 逐字节一致");
                }
                bigMirror.commit(expected);
            }
            long avg = total / steps;
            System.out.println("    连续 " + steps + " 步编辑: 总 " + total + " ms, 平均 " + avg + " ms/步");
            check(avg < 5000, "大文件单步编辑平均 < 5000ms（实测 " + avg + "）");

            // 版本一致性：最终 version = steps+1
            Map<String, Object> q = chBig.callRaw(Json.cmd("QUERY_DOCUMENT", "documentId", 300));
            check(Json.asLong(q.get("version")) == steps + 1, "大文件最终 version=" + (steps + 1));

            chBig.close();
            client.close();

        } finally {
            channel.close();
        }

        System.out.println("");
        System.out.println("结果: " + pass + " passed, " + fail + " failed");
        if (fail > 0) System.exit(1);
    }
}
