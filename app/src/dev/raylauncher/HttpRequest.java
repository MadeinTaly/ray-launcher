package dev.raylauncher;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** One parsed HTTP request: request line and headers first, the body only when the route asks for it. */
final class HttpRequest {
    /** A phone sends a request at once: without an end, 16 slow or silent clients keep everybody else out. */
    static final long DEADLINE_MS = 10000;

    final InputStream in;
    private final long end = System.nanoTime() + DEADLINE_MS * 1000000;
    String method;
    String path;
    String query;
    String key;
    int length;
    final Map<String, String> headers = new HashMap<>();
    byte[] body;
    int read;

    private HttpRequest(InputStream in) {
        this.in = in;
    }

    /** Null when the client sent no usable request line. */
    static HttpRequest parse(InputStream in) throws IOException {
        HttpRequest r = new HttpRequest(in);
        String requestLine = r.readLine();
        if (requestLine == null) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) return null;
        r.method = parts[0];
        r.path = parts[1];
        int q = r.path.indexOf('?');
        r.query = q >= 0 ? r.path.substring(q + 1) : "";
        if (q >= 0) r.path = r.path.substring(0, q);

        String line;
        int lines = 0;
        while ((line = r.readLine()) != null && !line.isEmpty()) {
            if (++lines > 64) throw new IOException("too many headers");
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            r.headers.put(name, value);
            if (name.equals("x-key")) r.key = value;
            if (name.equals("content-length")) {
                try {
                    r.length = Integer.parseInt(value);
                } catch (NumberFormatException e) {
                    r.length = -1;
                }
            }
        }
        return r;
    }

    boolean get(String p) {
        return method.equals("GET") && path.equals(p);
    }

    boolean post(String p) {
        return method.equals("POST") && path.equals(p);
    }

    /** Buffers `length` bytes; `read` is how many arrived before the stream ended. */
    void readBody() throws IOException {
        body = new byte[length];
        read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) break;
            read += n;
            checkTime();
        }
    }

    private void checkTime() throws IOException {
        if (System.nanoTime() - end > 0) throw new IOException("too slow");
    }

    String text() {
        return new String(body, 0, read, StandardCharsets.UTF_8);
    }

    /** Reads an ASCII line terminated by CRLF or LF; null at end of stream. */
    private String readLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = in.read()) >= 0) {
            if (ch == '\n') return sb.toString();
            if (ch != '\r') sb.append((char) ch);
            checkTime();
            if (sb.length() > 8192) throw new IOException("line too long");
        }
        return sb.length() > 0 ? sb.toString() : null;
    }
}
