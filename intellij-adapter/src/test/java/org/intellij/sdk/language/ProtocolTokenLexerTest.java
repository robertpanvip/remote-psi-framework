// 评审 P1-3 回归：ProtocolTokenLexer 在空 token 流 / 消费完 EOF / restore 时
// 不得越界抛异常，且 EOF 位置必须归一到 buffer.length（而非误回开头）。
package org.intellij.sdk.language;

import com.intellij.lexer.LexerPosition;
import com.intellij.psi.tree.IElementType;
import dev.remotepsi.nativeast.ProtocolToken;
import dev.remotepsi.nativeast.ProtocolTokenLexer;
import dev.remotepsi.nativeast.RemoteElementTypes;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class ProtocolTokenLexerTest {

    private static ProtocolToken tok(String name, int s, int e) {
        IElementType t = RemoteElementTypes.token(name);
        return new ProtocolToken(t, s, e);
    }

    @Test
    public void testConsumePastEndReturnsEofWithoutThrow() {
        String src = "abc";
        List<ProtocolToken> toks = Arrays.asList(tok("ID", 0, 3));
        ProtocolTokenLexer lexer = new ProtocolTokenLexer(toks);
        lexer.start(src, 0, src.length(), 0);

        assertNotNull(lexer.getTokenType());
        assertEquals(0, lexer.getTokenStart());
        assertEquals(3, lexer.getTokenEnd());

        lexer.advance(); // -> EOF
        assertNull("EOF 无 token type", lexer.getTokenType());
        assertEquals("EOF start = buffer.length", src.length(), lexer.getTokenStart());
        assertEquals("EOF end = buffer.length", src.length(), lexer.getTokenEnd());

        lexer.advance(); // 再次 advance 仍不越界
        assertEquals(src.length(), lexer.getTokenStart());
    }

    @Test
    public void testEmptyTokenStreamIsSafe() {
        String src = "xyz";
        ProtocolTokenLexer lexer = new ProtocolTokenLexer(new ArrayList<>());
        lexer.start(src, 0, src.length(), 0);
        assertNull(lexer.getTokenType());
        assertEquals(src.length(), lexer.getTokenStart());
        assertEquals(src.length(), lexer.getTokenEnd());
        assertEquals(src.length(), lexer.getCurrentPosition().getOffset());
    }

    @Test
    public void testPositionAndRestoreRoundTrip() {
        String src = "abcdef";
        List<ProtocolToken> toks = Arrays.asList(tok("A", 0, 2), tok("B", 2, 4), tok("C", 4, 6));
        ProtocolTokenLexer lexer = new ProtocolTokenLexer(toks);
        lexer.start(src, 0, src.length(), 0);
        assertEquals(0, lexer.getTokenStart());

        lexer.advance();
        assertEquals(2, lexer.getTokenStart());
        LexerPosition saved = lexer.getCurrentPosition();
        assertEquals(2, saved.getOffset());

        lexer.advance();
        assertEquals(4, lexer.getTokenStart());

        lexer.restore(saved);
        assertEquals("restore 回到 offset 2 的 token", 2, lexer.getTokenStart());
    }

    @Test
    public void testRestoreEofPositionGoesToEnd() {
        String src = "ab";
        List<ProtocolToken> toks = Arrays.asList(tok("A", 0, 2));
        ProtocolTokenLexer lexer = new ProtocolTokenLexer(toks);
        lexer.start(src, 0, src.length(), 0);
        lexer.advance();
        LexerPosition eof = lexer.getCurrentPosition();
        assertEquals(src.length(), eof.getOffset());

        lexer.restore(eof);
        assertNull("EOF restore 后无 token", lexer.getTokenType());
        assertEquals(src.length(), lexer.getTokenStart());
    }
}
