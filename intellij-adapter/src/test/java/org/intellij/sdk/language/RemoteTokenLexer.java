// 研究分支 PoC：由 Go token 流驱动的 Lexer。
//
// 关键结论验证点：IntelliJ PsiBuilderFactoryImpl.createBuilder(def, lexer, text)
// 接受任意 Lexer 实现。只要把 Go 输出的 token 包装成 Lexer，PsiBuilder 就
// 能在完全不执行 Java 侧词法逻辑的情况下消费外部 token 流。
package org.intellij.sdk.language;

import com.intellij.lexer.Lexer;
import com.intellij.lexer.LexerPosition;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;

import java.util.List;

final class RemoteTokenLexer extends Lexer {
    private final List<NativeBuildProtocol.Token> tokens;
    private CharSequence buffer;
    private int index = -1;

    RemoteTokenLexer(List<NativeBuildProtocol.Token> tokens) {
        this.tokens = tokens;
    }

    @Override
    public void start(CharSequence buffer, int startOffset, int endOffset, int initialState) {
        this.buffer = buffer;
        this.index = -1;
        advance();
    }

    @Override
    public int getState() {
        return 0;
    }

    @Override
    public IElementType getTokenType() {
        return index >= 0 && index < tokens.size() ? tokens.get(index).type : null;
    }

    @Override
    public int getTokenStart() {
        return tokens.get(index).start;
    }

    @Override
    public int getTokenEnd() {
        return tokens.get(index).end;
    }

    @Override
    public void advance() {
        index++;
    }

    @Override
    public LexerPosition getCurrentPosition() {
        final int off = index >= 0 && index < tokens.size() ? tokens.get(index).start : 0;
        return new LexerPosition() {
            @Override public int getOffset() { return off; }
            @Override public int getState() { return 0; }
        };
    }

    @Override
    public void restore(@NotNull LexerPosition position) {
        for (int i = 0; i < tokens.size(); i++) {
            if (tokens.get(i).start == position.getOffset()) {
                index = i;
                return;
            }
        }
        index = tokens.size();
    }

    @Override
    public CharSequence getBufferSequence() {
        return buffer;
    }

    @Override
    public int getBufferEnd() {
        return buffer == null ? 0 : buffer.length();
    }
}
