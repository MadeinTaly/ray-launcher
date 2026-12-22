package dev.raylauncher;

import android.content.SharedPreferences;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Plain JVM, classpath as in DevicesTest. TVs are small servers on 127.0.0.1. */
public class AppApiTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    /** Answers like a TV with this pairing key; keyless: the version before /api/proof. */
    static final class Tv implements HttpHandler {
        final List<String> keysSeen = new CopyOnWriteArrayList<>();
        final HttpServer server;
        volatile String key, did, name;
        volatile boolean old;
        volatile String redirect;

        Tv(String key, String did, String name) throws IOException {
            this.key = key; this.did = did; this.name = name;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/", this);
            server.start();
        }

        int port() { return server.getAddress().getPort(); }

        @Override public void handle(HttpExchange x) throws IOException {
            String k = x.getRequestHeaders().getFirst("X-Key"), path = x.getRequestURI().getPath();
            if (k != null && !k.isEmpty()) keysSeen.add(k);
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int n;
            while ((n = x.getRequestBody().read()) >= 0) b.write(n);
            int code = 200;
            String answer;
            try {
                if (redirect != null) {
                    x.getResponseHeaders().set("Location", redirect);
                    code = 302;
                    answer = "{}";
                } else if (path.equals("/api/proof") && !old) {
                    answer = "{\"proof\":\"" + PinGate.proof(key, new JSONObject(b.toString("UTF-8")).getString("n"), "127.0.0.1") + "\"}";
                } else if (path.equals("/api/pair/finish")) {
                    answer = "{\"k\":\"" + key + "\"}";
                } else if (key.equals(k) && path.equals("/api/info")) {
                    answer = new JSONObject().put("id", did).put("name", name).toString();
                } else {
                    code = 403;
                    answer = "{\"error\":\"pairing key\"}";
                }
            } catch (org.json.JSONException e) {
                throw new IOException(e);
            }
            x.sendResponseHeaders(code, answer.length());
            x.getResponseBody().write(answer.getBytes("UTF-8"));
            x.close();
        }
    }

    static String forward(SharedPreferences p, int port) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AppApi.forward(p, "/d/127.0.0.1%3A" + port + "/api/info", "GET", new byte[0], 0, out);
        return out.toString("UTF-8").split(" ")[1];
    }

    public static void main(String[] a) throws Exception {
        // the connect screen asks a saved TV every 2.5 s: another device at its address must not collect the key
        Tv tv = new Tv("aa", "a1", "Living room");
        SharedPreferences p = DevicesTest.prefs();
        Devices.upsert(p, "Living room", "127.0.0.1", tv.port(), "aa");
        check(forward(p, tv.port()).equals("200"), "the saved TV answers");
        tv.keysSeen.clear();
        tv.key = "bb"; // another RAY TV at that address
        check(forward(p, tv.port()).equals("403") && tv.keysSeen.isEmpty(), "key sent to another TV: " + tv.keysSeen);
        tv.old = true; // anything else that listens there
        check(!forward(p, tv.port()).equals("200") && tv.keysSeen.isEmpty(), "key sent to an unknown device: " + tv.keysSeen);
        // a TV of a version without /api/proof still works
        Tv old = new Tv("cc", "c1", "Old");
        old.old = true;
        Devices.upsert(p, "Old", "127.0.0.1", old.port(), "cc");
        check(forward(p, old.port()).equals("200"), "older TV");

        // a redirect must carry neither the key nor the phone's requests elsewhere
        Tv other = new Tv("dd", "d1", "Other"), bad = new Tv("ee", "e1", "Bad");
        bad.redirect = "http://127.0.0.1:" + other.port() + "/api/info";
        AppApi.call("127.0.0.1", bad.port(), "ee", "/api/info", "GET", new byte[0], 0);
        check(other.keysSeen.isEmpty(), "key followed a redirect: " + other.keysSeen);

        // paired again from the row of A while B has A's address: saved as B, or A could never be found again
        Tv b = new Tv("bb", "b1", "Bedroom");
        SharedPreferences q = DevicesTest.prefs();
        Devices.upsert(q, "Living room", "127.0.0.1", b.port(), "aa");
        Devices.setField(q, "127.0.0.1", b.port(), "did", "a1");
        String r = AppApi.changeDevices(q, new JSONObject().put("op", "pair").put("host", "127.0.0.1").put("port", b.port())
                .put("pin", "1234").put("did", "a1").put("name", "Living room"));
        JSONObject d = Devices.byId(q, "127.0.0.1:" + b.port());
        check(new JSONObject(r).getBoolean("ok") && d.optString("key").equals("bb"), "paired");
        check(d.optString("did").equals("b1") && d.optString("name").equals("Bedroom"), "saved as the TV it is: " + d);
        System.out.println("AppApi ok");
        System.exit(0);
    }
}
