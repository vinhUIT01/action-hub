package app.actionhub;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal JSON parser/writer for the hub protocol (flat objects with
 * string/number/boolean/null fields; nested objects/arrays also parse).
 * Pure Java: org.json exists on Android but not on the JVM test classpath,
 * and the protocol needs nothing more than this.
 */
public final class Json {
    private Json() {}

    public static final class ParseException extends Exception {
        private static final long serialVersionUID = 1L;
        public ParseException(String msg) { super(msg); }
    }

    /** Parse a JSON object into Map&lt;String,Object&gt; (String/Long/Double/Boolean/null/Map/List). */
    public static Map<String, Object> parseObject(String s) throws ParseException {
        Parser p = new Parser(s);
        p.skipWs();
        Map<String, Object> obj = p.object();
        p.skipWs();
        if (!p.atEnd()) throw new ParseException("trailing data at " + p.pos);
        return obj;
    }

    public static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof String ? (String) v : null;
    }

    public static long lng(Map<String, Object> m, String key, long fallback) {
        Object v = m.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        return fallback;
    }

    public static boolean bool(Map<String, Object> m, String key, boolean fallback) {
        Object v = m.get(key);
        return v instanceof Boolean ? (Boolean) v : fallback;
    }

    /** JSON string literal (with quotes) for {@code s}; null becomes {@code null}. */
    public static String quote(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) { this.s = s == null ? "" : s; }

        boolean atEnd() { return pos >= s.length(); }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        private char next() throws ParseException {
            if (atEnd()) throw new ParseException("unexpected end");
            return s.charAt(pos++);
        }

        private void expect(char c) throws ParseException {
            skipWs();
            if (next() != c) throw new ParseException("expected '" + c + "' at " + (pos - 1));
        }

        Map<String, Object> object() throws ParseException {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (!atEnd() && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipWs();
                String key = string();
                expect(':');
                map.put(key, value());
                skipWs();
                char c = next();
                if (c == '}') return map;
                if (c != ',') throw new ParseException("expected ',' or '}' at " + (pos - 1));
            }
        }

        private List<Object> array() throws ParseException {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWs();
            if (!atEnd() && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                list.add(value());
                skipWs();
                char c = next();
                if (c == ']') return list;
                if (c != ',') throw new ParseException("expected ',' or ']' at " + (pos - 1));
            }
        }

        private Object value() throws ParseException {
            skipWs();
            if (atEnd()) throw new ParseException("unexpected end in value");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': literal("true"); return Boolean.TRUE;
                case 'f': literal("false"); return Boolean.FALSE;
                case 'n': literal("null"); return null;
                default: return number();
            }
        }

        private void literal(String lit) throws ParseException {
            if (!s.startsWith(lit, pos)) throw new ParseException("bad literal at " + pos);
            pos += lit.length();
        }

        private Object number() throws ParseException {
            int start = pos;
            if (!atEnd() && s.charAt(pos) == '-') pos++;
            boolean floating = false;
            while (!atEnd()) {
                char c = s.charAt(pos);
                if (c >= '0' && c <= '9') pos++;
                else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    if (c == '.' || c == 'e' || c == 'E') floating = true;
                    pos++;
                } else break;
            }
            if (pos == start) throw new ParseException("bad value at " + start);
            String num = s.substring(start, pos);
            try {
                return floating ? (Object) Double.valueOf(num) : (Object) Long.valueOf(num);
            } catch (NumberFormatException e) {
                throw new ParseException("bad number '" + num + "'");
            }
        }

        private String string() throws ParseException {
            if (next() != '"') throw new ParseException("expected string at " + (pos - 1));
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) throw new ParseException("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (atEnd()) throw new ParseException("unterminated escape");
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': {
                        if (pos + 4 > s.length()) throw new ParseException("bad \\u escape");
                        int cp;
                        try {
                            cp = Integer.parseInt(s.substring(pos, pos + 4), 16);
                        } catch (NumberFormatException ex) {
                            throw new ParseException("bad \\u escape");
                        }
                        pos += 4;
                        // Combine a surrogate pair when present.
                        if (Character.isHighSurrogate((char) cp)
                                && pos + 6 <= s.length()
                                && s.charAt(pos) == '\\' && s.charAt(pos + 1) == 'u') {
                            try {
                                int lo = Integer.parseInt(s.substring(pos + 2, pos + 6), 16);
                                if (Character.isLowSurrogate((char) lo)) {
                                    sb.append((char) cp).append((char) lo);
                                    pos += 6;
                                    break;
                                }
                            } catch (NumberFormatException ignored) { /* fall through */ }
                        }
                        sb.append((char) cp);
                        break;
                    }
                    default: throw new ParseException("bad escape \\" + e);
                }
            }
        }
    }
}
