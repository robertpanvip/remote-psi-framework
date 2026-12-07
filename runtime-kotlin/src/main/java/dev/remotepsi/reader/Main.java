package dev.remotepsi.reader;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Java reader 进程入口：只读映射 Snapshot，输出实际读取结果 JSON 供比对。 */
public final class Main {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: Main <snapshot-path>");
            System.exit(2);
        }
        Path p = Path.of(args[0]);
        try (SnapshotReader r = SnapshotReader.open(p)) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"sessionId\": ").append(r.sessionId).append(",\n");
            sb.append("  \"documentId\": ").append(r.documentId).append(",\n");
            sb.append("  \"treeId\": ").append(r.treeId).append(",\n");
            sb.append("  \"snapshotId\": ").append(r.snapshotId).append(",\n");
            sb.append("  \"version\": ").append(r.documentVersion).append(",\n");
            sb.append("  \"languageId\": ").append(r.languageId).append(",\n");
            sb.append("  \"parserVersion\": ").append(r.parserVersion).append(",\n");
            sb.append("  \"segmentSize\": ").append(r.segmentSize()).append(",\n");
            sb.append("  \"segmentCount\": ").append(r.segmentCount()).append(",\n");
            sb.append("  \"nodeCount\": ").append(r.nodeTableCount).append(",\n");
            sb.append("  \"sourceUtf8Bytes\": ").append(r.sourceTextSize).append(",\n");
            sb.append("  \"sourceText\": ").append(jsonStr(r.sourceText())).append(",\n");
            sb.append("  \"nodes\": [\n");

            // 按 nodeId 排序输出，方便比对脚本不依赖数组顺序
            Map<Long, SnapshotReader.NodeView> sorted = new TreeMap<>();
            for (long i = 0; i < r.nodeTableCount; i++) sorted.put(r.nodeAt(i).nodeId(), r.nodeAt(i));
            boolean first = true;
            for (SnapshotReader.NodeView n : sorted.values()) {
                if (!first) sb.append(",\n");
                first = false;
                int startU16 = r.utf16OffsetAt(n.startByte());
                int endU16 = r.utf16OffsetAt(n.endByte());
                boolean utf16Ok = (startU16 == n.startUtf16() && endU16 == n.endUtf16());
                sb.append("    {\"nodeId\": ").append(n.nodeId())
                  .append(", \"typeId\": ").append(n.typeId())
                  .append(", \"name\": ").append(jsonStr(n.name()))
                  .append(", \"parentId\": ").append(n.parentIndex() == SnapshotReader.INVALID_INDEX ? 0 : r.nodeAt(n.parentIndex()).nodeId())
                  .append(", \"startUtf16\": ").append(n.startUtf16())
                  .append(", \"endUtf16\": ").append(n.endUtf16())
                  .append(", \"startByte\": ").append(n.startByte())
                  .append(", \"endByte\": ").append(n.endByte())
                  .append(", \"utf16Verified\": ").append(utf16Ok)
                  .append(", \"text\": ").append(jsonStr(r.textOf(n)))
                  .append("}");
            }
            sb.append("\n  ]\n}\n");
            System.out.print(sb);
        }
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
