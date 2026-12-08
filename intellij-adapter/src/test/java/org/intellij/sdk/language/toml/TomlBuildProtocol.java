// 研究分支 research/pk-builder-native-ast：TOML 语义生态 PoC。
// 解析 emitbuild_toml 的 SRC/TOK/EVT 协议；elementType 名称通过反射映射到
// IDEA 官方 TOML 插件的真实 IElementType（TomlElementTypes 字段），
// 从而让构建出的原生 AST 直接使用官方具体 PSI 类。
package org.intellij.sdk.language.toml;

import com.intellij.ide.plugins.PluginManagerCore;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

public final class TomlBuildProtocol {
    public static final class Token {
        public final IElementType type;
        public final int start, end;
        Token(IElementType type, int start, int end) { this.type = type; this.start = start; this.end = end; }
    }

    public enum Kind { START, ADV, END }

    public static final class Event {
        public final Kind kind;
        public final IElementType type;
        public final int start, end;
        Event(Kind kind, IElementType type, int start, int end) {
            this.kind = kind; this.type = type; this.start = start; this.end = end;
        }
    }

    public final String src;
    public final List<Token> tokens = new ArrayList<>();
    public final List<Event> events = new ArrayList<>();

    private TomlBuildProtocol(String src) { this.src = src; }

    private static ClassLoader tomlLoader() {
        ClassLoader cl = PluginManagerCore.getPlugin(PluginId.getId("org.toml.lang")).getPluginClassLoader();
        if (cl == null) throw new IllegalStateException("toml plugin classloader unavailable");
        return cl;
    }

    private static volatile Class<?> elementTypesClass;

    /** elementType 名称 -> 官方 IElementType。 */
    @Nullable
    public static IElementType typeOf(String name) {
        if (elementTypesClass == null) {
            try {
                elementTypesClass = tomlLoader().loadClass("org.toml.lang.psi.TomlElementTypes");
            } catch (ClassNotFoundException e) {
                throw new RuntimeException(e);
            }
        }
        // 平台通用类型
        if ("WHITE_SPACE".equals(name)) return TokenType.WHITE_SPACE;
        if ("BAD_CHARACTER".equals(name)) return TokenType.BAD_CHARACTER;
        if ("ERROR_ELEMENT".equals(name)) return TokenType.ERROR_ELEMENT;
        // 标点：官方字段名
        String field;
        switch (name) {
            case "=": field = "EQ"; break;
            case "[": field = "L_BRACKET"; break;
            case "]": field = "R_BRACKET"; break;
            case "{": field = "L_CURLY"; break;
            case "}": field = "R_CURLY"; break;
            case ",": field = "COMMA"; break;
            case ".": field = "DOT"; break;
            case "FILE": return FileNodeTypeHolder.get();
            default: field = name; break;
        }
        try {
            Field f = elementTypesClass.getField(field);
            return (IElementType) f.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("unknown TOML elementType: " + name + " (field " + field + ")", e);
        }
    }

    /** FILE 节点类型由官方 TomlParserDefinition.getFileNodeType() 提供。 */
    private static final class FileNodeTypeHolder {
        private static IElementType get() {
            try {
                ClassLoader cl = tomlLoader();
                Object def = cl.loadClass("org.toml.lang.parse.TomlParserDefinition")
                        .getDeclaredConstructor().newInstance();
                return (IElementType) def.getClass().getMethod("getFileNodeType").invoke(def);
            } catch (ReflectiveOperationException e) {
                throw new RuntimeException(e);
            }
        }
    }

    public static TomlBuildProtocol parse(String text) {
        String[] lines = text.split("\n", -1);
        String src = null;
        TomlBuildProtocol p = null;
        for (String line : lines) {
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            switch (f[0]) {
                case "SRC":
                    src = new String(Base64.getDecoder().decode(f[1]), StandardCharsets.UTF_8);
                    p = new TomlBuildProtocol(src);
                    break;
                case "TOK":
                    p.tokens.add(new Token(typeOf(f[2]), Integer.parseInt(f[3]), Integer.parseInt(f[4])));
                    break;
                case "EVT":
                    p.events.add(new Event(Kind.valueOf(f[1]), typeOf(f[2]),
                            Integer.parseInt(f[3]), Integer.parseInt(f[4])));
                    break;
                default:
                    throw new IllegalArgumentException("bad protocol line: " + line);
            }
        }
        if (p == null) throw new IllegalArgumentException("missing SRC in protocol");
        return p;
    }
}
