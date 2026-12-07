package dev.remotepsi.document;

import dev.remotepsi.lifecycle.ControlChannel;
import dev.remotepsi.lifecycle.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Phase 6 文档同步客户端：经控制通道向 Go documentserver 发送 CHANGE_DOCUMENT，
 * 并把 Go 应用 TextEdit 后的结果与 Java 原生 UTF-16 应用结果做逐字节比对。
 */
public final class DocumentSyncClient implements AutoCloseable {
    private final ControlChannel channel;
    private final long sessionId;
    private final long documentId;
    private final long treeId;
    private long snapshotId;
    private long version;

    public DocumentSyncClient(ControlChannel channel, long sessionId, long documentId, long treeId) {
        this.channel = channel;
        this.sessionId = sessionId;
        this.documentId = documentId;
        this.treeId = treeId;
    }

    /** 打开文档并发布初始快照。 */
    public Map<String, Object> open(String source, long version, long snapshotId, String dir) throws IOException {
        this.version = version;
        this.snapshotId = snapshotId;
        Map<String, Object> r = channel.call(Json.cmd("OPEN_DOCUMENT",
                "documentId", documentId, "treeId", treeId, "sessionId", sessionId,
                "version", version, "snapshotId", snapshotId, "source", source, "dir", dir));
        this.version = Json.asLong(r.get("version"));
        this.snapshotId = Json.asLong(r.get("snapshotId"));
        return r;
    }

    /** 发送一次变更，返回 Go 响应（含新 version/snapshotId/sourceText/ID 复用统计）。 */
    public Map<String, Object> change(String dir, long version, List<TextEdit> edits) throws IOException {
        String cmd = buildChangeCommand(dir, version, edits);
        Map<String, Object> r = channel.call(cmd);
        if (Json.asBool(r.get("ok"))) {
            this.version = Json.asLong(r.get("version"));
            this.snapshotId = Json.asLong(r.get("snapshotId"));
        }
        return r;
    }

    /** 预期失败的变更（越界/重叠/乱序），不抛异常。 */
    public Map<String, Object> changeRaw(String dir, long version, List<TextEdit> edits) throws IOException {
        return channel.callRaw(buildChangeCommand(dir, version, edits));
    }

    private String buildChangeCommand(String dir, long version, List<TextEdit> edits) {
        StringBuilder b = new StringBuilder("{");
        b.append("\"op\":\"CHANGE_DOCUMENT\"");
        b.append(",\"documentId\":").append(documentId);
        b.append(",\"sessionId\":").append(sessionId);
        b.append(",\"version\":").append(version);
        b.append(",\"dir\":").append(quote(dir));
        b.append(",\"edits\":[");
        for (int i = 0; i < edits.size(); i++) {
            TextEdit e = edits.get(i);
            if (i > 0) b.append(',');
            b.append("{\"startUtf16\":").append(e.startUtf16)
             .append(",\"endUtf16\":").append(e.endUtf16)
             .append(",\"replacement\":").append(quote(e.replacement))
             .append('}');
        }
        b.append("]}");
        return b.toString();
    }

    /** 从 Go 响应里取 sourceText 并按 UTF-8 字节比较（逐字节相等即文本等价）。 */
    public static boolean sourceBytesEqual(Map<String, Object> resp, String javaSource) {
        Object st = resp.get("sourceText");
        if (!(st instanceof String)) return false;
        byte[] go = ((String) st).getBytes(StandardCharsets.UTF_8);
        byte[] java = javaSource.getBytes(StandardCharsets.UTF_8);
        return Arrays.equals(go, java);
    }

    private static String quote(String s) {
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

    public long version() { return version; }
    public long snapshotId() { return snapshotId; }

    @Override public void close() throws IOException {
        channel.close();
    }
}
