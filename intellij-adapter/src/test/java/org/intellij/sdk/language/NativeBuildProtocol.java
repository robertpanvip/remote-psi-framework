// 研究分支 research/pk-builder-native-ast：Go -> IntelliJ PsiBuilder 构建协议。
//
// Go 侧（runtime-go/cmd/emitbuild）输出 token 流 + 语法事件；本类解析该协议，
// 并把 elementType 名称映射回官方 Simple Language 的 IElementType 常量。
package org.intellij.sdk.language;

import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import org.intellij.sdk.language.psi.SimpleTypes;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

final class NativeBuildProtocol {
    static final class Token {
        final IElementType type;
        final int start;
        final int end;

        Token(IElementType type, int start, int end) {
            this.type = type;
            this.start = start;
            this.end = end;
        }
    }

    enum Kind { START, ADV, END }

    static final class Event {
        final Kind kind;
        final String typeName;
        final int start;
        final int end;

        Event(Kind kind, String typeName, int start, int end) {
            this.kind = kind;
            this.typeName = typeName;
            this.start = start;
            this.end = end;
        }
    }

    final String src;
    final List<Token> tokens;
    final List<Event> events;

    private NativeBuildProtocol(String src, List<Token> tokens, List<Event> events) {
        this.src = src;
        this.tokens = tokens;
        this.events = events;
    }

    static IElementType typeOf(String name) {
        switch (name) {
            case "SIMPLE_FILE": return SimpleMinDefinition.FILE;
            case "PROPERTY": return SimpleTypes.PROPERTY;
            case "COMMENT": return SimpleTypes.COMMENT;
            case "CRLF": return SimpleTypes.CRLF;
            case "KEY": return SimpleTypes.KEY;
            case "SEPARATOR": return SimpleTypes.SEPARATOR;
            case "VALUE": return SimpleTypes.VALUE;
            case "WHITE_SPACE": return TokenType.WHITE_SPACE;
            case "BAD_CHARACTER": return TokenType.BAD_CHARACTER;
            case "ERROR_ELEMENT": return TokenType.ERROR_ELEMENT;
            default: throw new IllegalArgumentException("unknown elementType: " + name);
        }
    }

    /** 与 SimpleParsingDumpTest.norm 一致的规范化名称，用于逐节点对比。 */
    static String norm(IElementType t) {
        String s = t.toString();
        int dot = s.lastIndexOf('.');
        if (dot >= 0) s = s.substring(dot + 1);
        if (s.equals("FILE") || s.contains("file")) s = "SIMPLE_FILE";
        return s;
    }

    static NativeBuildProtocol parse(String text) {
        String src = null;
        List<Token> tokens = new ArrayList<>();
        List<Event> events = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            switch (f[0]) {
                case "SRC":
                    src = new String(Base64.getDecoder().decode(f[1]), java.nio.charset.StandardCharsets.UTF_8);
                    break;
                case "TOK":
                    tokens.add(new Token(typeOf(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])));
                    break;
                case "EVT":
                    events.add(new Event(Kind.valueOf(f[1]), f[2],
                            Integer.parseInt(f[3]), Integer.parseInt(f[4])));
                    break;
                default:
                    throw new IllegalArgumentException("bad protocol line: " + line);
            }
        }
        if (src == null) throw new IllegalArgumentException("missing SRC in protocol");
        return new NativeBuildProtocol(src, tokens, events);
    }
}
