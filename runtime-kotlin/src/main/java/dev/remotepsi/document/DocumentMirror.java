package dev.remotepsi.document;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Java 侧文档镜像：用 Java 原生 UTF-16（String 内部就是 UTF-16 code unit）应用 TextEdit。
 *
 * <p>这是 Phase 6 双向校验的关键：Go 侧用 UTF-16→UTF-8 映射应用同一组 TextEdit，
 * 两侧结果必须逐字节相同。Java 的 {@code String.substring} 以 UTF-16 code unit 为单位，
 * 天然与 IntelliJ Document 偏移语义一致，因此它可作为独立的"权威参考实现"。
 */
public final class DocumentMirror {
    private String source;

    public DocumentMirror(String source) {
        this.source = source;
    }

    public String source() { return source; }

    /** 在本地应用编辑（按起点降序，避免偏移漂移）。 */
    public String applyLocal(List<TextEdit> edits) {
        List<TextEdit> sorted = new ArrayList<>(edits);
        for (TextEdit e : sorted) {
            if (e.endUtf16 < e.startUtf16 || e.startUtf16 < 0 || e.endUtf16 > source.length()) {
                throw new IllegalArgumentException("invalid edit range: " + e);
            }
        }
        sorted.sort(Comparator.comparingInt((TextEdit e) -> e.startUtf16).reversed());
        String out = source;
        for (TextEdit e : sorted) {
            out = out.substring(0, e.startUtf16) + e.replacement + out.substring(e.endUtf16);
        }
        return out;
    }

    /** 提交编辑：应用本地并更新镜像（仅当与远端确认一致后调用）。 */
    public void commit(String confirmedSource) {
        this.source = confirmedSource;
    }

    /** 便于测试的 builder。 */
    public static TextEdit edit(int start, int end, String replacement) {
        return new TextEdit(start, end, replacement);
    }

    public static List<TextEdit> edits(TextEdit... es) {
        return Arrays.asList(es);
    }
}
