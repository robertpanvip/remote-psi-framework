package dev.remotepsi.lifecycle;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极简 JSON 解析器/构造器，仅用于 Phase 5 控制通道（避免引入第三方依赖）。
 * 支持对象、数组、字符串、数字（Long/Double）、布尔、null。
 */
public final class Json {
    private Json() {}

    public static Map<String, Object> parseObject(String s) {
        Object v = new Parser(s).parseValue();
        if (!(v instanceof Map)) throw new IllegalArgumentException("not a JSON object: " + s);
        @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) v;
        return m;
    }

    public static long asLong(Object v) {
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof BigInteger) return ((BigInteger) v).longValue(); // 取低 64 位（无符号位模式）
        if (v instanceof String) {
            String s = (String) v;
            try { return Long.parseLong(s); }
            catch (NumberFormatException e) { return new BigInteger(s).longValue(); }
        }
        throw new IllegalArgumentException("not a number: " + v);
    }

    public static boolean asBool(Object v) {
        return Boolean.TRUE.equals(v);
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object v) {
        if (v instanceof List) return (List<Object>) v;
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        if (v instanceof Map) return (Map<String, Object>) v;
        return new LinkedHashMap<>();
    }

    /** 构造一个控制命令 JSON（字符串值做最小转义）。 */
    public static String cmd(String op, Object... kv) {
        StringBuilder b = new StringBuilder("{");
        b.append("\"op\":").append(quote(op));
        for (int i = 0; i + 1 < kv.length; i += 2) {
            b.append(',').append(quote((String) kv[i])).append(':').append(toJson(kv[i + 1]));
        }
        return b.append('}').toString();
    }

    /** 公开 JSON 字符串转义（Runtime SPI 组装命令用）。 */
    public static String quoteValue(String s) { return quote(s); }

    private static String toJson(Object v) {
        if (v == null) return "null";
        if (v instanceof Number || v instanceof Boolean) return v.toString();
        return quote(v.toString());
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

    private static final class Parser {
        private final String s;
        private int i;

        Parser(String s) { this.s = s; }

        Object parseValue() {
            skipWs();
            if (i >= s.length()) throw new IllegalArgumentException("unexpected end");
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> { expect("true"); yield Boolean.TRUE; }
                case 'f' -> { expect("false"); yield Boolean.FALSE; }
                case 'n' -> { expect("null"); yield null; }
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; skipWs();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                skipWs();
                String key = parseString();
                skipWs();
                if (s.charAt(i) != ':') throw new IllegalArgumentException("expected ':' @ " + i);
                i++;
                Object val = parseValue();
                m.put(key, val);
                skipWs();
                char c = s.charAt(i++);
                if (c == '}') break;
                if (c != ',') throw new IllegalArgumentException("expected ',' or '}' @ " + (i - 1));
            }
            return m;
        }

        private List<Object> parseArray() {
            List<Object> a = new ArrayList<>();
            i++; skipWs();
            if (i < s.length() && s.charAt(i) == ']') { i++; return a; }
            while (true) {
                a.add(parseValue());
                skipWs();
                char c = s.charAt(i++);
                if (c == ']') break;
                if (c != ',') throw new IllegalArgumentException("expected ',' or ']' @ " + (i - 1));
            }
            return a;
        }

        private String parseString() {
            skipWs();
            if (s.charAt(i) != '"') throw new IllegalArgumentException("expected '\"' @ " + i);
            i++;
            StringBuilder b = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"' -> b.append('"');
                        case '\\' -> b.append('\\');
                        case '/' -> b.append('/');
                        case 'n' -> b.append('\n');
                        case 'r' -> b.append('\r');
                        case 't' -> b.append('\t');
                        case 'u' -> {
                            int code = Integer.parseInt(s.substring(i, i + 4), 16);
                            i += 4;
                            b.append((char) code);
                        }
                        default -> b.append(e);
                    }
                } else {
                    b.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Object parseNumber() {
            int start = i;
            while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '-'
                    || s.charAt(i) == '+' || s.charAt(i) == '.' || s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
            }
            String num = s.substring(start, i);
            if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) {
                return Double.parseDouble(num);
            }
            try {
                return Long.parseLong(num);
            } catch (NumberFormatException e) {
                // 无符号 uint64 位模式可能 > Long.MAX_VALUE：用 BigInteger 保存，
                // asLong() 时取低 64 位，保持不透明位模式语义（禁止数值比较）。
                return new BigInteger(num);
            }
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, i)) throw new IllegalArgumentException("expected " + lit + " @ " + i);
            i += lit.length();
        }

        private void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }
    }
}
