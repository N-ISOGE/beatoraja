package chickpkg.toml;

import java.io.IOException;
import java.util.*;

/**
 * Zero-dependency subset TOML v1.0 parser and writer scoped strictly to plugins/chick-pkg/.
 * Supports top-level keys, [table], [table.sub], [[array_of_tables]], strings (basic & literal),
 * booleans, 64-bit integers, string arrays (single & multi-line), and # comments.
 */
public final class MiniToml {
    private MiniToml() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(String text) throws IOException {
        if (text == null) throw new IOException("TOML input is null");
        Map<String, Object> root = new LinkedHashMap<>();
        Map<String, Object> current = root;
        String[] rawLines = text.replace("\r\n", "\n").replace("\r", "\n").split("\n", -1);
        int i = 0;
        while (i < rawLines.length) {
            String line = stripComment(rawLines[i]).trim();
            i++;
            if (line.isEmpty()) continue;

            if (line.startsWith("[[") && line.endsWith("]]")) {
                String path = line.substring(2, line.length() - 2).trim();
                List<String> keys = splitDottedKeys(path);
                Map<String, Object> parent = navigateParent(root, keys);
                String last = keys.get(keys.size() - 1);
                Object existing = parent.get(last);
                List<Map<String, Object>> arr;
                if (existing == null) {
                    arr = new ArrayList<>();
                    parent.put(last, arr);
                } else if (existing instanceof List<?> list) {
                    arr = (List<Map<String, Object>>) list;
                } else {
                    throw new IOException("Cannot redefine non-array key as [[" + path + "]]");
                }
                Map<String, Object> item = new LinkedHashMap<>();
                arr.add(item);
                current = item;
                continue;
            }

            if (line.startsWith("[") && line.endsWith("]")) {
                String path = line.substring(1, line.length() - 1).trim();
                List<String> keys = splitDottedKeys(path);
                current = ensureTable(root, keys);
                continue;
            }

            int eq = findUnquotedChar(line, '=');
            if (eq <= 0) {
                throw new IOException("Invalid TOML syntax at line " + i + ": " + line);
            }
            String rawKey = line.substring(0, eq).trim();
            String rawVal = line.substring(eq + 1).trim();

            // Support multi-line arrays
            while (rawVal.startsWith("[") && !isBalancedArray(rawVal) && i < rawLines.length) {
                rawVal = rawVal + " " + stripComment(rawLines[i]).trim();
                i++;
            }

            List<String> keys = splitDottedKeys(rawKey);
            Map<String, Object> target = navigateParent(current, keys);
            String leaf = keys.get(keys.size() - 1);
            if (target.containsKey(leaf)) {
                throw new IOException("Duplicate TOML key '" + rawKey + "' at line " + i);
            }
            target.put(leaf, parseValue(rawVal, i));
        }
        return root;
    }

