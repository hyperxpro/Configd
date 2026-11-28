package io.configd.kms.vault;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Lifts ONE string value out of a JSON document held as bytes, without ever materialising it - or any
 * other value - as a {@code String}. It exists for {@code transit/decrypt}, whose {@code data.plaintext} is
 * the custody secret in base64: {@link Json} would leave that secret in the heap as an unwipeable String.
 *
 * <p>The whole document is still validated (RFC 8259 structure, nesting bounded by {@link Json#MAX_DEPTH}),
 * so a malformed body is refused rather than half-read. Only object keys become Strings; they are protocol
 * names, never secrets. The returned array is a fresh, exact-size copy the caller must zero; the input is not
 * modified. Every failure is a {@link Json.JsonException} that quotes no input.
 */
final class JsonBytes {

    private final byte[] s;
    private final String[] path;
    private int pos;
    private int depth;
    private byte[] found;

    private JsonBytes(byte[] s, String[] path) {
        this.s = s;
        this.path = path;
    }

    /**
     * The unescaped bytes of the string at {@code path} (e.g. {@code "data", "plaintext"}), or {@code null} if
     * the path is absent or does not name a string. If a key repeats, the last occurrence wins (as in
     * {@link Json}); an earlier capture is zeroed.
     */
    static byte[] stringAt(byte[] json, String... path) {
        JsonBytes p = new JsonBytes(json, path);
        try {
            p.skipWs();
            p.value(0, true);
            p.skipWs();
            if (p.pos != json.length) {
                throw new Json.JsonException("trailing content after JSON value at " + p.pos);
            }
            byte[] out = p.found;
            p.found = null;
            return out;
        } finally {
            if (p.found != null) {
                Arrays.fill(p.found, (byte) 0);
            }
        }
    }

    private void value(int level, boolean onPath) {
        boolean target = onPath && level == path.length;
        byte c = peek();
        switch (c) {
            case '{' -> nested(true, level, onPath && level < path.length);
            case '[' -> nested(false, level, false);
            case '"' -> {
                if (target) {
                    capture();
                } else {
                    string(false);
                }
            }
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> literal("null");
            default -> number();
        }
    }

    private void nested(boolean isObject, int level, boolean onPath) {
        if (++depth > Json.MAX_DEPTH) {
            throw new Json.JsonException("nesting deeper than " + Json.MAX_DEPTH + " at " + pos);
        }
        try {
            if (isObject) {
                object(level, onPath);
            } else {
                array(level);
            }
        } finally {
            depth--;
        }
    }

    private void object(int level, boolean onPath) {
        expect('{');
        skipWs();
        if (peek() == '}') {
            pos++;
            return;
        }
        for (;;) {
            skipWs();
            if (peek() != '"') {
                throw new Json.JsonException("expected object key at " + pos);
            }
            String key = keyString();
            skipWs();
            expect(':');
            skipWs();
            value(level + 1, onPath && key.equals(path[level]));
            skipWs();
            byte c = next();
            if (c == '}') {
                return;
            }
            if (c != ',') {
                throw new Json.JsonException("expected ',' or '}' in object at " + (pos - 1));
            }
        }
    }

    private void array(int level) {
        expect('[');
        skipWs();
        if (peek() == ']') {
            pos++;
            return;
        }
        for (;;) {
            skipWs();
            value(level + 1, false);
            skipWs();
            byte c = next();
            if (c == ']') {
                return;
            }
            if (c != ',') {
                throw new Json.JsonException("expected ',' or ']' in array at " + (pos - 1));
            }
        }
    }

    private String keyString() {
        int start = pos;
        int len = string(false);
        byte[] raw = new byte[len];
        pos = start;
        writeString(raw);
        return new String(raw, StandardCharsets.UTF_8);
    }

    /** Captures the target string: a counting pass sizes the copy exactly, so no oversized buffer is left over. */
    private void capture() {
        int start = pos;
        int len = string(true);
        byte[] out = new byte[len];
        pos = start;
        writeString(out);
        if (found != null) {
            Arrays.fill(found, (byte) 0);
        }
        found = out;
    }

    /**
     * Scans a string from the opening quote to just past the closing one and returns its unescaped length.
     * With {@code asciiOnly}, a non-ASCII byte or escape is refused: the target is base64, so anything else is
     * malformed, and refusing it keeps the capture a plain byte copy.
     */
    private int string(boolean asciiOnly) {
        expect('"');
        int len = 0;
        for (;;) {
            byte c = next();
            if (c == '"') {
                return len;
            }
            if ((c & 0xFF) < 0x20) {
                throw new Json.JsonException("control character in string at " + (pos - 1));
            }
            if (asciiOnly && (c & 0x80) != 0) {
                throw new Json.JsonException("non-ASCII byte in string at " + (pos - 1));
            }
            if (c == '\\') {
                byte e = next();
                switch (e) {
                    case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> len++;
                    case 'u' -> {
                        int cp = hex4();
                        if (asciiOnly && cp > 0x7F) {
                            throw new Json.JsonException("non-ASCII escape in string at " + (pos - 6));
                        }
                        len += utf8Length(cp);
                    }
                    default -> throw new Json.JsonException("bad escape at " + (pos - 1));
                }
            } else {
                len++;
            }
        }
    }

    /** Second pass over an already-validated string: writes its unescaped bytes into {@code out}. */
    private void writeString(byte[] out) {
        expect('"');
        int at = 0;
        for (;;) {
            byte c = next();
            if (c == '"') {
                return;
            }
            if (c != '\\') {
                out[at++] = c;
                continue;
            }
            byte e = next();
            switch (e) {
                case 'b' -> out[at++] = '\b';
                case 'f' -> out[at++] = '\f';
                case 'n' -> out[at++] = '\n';
                case 'r' -> out[at++] = '\r';
                case 't' -> out[at++] = '\t';
                case 'u' -> at = putUtf8(out, at, hex4());
                default -> out[at++] = e; // '"', '\\', '/'
            }
        }
    }

    private int hex4() {
        if (pos + 4 > s.length) {
            throw new Json.JsonException("truncated \\u escape at " + pos);
        }
        int cp = 0;
        for (int i = 0; i < 4; i++) {
            int digit = Character.digit(s[pos + i], 16);
            if (digit < 0) {
                throw new Json.JsonException("bad \\u escape at " + pos);
            }
            cp = (cp << 4) | digit;
        }
        pos += 4;
        return cp;
    }

    private static int utf8Length(int cp) {
        return cp < 0x80 ? 1 : cp < 0x800 ? 2 : 3;
    }

    private static int putUtf8(byte[] out, int at, int cp) {
        if (cp < 0x80) {
            out[at++] = (byte) cp;
        } else if (cp < 0x800) {
            out[at++] = (byte) (0xC0 | (cp >> 6));
            out[at++] = (byte) (0x80 | (cp & 0x3F));
        } else {
            out[at++] = (byte) (0xE0 | (cp >> 12));
            out[at++] = (byte) (0x80 | ((cp >> 6) & 0x3F));
            out[at++] = (byte) (0x80 | (cp & 0x3F));
        }
        return at;
    }

    private void literal(String word) {
        for (int i = 0; i < word.length(); i++) {
            if (pos >= s.length || s[pos] != word.charAt(i)) {
                throw new Json.JsonException("invalid literal at " + pos);
            }
            pos++;
        }
    }

    private void number() {
        int start = pos;
        while (pos < s.length) {
            byte c = s[pos];
            if ((c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') {
                pos++;
            } else {
                break;
            }
        }
        if (pos == start) {
            throw new Json.JsonException("invalid value at " + pos);
        }
    }

    private void skipWs() {
        while (pos < s.length && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\n' || s[pos] == '\r')) {
            pos++;
        }
    }

    private byte peek() {
        if (pos >= s.length) {
            throw new Json.JsonException("unexpected end of JSON");
        }
        return s[pos];
    }

    private byte next() {
        byte b = peek();
        pos++;
        return b;
    }

    private void expect(char c) {
        if (next() != c) {
            throw new Json.JsonException("expected '" + c + "' at " + (pos - 1));
        }
    }
}
