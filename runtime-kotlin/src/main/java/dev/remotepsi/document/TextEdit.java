package dev.remotepsi.document;

/** 一次文本替换，区间以 UTF-16 code unit 计（与 IntelliJ Document 一致）。 */
public final class TextEdit {
    public final int startUtf16;
    public final int endUtf16;
    public final String replacement;

    public TextEdit(int startUtf16, int endUtf16, String replacement) {
        this.startUtf16 = startUtf16;
        this.endUtf16 = endUtf16;
        this.replacement = replacement;
    }

    /** 便捷构造器。 */
    public static TextEdit edit(int start, int end, String replacement) {
        return new TextEdit(start, end, replacement);
    }

    @Override public String toString() {
        return "TextEdit[" + startUtf16 + "," + endUtf16 + ")=\"" + replacement + "\"";
    }
}