    public static String stringify(Map<String, Object> root) {
        StringBuilder sb = new StringBuilder(256);
        // 1. Top-level scalars/arrays
        for (var e : root.entrySet()) {
            if (isTable(e.getValue()) || isTableArray(e.getValue())) continue;
            sb.append(formatKey(e.getKey())).append(" = ").append(formatValue(e.getValue())).append('\n');
        }
        // 2. [table] sections
        for (var e : root.entrySet()) {
            if (isTable(e.getValue())) {
                @SuppressWarnings("unchecked")
                Map<String, Object> tbl = (Map<String, Object>) e.getValue();
                writeTable(sb, formatKey(e.getKey()), tbl);
            }
        }
        // 3. [[array_of_tables]] sections
        for (var e : root.entrySet()) {
            if (isTableArray(e.getValue())) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = (List<Map<String, Object>>) e.getValue();
                for (Map<String, Object> item : list) {
                    if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '\n') sb.append('\n');
                    sb.append("[[").append(formatKey(e.getKey())).append("]]\n");
                    for (var ie : item.entrySet()) {
                        sb.append(formatKey(ie.getKey())).append(" = ").append(formatValue(ie.getValue())).append('\n');
                    }
                }
            }
        }
        return sb.toString();
    }

    private static void writeTable(StringBuilder sb, String prefix, Map<String, Object> tbl) {
        boolean hasScalars = tbl.values().stream().anyMatch(v -> !isTable(v) && !isTableArray(v));
        if (hasScalars || tbl.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append('[').append(prefix).append("]\n");
            for (var e : tbl.entrySet()) {
                if (isTable(e.getValue()) || isTableArray(e.getValue())) continue;
                sb.append(formatKey(e.getKey())).append(" = ").append(formatValue(e.getValue())).append('\n');
            }
        }
        for (var e : tbl.entrySet()) {
            if (isTable(e.getValue())) {
                @SuppressWarnings("unchecked")
                Map<String, Object> sub = (Map<String, Object>) e.getValue();
                writeTable(sb, prefix + "." + formatKey(e.getKey()), sub);
            }
        }
    }

    private static boolean isTable(Object v) { return v instanceof Map<?, ?>; }

    private static boolean isTableArray(Object v) {
        if (!(v instanceof List<?> list) || list.isEmpty()) return false;
        return list.get(0) instanceof Map<?, ?>;
    }

    private static String formatKey(String k) {
        if (k.matches("[A-Za-z0-9_-]+")) return k;
        return quoteBasic(k);
    }

    private static String formatValue(Object v) {
        if (v instanceof Boolean b) return b ? "true" : "false";
        if (v instanceof Number n) return n.toString();
        if (v instanceof String s) return quoteBasic(s);
        if (v instanceof Collection<?> col) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : col) {
                if (!first) sb.append(", ");
                first = false;
                sb.append(formatValue(item));
            }
            sb.append(']');
            return sb.toString();
        }
        throw new IllegalArgumentException("Unsupported TOML value: " + v);
    }

    private static String quoteBasic(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static Object parseValue(String raw, int lineNo) throws IOException {
        if (raw.isEmpty()) throw new IOException("Empty TOML value at line " + lineNo);
        if (raw.equals("true")) return Boolean.TRUE;
        if (raw.equals("false")) return Boolean.FALSE;
        if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2) {
            return unescapeBasicString(raw.substring(1, raw.length() - 1), lineNo);
        }
        if (raw.startsWith("'") && raw.endsWith("'") && raw.length() >= 2) {
            return raw.substring(1, raw.length() - 1);
        }
        if (raw.startsWith("[") && raw.endsWith("]")) {
            return parseArray(raw.substring(1, raw.length() - 1), lineNo);
        }
        String numClean = raw.replace("_", "");
        if (numClean.matches("[+-]?\\d+")) {
            try {
                return Long.parseLong(numClean);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid integer at line " + lineNo + ": " + raw);
            }
        }
        throw new IOException("Unsupported TOML value at line " + lineNo + ": " + raw);
    }

    private static List<Object> parseArray(String inner, int lineNo) throws IOException {
        List<Object> out = new ArrayList<>();
        String trimmed = inner.trim();
        if (trimmed.isEmpty()) return out;
        int start = 0;
        boolean inBasic = false, inLit = false, esc = false;
        int depth = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (inBasic) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inBasic = false;
            } else if (inLit) {
                if (c == '\'') inLit = false;
            } else {
                if (c == '"') inBasic = true;
                else if (c == '\'') inLit = true;
                else if (c == '[') depth++;
                else if (c == ']') depth--;
                else if (c == ',' && depth == 0) {
                    String elem = trimmed.substring(start, i).trim();
                    if (!elem.isEmpty()) out.add(parseValue(elem, lineNo));
                    start = i + 1;
                }
            }
        }
        String tail = trimmed.substring(start).trim();
        if (!tail.isEmpty()) out.add(parseValue(tail, lineNo));
        return out;
    }

    private static boolean isBalancedArray(String s) {
        boolean inBasic = false, inLit = false, esc = false;
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inBasic) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inBasic = false;
            } else if (inLit) {
                if (c == '\'') inLit = false;
            } else {
                if (c == '"') inBasic = true;
                else if (c == '\'') inLit = true;
                else if (c == '[') depth++;
                else if (c == ']') depth--;
            }
        }
        return !inBasic && !inLit && depth == 0;
    }

    private static String unescapeBasicString(String s, int lineNo) throws IOException {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\') {
                sb.append(c);
                continue;
            }
            if (++i >= s.length()) throw new IOException("Unterminated escape at line " + lineNo);
            char e = s.charAt(i);
            switch (e) {
                case '"', '\\' -> sb.append(e);
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    if (i + 4 >= s.length()) throw new IOException("Incomplete \\u escape at line " + lineNo);
                    String hex = s.substring(i + 1, i + 5);
                    i += 4;
                    sb.append((char) Integer.parseInt(hex, 16));
                }
                default -> throw new IOException("Invalid TOML escape '\\" + e + "' at line " + lineNo);
            }
        }
        return sb.toString();
    }

    private static String stripComment(String line) {
        boolean inBasic = false, inLit = false, esc = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inBasic) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inBasic = false;
            } else if (inLit) {
                if (c == '\'') inLit = false;
            } else {
                if (c == '"') inBasic = true;
                else if (c == '\'') inLit = true;
                else if (c == '#') return line.substring(0, i);
            }
        }
        return line;
    }

    private static int findUnquotedChar(String s, char target) {
        boolean inBasic = false, inLit = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inBasic) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inBasic = false;
            } else if (inLit) {
                if (c == '\'') inLit = false;
            } else {
                if (c == '"') inBasic = true;
                else if (c == '\'') inLit = true;
                else if (c == target) return i;
            }
        }
        return -1;
    }

    private static List<String> splitDottedKeys(String path) throws IOException {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inBasic = false, inLit = false, esc = false;
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (inBasic) {
                if (esc) { cur.append(c); esc = false; }
                else if (c == '\\') esc = true;
                else if (c == '"') inBasic = false;
                else cur.append(c);
            } else if (inLit) {
                if (c == '\'') inLit = false;
                else cur.append(c);
            } else if (c == '"') {
                inBasic = true;
            } else if (c == '\'') {
                inLit = true;
            } else if (c == '.') {
                String k = cur.toString().trim();
                if (k.isEmpty()) throw new IOException("Empty key segment in: " + path);
                out.add(k);
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        String last = cur.toString().trim();
        if (last.isEmpty()) throw new IOException("Empty key segment in: " + path);
        out.add(last);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensureTable(Map<String, Object> root, List<String> keys) throws IOException {
        Map<String, Object> cur = root;
        for (String k : keys) {
            Object existing = cur.get(k);
            if (existing == null) {
                Map<String, Object> next = new LinkedHashMap<>();
                cur.put(k, next);
                cur = next;
            } else if (existing instanceof Map<?, ?> m) {
                cur = (Map<String, Object>) m;
            } else {
                throw new IOException("Key '" + k + "' is not a table");
            }
        }
        return cur;
    }

    private static Map<String, Object> navigateParent(Map<String, Object> base, List<String> keys) throws IOException {
        if (keys.size() <= 1) return base;
        return ensureTable(base, keys.subList(0, keys.size() - 1));
    }

    public static String asString(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof String s ? s : null;
    }

    public static Long asLong(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Number n ? n.longValue() : null;
    }

    public static Boolean asBoolean(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Boolean b ? b : null;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asTable(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        return v instanceof Map<?, ?> ? (Map<String, Object>) v : null;
    }

    public static List<String> asStringList(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (!(v instanceof List<?> list)) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String s) out.add(s);
        }
        return List.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> asTableArray(Map<String, Object> m, String k) {
        Object v = m == null ? null : m.get(k);
        if (!(v instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> tbl) out.add((Map<String, Object>) tbl);
        }
        return out;
    }
}
