package dev.raylauncher;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Plain JVM, classpath as in DevicesTest: the real routing on a loopback socket, without the Android constructors. */
public class RemoteServerTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    static Object bare(Class<?> c) throws Exception {
        Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return ((sun.misc.Unsafe) f.get(null)).allocateInstance(c);
    }

    static void set(Object o, String field, Object value) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(o, value);
    }

    static String ask(RemoteServer server, String request) throws Exception {
        Method handle = RemoteServer.class.getDeclaredMethod("handle", Socket.class);
        handle.setAccessible(true);
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Socket phone = new Socket("127.0.0.1", s.getLocalPort())) {
            phone.getOutputStream().write(request.getBytes("UTF-8"));
            try (Socket c = s.accept()) {
                handle.invoke(server, c);
            } catch (java.lang.reflect.InvocationTargetException noScreenHere) {
                // the code cannot be drawn without Android
            }
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            InputStream in = phone.getInputStream();
            int n;
            while ((n = in.read()) >= 0) b.write(n);
            return b.toString("UTF-8");
        }
    }

    public static void main(String[] a) throws Exception {
        android.content.SharedPreferences p = DevicesTest.prefs();
        p.edit().putString("key", "abcd").apply();
        DimService service = (DimService) bare(DimService.class);
        set(service, "prefs", p);
        RemoteServer server = (RemoteServer) bare(RemoteServer.class);
        set(server, "service", service);
        set(server, "pairing", new RemotePairing(service, null));

        // DNS rebinding: Origin and Host agree, the browser would let the page read the answer
        String web = "Host: evil.example:8766\r\nOrigin: http://evil.example:8766\r\nContent-Length: ";
        ask(server, "POST /api/pair/start HTTP/1.1\r\n" + web + "2\r\n\r\n{}");
        check(DimService.pairCode() == null, "a web page opened the pairing window");
        // the phone app and curl send no Origin
        ask(server, "POST /api/pair/start HTTP/1.1\r\nHost: 10.0.0.2:8766\r\nContent-Length: 2\r\n\r\n{}");
        String code = DimService.pairCode();
        check(code != null, "a phone opens it");
        String body = "{\"pin\":\"" + code + "\"}";
        check(ask(server, "POST /api/pair/finish HTTP/1.1\r\n" + web + body.length() + "\r\n\r\n" + body).contains("{\"error\":\"origin\"}"), "a web page can try codes");
        String proof = "{\"n\":\"0123456789abcdef\"}";
        check(ask(server, "POST /api/proof HTTP/1.1\r\nContent-Length: " + proof.length() + "\r\n\r\n" + proof).contains("\"proof\""), "proof for a phone");
        System.out.println("RemoteServer ok");
    }
}
