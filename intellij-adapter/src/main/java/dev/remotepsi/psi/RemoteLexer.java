package dev.remotepsi.psi;

import com.intellij.lexer.LexerBase;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 远程 PSI 的轻量词法扫描器（方案 A：零 RPC、纯本地、UTF-16 对齐）。
 *
 * <p>输入是编辑器/Snapshot 的文本（Java char = UTF-16 code unit），与
 * IntelliJ Document 偏移语义一致。扫描逻辑对齐 Go toy lexer：
 * func/return 关键字、标识符（含 Unicode）、数字、括号/逗号/分号、空白。
 *
 * <p>本类只用于语法高亮与括号匹配，不构建 PSI 树（树来自 Snapshot）。
 */
public final class RemoteLexer extends LexerBase {
    private CharSequence buffer = "";
    private int bufferEnd = 0;
    private int tokenStart = 0;
    private int tokenEnd = 0;
    private int state = 0;
    private IElementType tokenType = null;

    @Override
    public void start(@NotNull CharSequence buffer, int startOffset, int endOffset, int initialState) {
        this.buffer = buffer;
        this.bufferEnd = endOffset;
        this.state = initialState;
        this.tokenStart = startOffset;
        this.tokenEnd = startOffset;
        advance();
    }

    @Override
    public int getState() { return state; }

    @Override
    public @Nullable IElementType getTokenType() { return tokenType; }

    @Override
    public int getTokenStart() { return tokenStart; }

    @Override
    public int getTokenEnd() { return tokenEnd; }

    @Override
    public void advance() {
        tokenStart = tokenEnd;
        if (tokenStart >= bufferEnd) {
            tokenType = null;
            return;
        }
        char c = buffer.charAt(tokenStart);
        // 空白
        if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f') {
            int i = tokenStart + 1;
            while (i < bufferEnd) {
                char d = buffer.charAt(i);
                if (d == ' ' || d == '\t' || d == '\n' || d == '\r' || d == '\f') i++;
                else break;
            }
            tokenEnd = i;
            tokenType = RemoteTokenTypes.WHITESPACE;
            return;
        }
        // 括号与标点
        switch (c) {
            case '{': case '}':
                single(RemoteTokenTypes.BRACE); return;
            case '(': case ')':
                single(RemoteTokenTypes.PAREN); return;
            case '[': case ']':
                single(RemoteTokenTypes.BRACKET); return;
            case ',':
                single(RemoteTokenTypes.COMMA); return;
            case ';':
                single(RemoteTokenTypes.SEMICOLON); return;
            case '+': case '-': case '*': case '/': case '=':
                single(RemoteTokenTypes.OPERATION); return;
            default:
                break;
        }
        // 数字
        if (c >= '0' && c <= '9') {
            int i = tokenStart + 1;
            while (i < bufferEnd && buffer.charAt(i) >= '0' && buffer.charAt(i) <= '9') i++;
            tokenEnd = i;
            tokenType = RemoteTokenTypes.NUMBER;
            return;
        }
        // 标识符（含 Unicode / 下划线），按 UTF-16 code unit 处理
        if (isIdentStart(c)) {
            int i = tokenStart + 1;
            while (i < bufferEnd && isIdentPart(buffer.charAt(i))) i++;
            tokenEnd = i;
            String text = sub(tokenStart, i);
            tokenType = ("func".equals(text) || "return".equals(text))
                    ? RemoteTokenTypes.KEYWORD : RemoteTokenTypes.IDENTIFIER;
            return;
        }
        // 未知字符：单 code unit，避免死循环（含 surrogate pair 拆分，逐 unit 消费）
        single(RemoteTokenTypes.BAD_CHARACTER);
    }

    private void single(IElementType type) {
        tokenEnd = tokenStart + 1;
        tokenType = type;
    }

    private String sub(int from, int to) {
        StringBuilder sb = new StringBuilder(to - from);
        for (int i = from; i < to; i++) sb.append(buffer.charAt(i));
        return sb.toString();
    }

    private static boolean isIdentStart(char c) {
        return c == '_' || Character.isLetter(c);
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    @Override
    public @NotNull CharSequence getBufferSequence() { return buffer; }

    @Override
    public int getBufferEnd() { return bufferEnd; }
}
