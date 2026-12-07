package dev.remotepsi.psi;

import com.intellij.lexer.Lexer;
import com.intellij.openapi.editor.DefaultLanguageHighlighterColors;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.fileTypes.SyntaxHighlighterBase;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.Map;

/**
 * 远程 PSI 语法高亮：token 到颜色的静态映射（零 RPC）。
 */
public final class RemoteSyntaxHighlighter extends SyntaxHighlighterBase {
    public static final TextAttributesKey KEYWORD =
            TextAttributesKey.createTextAttributesKey("RPSI.KEYWORD", DefaultLanguageHighlighterColors.KEYWORD);
    public static final TextAttributesKey IDENTIFIER =
            TextAttributesKey.createTextAttributesKey("RPSI.IDENTIFIER", DefaultLanguageHighlighterColors.IDENTIFIER);
    public static final TextAttributesKey NUMBER =
            TextAttributesKey.createTextAttributesKey("RPSI.NUMBER", DefaultLanguageHighlighterColors.NUMBER);
    public static final TextAttributesKey BRACE =
            TextAttributesKey.createTextAttributesKey("RPSI.BRACE", DefaultLanguageHighlighterColors.BRACES);
    public static final TextAttributesKey PAREN =
            TextAttributesKey.createTextAttributesKey("RPSI.PAREN", DefaultLanguageHighlighterColors.PARENTHESES);
    public static final TextAttributesKey BRACKET =
            TextAttributesKey.createTextAttributesKey("RPSI.BRACKET", DefaultLanguageHighlighterColors.BRACKETS);
    public static final TextAttributesKey COMMA =
            TextAttributesKey.createTextAttributesKey("RPSI.COMMA", DefaultLanguageHighlighterColors.COMMA);
    public static final TextAttributesKey SEMICOLON =
            TextAttributesKey.createTextAttributesKey("RPSI.SEMICOLON", DefaultLanguageHighlighterColors.SEMICOLON);
    public static final TextAttributesKey OPERATION =
            TextAttributesKey.createTextAttributesKey("RPSI.OPERATION", DefaultLanguageHighlighterColors.OPERATION_SIGN);
    public static final TextAttributesKey BAD_CHARACTER =
            TextAttributesKey.createTextAttributesKey("RPSI.BAD_CHARACTER", DefaultLanguageHighlighterColors.INVALID_STRING_ESCAPE);

    private static final Map<IElementType, TextAttributesKey> ATTRS = new HashMap<>();
    static {
        ATTRS.put(RemoteTokenTypes.KEYWORD, KEYWORD);
        ATTRS.put(RemoteTokenTypes.IDENTIFIER, IDENTIFIER);
        ATTRS.put(RemoteTokenTypes.NUMBER, NUMBER);
        ATTRS.put(RemoteTokenTypes.BRACE, BRACE);
        ATTRS.put(RemoteTokenTypes.PAREN, PAREN);
        ATTRS.put(RemoteTokenTypes.BRACKET, BRACKET);
        ATTRS.put(RemoteTokenTypes.COMMA, COMMA);
        ATTRS.put(RemoteTokenTypes.SEMICOLON, SEMICOLON);
        ATTRS.put(RemoteTokenTypes.OPERATION, OPERATION);
        ATTRS.put(RemoteTokenTypes.BAD_CHARACTER, BAD_CHARACTER);
    }

    @Override
    public @NotNull Lexer getHighlightingLexer() {
        return new RemoteLexer();
    }

    @Override
    public TextAttributesKey @NotNull [] getTokenHighlights(IElementType tokenType) {
        return pack(ATTRS.get(tokenType));
    }
}
