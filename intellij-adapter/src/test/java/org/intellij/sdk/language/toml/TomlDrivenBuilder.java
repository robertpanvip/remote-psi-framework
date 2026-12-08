// 研究分支 research/pk-builder-native-ast：TOML 事件驱动的 Lexer + PsiParser。
// 与 Simple 版同构，只是 elementType 映射到官方 TOML 插件类型。
package org.intellij.sdk.language.toml;

import com.intellij.lang.ASTNode;
import com.intellij.lang.PsiBuilder;
import com.intellij.lang.PsiParser;
import com.intellij.lexer.Lexer;
import com.intellij.lexer.LexerPosition;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/** 由 Go TOML token 流驱动的 Lexer。 */
final class TomlRemoteLexer extends Lexer {
    private final List<TomlBuildProtocol.Token> tokens;
    private CharSequence buffer;
    private int index = -1;

    TomlRemoteLexer(List<TomlBuildProtocol.Token> tokens) { this.tokens = tokens; }

    @Override public void start(CharSequence buffer, int startOffset, int endOffset, int initialState) {
        this.buffer = buffer;
        this.index = -1;
        advance();
    }
    @Override public int getState() { return 0; }
    @Override public IElementType getTokenType() {
        return index >= 0 && index < tokens.size() ? tokens.get(index).type : null;
    }
    @Override public int getTokenStart() { return tokens.get(index).start; }
    @Override public int getTokenEnd() { return tokens.get(index).end; }
    @Override public void advance() { index++; }
    @Override public LexerPosition getCurrentPosition() {
        final int off = index >= 0 && index < tokens.size() ? tokens.get(index).start : 0;
        return new LexerPosition() {
            @Override public int getOffset() { return off; }
            @Override public int getState() { return 0; }
        };
    }
    @Override public void restore(@NotNull LexerPosition position) {
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).start == position.getOffset()) { index = i; return; }
        }
        index = tokens.size();
    }
    @Override public CharSequence getBufferSequence() { return buffer; }
    @Override public int getBufferEnd() { return buffer == null ? 0 : buffer.length(); }
}

/** 只消费 Go 事件、不做语法分析的 PsiParser。 */
final class TomlEventParser implements PsiParser {
    private final List<TomlBuildProtocol.Event> events;
    private int mismatches;

    TomlEventParser(List<TomlBuildProtocol.Event> events) { this.events = events; }
    int mismatches() { return mismatches; }

    @Override
    public ASTNode parse(IElementType root, PsiBuilder b) {
        Deque<PsiBuilder.Marker> stack = new ArrayDeque<>();
        for (TomlBuildProtocol.Event e : events) {
            switch (e.kind) {
                case START:
                    stack.push(b.mark());
                    break;
                case ADV:
                    IElementType actual = b.getTokenType();
                    if (actual == null || actual != e.type) {
                        mismatches++;
                        if (mismatches <= 5) {
                            System.out.println("[TOML-POC] token mismatch: want=" + e.type + " got=" + actual);
                        }
                    }
                    b.advanceLexer();
                    break;
                case END:
                    stack.pop().done(e.type);
                    break;
            }
        }
        if (!stack.isEmpty()) throw new IllegalStateException("unclosed markers: " + stack.size());
        return b.getTreeBuilt();
    }
}
