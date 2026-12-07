package dev.remotepsi.reader;

import java.nio.file.Path;
import java.util.List;

/**
 * Phase 2 查询验证程序（独立进程）：
 *  1. getNode(nodeId) 对所有节点 O(1) 反查，验证 nodeId 索引（含无符号大数）
 *  2. findElementAt(offset) 对每个 UTF-16 偏移二分定位叶子
 * 输出 JSON 供 verify_phase2.py 与 Go 期望值比对。
 */
public final class QueryTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: QueryTest <snapshot-path> <utf16Length>");
            System.exit(2);
        }
        Path p = Path.of(args[0]);
        int utf16Len = Integer.parseInt(args[1]);
        try (SnapshotReader r = SnapshotReader.open(p)) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n  \"snapshotId\": ").append(r.snapshotId).append(",\n");

            // 1. nodeId -> index 反查
            sb.append("  \"nodeLookups\": [\n");
            for (long i = 0; i < r.nodeTableCount; i++) {
                long nodeId = r.nodeAt(i).nodeId();
                SnapshotReader.NodeView found = r.getNode(nodeId);
                long foundIdx = found == null ? SnapshotReader.INVALID_INDEX : found.index();
                sb.append("    {\"nodeId\": ").append(unsigned(nodeId))
                  .append(", \"index\": ").append(i)
                  .append(", \"foundIndex\": ").append(foundIdx == SnapshotReader.INVALID_INDEX ? -1 : foundIdx)
                  .append(", \"name\": ").append(jsonStr(r.nodeAt(i).name()))
                  .append("}");
                if (i < r.nodeTableCount - 1) sb.append(",");
                sb.append("\n");
            }
            sb.append("  ],\n");

            // 2. findElementAt 逐偏移探测
            sb.append("  \"elementProbes\": [\n");
            for (int off = 0; off <= utf16Len; off++) {
                SnapshotReader.NodeView n = r.findElementAt(off);
                sb.append("    {\"offset\": ").append(off)
                  .append(", \"nodeId\": ").append(n == null ? "null" : unsigned(n.nodeId()))
                  .append(", \"name\": ").append(jsonStr(n == null ? null : n.name()))
                  .append("}");
                if (off < utf16Len) sb.append(",");
                sb.append("\n");
            }
            sb.append("  ]\n}\n");
            System.out.print(sb);
        }
    }

    /** 把有符号 long 的 nodeId 按无符号十进制输出（与 Go 的 uint64 对齐） */
    private static String unsigned(long v) {
        return java.lang.Long.toUnsignedString(v);
    }

    private static String jsonStr(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }
}
