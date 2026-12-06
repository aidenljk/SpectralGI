import java.util.*;

/** Minimal JSON reader (objects -> LinkedHashMap, arrays -> ArrayList, numbers -> Double) for the game's model files. */
final class Json {
    private final String s;
    private int i;
    private Json(String s) { this.s = s; }

    static Object parse(String text) { Json j = new Json(text); Object v = j.value(); return v; }

    private void ws() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) ++i; }

    private Object value() {
        ws();
        char c = s.charAt(i);
        if (c == '{') {
            ++i; Map<String, Object> m = new LinkedHashMap<>();
            ws(); if (s.charAt(i) == '}') { ++i; return m; }
            while (true) {
                ws(); String k = string(); ws(); ++i;   // ':'
                m.put(k, value()); ws();
                if (s.charAt(i++) == '}') return m;
            }
        }
        if (c == '[') {
            ++i; List<Object> l = new ArrayList<>();
            ws(); if (s.charAt(i) == ']') { ++i; return l; }
            while (true) {
                l.add(value()); ws();
                if (s.charAt(i++) == ']') return l;
            }
        }
        if (c == '"') return string();
        if (s.startsWith("true", i)) { i += 4; return Boolean.TRUE; }
        if (s.startsWith("false", i)) { i += 5; return Boolean.FALSE; }
        if (s.startsWith("null", i)) { i += 4; return null; }
        int start = i;
        while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) ++i;
        return Double.parseDouble(s.substring(start, i));
    }

    private String string() {
        StringBuilder b = new StringBuilder();
        ++i;
        while (true) {
            char c = s.charAt(i++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                char e = s.charAt(i++);
                switch (e) {
                    case 'n' -> b.append('\n'); case 't' -> b.append('\t'); case 'r' -> b.append('\r');
                    case 'b' -> b.append('\b'); case 'f' -> b.append('\f');
                    case 'u' -> { b.append((char)Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; }
                    default -> b.append(e);
                }
            } else b.append(c);
        }
    }

    @SuppressWarnings("unchecked") static Map<String, Object> obj(Object o) { return (Map<String, Object>) o; }
    @SuppressWarnings("unchecked") static List<Object> arr(Object o) { return (List<Object>) o; }
    static float num(Object o, float def) { return o == null ? def : ((Double) o).floatValue(); }
}
