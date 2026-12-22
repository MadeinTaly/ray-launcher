package dev.raylauncher;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Plain JVM: javac -d out app/src/dev/raylauncher/HttpRequest.java test/HttpRequestTest.java && java -cp out dev.raylauncher.HttpRequestTest */
public class HttpRequestTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    /** A request line, then the same bytes for ever, one read every `pause` ms. */
    static InputStream endless(final String then, final long pause) {
        final byte[] head = "POST /api/pair/start HTTP/1.1\r\n".getBytes(), more = then.getBytes();
        return new InputStream() {
            int n;
            @Override public int read() throws IOException {
                int i = n++;
                if (i < head.length) return head[i];
                if (pause > 0) try { Thread.sleep(pause); } catch (InterruptedException e) { throw new IOException(e); }
                return more[(i - head.length) % more.length];
            }
        };
    }

    /** True when parsing ends by itself within `ms`. */
    static boolean ends(final InputStream in, long ms) throws InterruptedException {
        Thread t = new Thread() {
            @Override public void run() { try { HttpRequest.parse(in); } catch (IOException expected) { } }
        };
        t.setDaemon(true);
        t.start();
        t.join(ms);
        return !t.isAlive();
    }

    public static void main(String[] a) throws Exception {
        HttpRequest r = HttpRequest.parse(new ByteArrayInputStream("POST /api/set?x=1 HTTP/1.1\r\nX-Key: ab\r\nContent-Length: 2\r\n\r\n{}".getBytes()));
        r.readBody();
        check(r.post("/api/set") && r.key.equals("ab") && r.query.equals("x=1") && r.text().equals("{}"), "a normal request");
        check(ends(endless("same: header\r\n", 0), 2000), "one header repeated for ever");
        check(ends(endless("no colon\r\n", 0), 2000), "lines without a colon for ever");
        check(ends(endless("x", 200), HttpRequest.DEADLINE_MS + 2000), "one byte at a time for ever");
        System.out.println("HttpRequest ok");
    }
}
