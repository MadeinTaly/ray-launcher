package dev.raylauncher;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.Semaphore;

/**
 * Minimal HTTP server for the phone remote, local network only. Serves the remote page (assets/ray.html)
 * and a tiny JSON API; every API call must carry the pairing key (header X-Key) from the QR code.
 *
 *   GET  /               the remote page (the key travels in the URL fragment, never sent to the server by the browser)
 *   GET  /api/info       {"name":..,"model":..,"type":"projector|tv|tablet|phone"} to label the device in the phone app
 *   GET  /api/state      current values
 *   POST /api/set        {"red":0-100,"bright":5-100,"temp":1000-6500,"on":true|false}, any subset
 *   GET  /api/schedule   {"enabled":bool,"value":<editor value>,"resolved":<Slot[] or {mon:[..],..}>}
 *   POST /api/schedule   {"enabled":bool,"value":..,"resolved":..}  (older {"enabled","slots":[..]} still accepted)
 *   POST /api/pair/start   no key: shows a 4-digit code on the TV for 120 s -> {"ok":true,"shown":bool}; 429 if called within 3 s
 *   POST /api/pair/finish  {"pin":"1234"}, no key -> {"k":<pairing key>}; else 403 {"error":"pin|closed|locked"}, see docs/PROTOCOL.md
 *   POST /api/skin       a skin package (.zip body, up to 20 MB, docs/SKIN_FORMAT.md): installed under getExternalFilesDir("skins")
 *   POST /api/wallpaper  an image body (jpeg/png/webp, up to 15 MB): the TV wallpaper; ?reset=1 restores the default
 *   GET  /skins/<id>/remote.webp, /skins/<id>/preview.webp   art of a listed skin (no key)
 *
 * Loopback connections (the phone app's WebView) also get AppApi (the connect screen: devices, pairing).
 */
final class RemoteServer extends Thread {
    static final int PORT = 8766;
    private static final int MAX_BODY = 32768;
    private static final int MAX_SKIN = 20 << 20;
    private static final Semaphore CLIENTS = new Semaphore(16);
    private static final Semaphore WS_CLIENTS = new Semaphore(4);
    private final java.util.Set<Socket> connections = java.util.Collections.newSetFromMap(
            new java.util.concurrent.ConcurrentHashMap<Socket, Boolean>());

    private final DimService service;
    private final RemoteAssets assets;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RemotePairing pairing;
    private volatile ServerSocket socket;
    /** true: all interfaces (LAN remote); false: loopback only (the phone app's own WebView). */
    final boolean lan;

    RemoteServer(DimService service, boolean lan) {
        super("ray-remote");
        this.service = service;
        this.lan = lan;
        this.assets = new RemoteAssets(service);
        this.pairing = new RemotePairing(service, main);
        setDaemon(true);
    }

    void shutdown() {
        interrupt();
        RayGlobalControl.shutdown();
        for (Socket client : connections) {
            try { client.close(); } catch (IOException ignored) { }
        }
        ServerSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** The previous server (the phone screen closed and opened again) may still hold the port for a moment. */
    private ServerSocket bind() throws IOException {
        for (int i = 0; ; i++) {
            try {
                return lan ? new ServerSocket(PORT) : new ServerSocket(PORT, 50, InetAddress.getByName("127.0.0.1"));
            } catch (java.net.BindException e) {
                if (i >= 25 || isInterrupted()) throw e;
                try { Thread.sleep(200); } catch (InterruptedException x) { throw e; }
            }
        }
    }

    @Override
    public void run() {
        try (ServerSocket s = bind()) {
            socket = s;
            while (!isInterrupted()) {
                try {
                    Socket c = s.accept();
                    c.setTcpNoDelay(true);
                    c.setSoTimeout(5000);
                    // one short-lived thread per connection: browsers open several sockets in parallel
                    if (!CLIENTS.tryAcquire()) {
                        c.close();
                    } else {
                        connections.add(c);
                        if (isInterrupted()) { connections.remove(c); c.close(); CLIENTS.release(); break; }
                        new Connection(this, c).start();
                    }
                } catch (IOException e) {
                    if (isInterrupted()) return;
                }
            }
        } catch (IOException ignored) {
            // port busy or socket closed by shutdown()
        }
    }

    private void handle(Socket c) throws IOException {
        HttpRequest r = HttpRequest.parse(c.getInputStream());
        if (r == null) return;
        OutputStream out = c.getOutputStream();
        if (r.post("/api/skin")) { skinUpload(out, r); return; } // a zip streamed straight to disk, not buffered
        if (r.post("/api/wallpaper")) { wallpaperUpload(out, r); return; }
        if (r.length < 0 || r.length > MAX_BODY) {
            send(out, 413, "text/plain", "too large");
            return;
        }
        r.readBody();
        route(c, out, r);
    }

    private void route(Socket c, OutputStream out, HttpRequest r) throws IOException {
        boolean loopback = c.getInetAddress().isLoopbackAddress();
        if (r.get("/ws") && "websocket".equalsIgnoreCase(r.headers.get("upgrade"))) {
            websocket(c, r.headers);
        } else if (r.get("/media-art")) {
            mediaArt(out, r);
        } else if (r.get("/watch-art") || r.get("/app-icon") || r.get("/item-art")) {
            listArt(out, r);
        } else if (r.get("/fonts/ChakraPetch-SemiBold.ttf")) {
            assets.font(out);
        } else if (r.get("/ray.apk")) {
            assets.apk(out);
        } else if (r.get("/ray") || r.get("/") || r.get("/index.html")) {
            assets.page(out);
        } else if (r.get("/card.svg")) {
            assets.card(out);
        } else if (r.method.equals("GET") && r.path.matches("/skins/[a-z0-9_-]{1,32}/(remote|preview)\\.webp")) {
            assets.skinArt(out, r.path, r.query);
        } else if (r.headers.containsKey("origin") && (r.post("/api/proof") || r.path.startsWith("/api/pair/"))) {
            // no key here: a web page open in any browser could show codes on the TV and, with DNS rebinding, guess them
            send(out, 403, "application/json", "{\"error\":\"origin\"}");
        } else if (r.post("/api/proof")) {
            pairing.proof(out, r, c);
        } else if (r.post("/api/pair/start")) {
            pairing.start(out);
        } else if (r.post("/api/pair/finish")) {
            pairing.finish(out, r, c);
        } else if (loopback && r.path.startsWith("/d/")) {
            if (!keyMatches(r.key)) send(out, 403, "application/json", "{\"error\":\"pairing key\"}");
            else AppApi.forward(prefs(), r.path, r.method, r.body, r.read, out);
        } else if (r.path.equals("/mcp")) {
            mcp(out, r);
        } else if (r.path.startsWith("/api/")) {
            api(out, r, loopback);
        } else {
            send(out, 404, "text/plain", "not found");
        }
    }

    private void skinUpload(OutputStream out, HttpRequest r) throws IOException {
        if (!keyMatches(r.key)) { send(out, 403, "application/json", "{\"error\":\"pairing key\"}"); return; }
        if (r.length <= 0 || r.length > MAX_SKIN) { send(out, 413, "application/json", "{\"error\":\"zip up to 20 MB\"}"); return; }
        try {
            String id = RaySkin.install(service, new BoundedInput(r.in, r.length));
            RaySocket.stateChanged();
            send(out, 200, "application/json", "{\"ok\":true,\"id\":" + JSONObject.quote(id) + "}");
        } catch (IOException | RuntimeException e) {
            send(out, 400, "application/json", "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
        }
    }

    private void wallpaperUpload(OutputStream out, HttpRequest r) throws IOException {
        if (!keyMatches(r.key)) { send(out, 403, "application/json", "{\"error\":\"pairing key\"}"); return; }
        try {
            if (r.query.contains("reset=1")) {
                if (!RayWallpaper.reset(service)) throw new IOException("cannot remove the wallpaper");
            } else {
                if (r.length <= 0 || r.length > RayWallpaper.MAX_UPLOAD) { send(out, 413, "application/json", "{\"error\":\"image up to 15 MB\"}"); return; }
                RayWallpaper.save(service, new BoundedInput(r.in, r.length));
            }
            RayLauncherActivity.wallpaperChanged();
            RaySocket.stateChanged();
            send(out, 200, "application/json", "{\"ok\":true}");
        } catch (IOException | RuntimeException e) {
            send(out, 400, "application/json", "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}");
        }
    }

    private void mediaArt(OutputStream out, HttpRequest r) throws IOException {
        // an <img> cannot send X-Key: the key comes in the query, as k=
        String k = null;
        for (String pair : r.query.split("&")) if (pair.startsWith("k=")) k = java.net.URLDecoder.decode(pair.substring(2), "UTF-8");
        byte[] image = RayMedia.art();
        if (!keyMatches(k)) send(out, 403, "text/plain", "pairing key");
        else if (image == null) send(out, 404, "text/plain", "not found");
        else send(out, 200, "image/jpeg", image);
    }

    /** /watch-art, /app-icon, /item-art. */
    private void listArt(OutputStream out, HttpRequest r) throws IOException {
        // <img> cannot send X-Key either: k= in the query
        String k = null, i = "", p = "", item = "";
        for (String pair : r.query.split("&")) {
            if (pair.startsWith("k=")) k = java.net.URLDecoder.decode(pair.substring(2), "UTF-8");
            else if (pair.startsWith("i=")) i = pair.substring(2);
            else if (pair.startsWith("p=")) p = java.net.URLDecoder.decode(pair.substring(2), "UTF-8");
            else if (pair.startsWith("id=")) item = java.net.URLDecoder.decode(pair.substring(3), "UTF-8");
        }
        byte[] image = null;
        if (keyMatches(k)) {
            if (r.path.equals("/app-icon")) image = RayHomeFeed.icon(service, p);
            else if (r.path.equals("/item-art")) image = RayMedia.itemArt(service, item);
            else try { image = RayHomeFeed.watchArt(Integer.parseInt(i)); } catch (NumberFormatException bad) { }
        }
        if (!keyMatches(k)) send(out, 403, "text/plain", "pairing key");
        else if (image == null) send(out, 404, "text/plain", "not found");
        else send(out, 200, r.path.equals("/app-icon") ? "image/png" : "image/jpeg", image);
    }

    private void api(OutputStream out, HttpRequest r, boolean loopback) throws IOException {
        if (!keyMatches(r.key)) {
            send(out, 403, "application/json", "{\"error\":\"pairing key\"}");
        } else if (loopback && r.get("/api/discovered")) {
            send(out, 200, "application/json", Discovery.unsaved(prefs()));
        } else if (loopback && r.get("/api/devices")) {
            send(out, 200, "application/json", AppApi.devices(prefs()));
        } else if (loopback && r.post("/api/devices")) {
            changeDevices(out, r);
        } else if (r.get("/api/info")) {
            send(out, 200, "application/json", service.infoJson());
        } else if (r.get("/api/state")) {
            send(out, 200, "application/json", service.stateJson());
        } else if (r.post("/api/set")) {
            setFilter(out, r);
        } else if (r.get("/api/schedule")) {
            send(out, 200, "application/json", service.scheduleJson());
        } else if (r.post("/api/schedule")) {
            setSchedule(out, r);
        } else {
            send(out, 404, "application/json", "{\"error\":\"not found\"}");
        }
    }

    private void changeDevices(OutputStream out, HttpRequest r) throws IOException {
        String result = null;
        try {
            result = AppApi.changeDevices(prefs(), new JSONObject(AppApi.text(r.body, r.read)));
        } catch (JSONException ignored) {
        }
        if (result == null) send(out, 400, "application/json", "{\"error\":\"bad request\"}");
        else send(out, 200, "application/json", result);
    }

    private void setFilter(OutputStream out, HttpRequest r) throws IOException {
        try {
            JSONObject j = new JSONObject(r.text());
            SetTask task = new SetTask(service,
                    j.has("red") ? j.getInt("red") : -1,
                    j.has("bright") ? j.getInt("bright") : -1,
                    j.has("temp") ? j.getInt("temp") : -1,
                    j.has("on") ? (j.getBoolean("on") ? 1 : 0) : -1);
            main.post(task);
            send(out, 200, "application/json", service.stateJsonWith(task));
        } catch (JSONException e) {
            send(out, 400, "application/json", "{\"error\":\"bad json\"}");
        }
    }

    private void setSchedule(OutputStream out, HttpRequest r) throws IOException {
        try {
            JSONObject j = new JSONObject(r.text());
            main.post(new ScheduleTask(service, j.optBoolean("enabled", false), j));
            send(out, 200, "application/json", "{\"ok\":true}");
        } catch (JSONException e) {
            send(out, 400, "application/json", "{\"error\":\"bad json\"}");
        }
    }

    /** MCP over Streamable HTTP: POST one JSON-RPC message, the answer comes back as JSON (RayMcp). */
    private void mcp(OutputStream out, HttpRequest r) throws IOException {
        String key = r.key;
        String auth = r.headers.get("authorization");
        if (key == null && auth != null && auth.startsWith("Bearer ")) key = auth.substring(7).trim();
        if (!keyMatches(key)) { send(out, 403, "application/json", "{\"error\":\"pairing key\"}"); return; }
        if (!RayMcp.enabled(service)) {
            send(out, 403, "application/json", "{\"error\":\"MCP is off: turn it on in RAY settings on the TV\"}");
            return;
        }
        if (!r.method.equals("POST")) { send(out, 405, "application/json", "{\"error\":\"POST only, no SSE stream\"}", "Allow: POST"); return; }
        try {
            JSONObject reply = RayMcp.handle(service, main, new JSONObject(r.text()));
            if (reply == null) send(out, 202, "application/json", new byte[0]);
            else send(out, 200, "application/json", reply.toString());
        } catch (JSONException e) {
            send(out, 400, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"parse error\"}}");
        }
    }

    private void websocket(Socket c, java.util.Map<String, String> headers) throws IOException {
        if (!WS_CLIENTS.tryAcquire()) {
            send(c.getOutputStream(), 503, "text/plain", "Too many companions");
            return;
        }
        try { websocketSession(c, headers); } finally { WS_CLIENTS.release(); }
    }

    private void websocketSession(Socket c, java.util.Map<String, String> headers) throws IOException {
        OutputStream out = c.getOutputStream();
        String key = headers.get("sec-websocket-key");
        if (!"13".equals(headers.get("sec-websocket-version")) || key == null) {
            send(out, 400, "text/plain", "bad websocket request");
            return;
        }
        String accept;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII));
            accept = android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IOException(impossible);
        }
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        RaySocket ray = new RaySocket(this, service, main, c);
        try { ray.run(); } finally { ray.remove(); }
    }

    private android.content.SharedPreferences prefs() {
        return service.getSharedPreferences(DimService.PREFS, android.content.Context.MODE_PRIVATE);
    }

    boolean keyMatches(String key) {
        String expected = service.pairingKey();
        if (key == null || expected == null) return false;
        return MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
    }

    static void send(OutputStream out, int code, String type, String body) throws IOException {
        send(out, code, type, body.getBytes(StandardCharsets.UTF_8), null);
    }

    static void send(OutputStream out, int code, String type, String body, String extraHeader) throws IOException {
        send(out, code, type, body.getBytes(StandardCharsets.UTF_8), extraHeader);
    }

    static void send(OutputStream out, int code, String type, byte[] b) throws IOException {
        send(out, code, type, b, null);
    }

    /** extraHeader: one more "Name: value" header line, or null. */
    static void send(OutputStream out, int code, String type, byte[] b, String extraHeader) throws IOException {
        String status = code == 200 ? "OK" : code == 202 ? "Accepted" : code == 405 ? "Method Not Allowed" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 400 ? "Bad Request" : code == 502 ? "Bad Gateway" : "Error";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + (extraHeader != null ? extraHeader + "\r\n" : "")
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(b);
        out.flush();
    }

    /** At most `left` bytes of the request body, so a zip reader cannot run into the next request. */
    private static final class BoundedInput extends java.io.FilterInputStream {
        private long left;
        BoundedInput(InputStream in, long left) { super(in); this.left = left; }
        @Override public int read() throws IOException { byte[] b = new byte[1]; return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff; }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (left <= 0) return -1;
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    /** Serves one connection on its own thread (a plain class, see MainActivity). */
    static final class Connection extends Thread {
        private final RemoteServer server;
        private final Socket socket;

        Connection(RemoteServer server, Socket socket) {
            super("ray-conn");
            this.server = server;
            this.socket = socket;
            setDaemon(true);
        }

        @Override
        public void run() {
            try (Socket c = socket) {
                server.handle(c);
            } catch (IOException | RuntimeException ignored) {
            } finally {
                server.connections.remove(socket);
                CLIENTS.release();
            }
        }
    }

    /** Applies values on the main thread; -1 means "leave unchanged". A plain class, see MainActivity. */
    static final class SetTask implements Runnable {
        private final DimService service;
        final int red;
        final int bright;
        final int temp;
        final int on;

        SetTask(DimService service, int red, int bright, int temp, int on) {
            this.service = service;
            this.red = red;
            this.bright = bright;
            this.temp = temp;
            this.on = on;
        }

        @Override
        public void run() {
            service.applyRemote(this);
        }
    }

    /** Stores a new schedule on the main thread. */
    static final class ScheduleTask implements Runnable {
        private final DimService service;
        private final boolean enabled;
        private final JSONObject body;

        ScheduleTask(DimService service, boolean enabled, JSONObject body) {
            this.service = service;
            this.enabled = enabled;
            this.body = body;
        }

        @Override
        public void run() {
            service.applySchedule(enabled, body);
        }
    }

    /** Applies a volume change on the main thread; the caller can wait for it. */
    static final class AudioTask implements Runnable {
        private final DimService service;
        private final JSONObject body;
        private final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);

        AudioTask(DimService service, JSONObject body) {
            this.service = service;
            this.body = body;
        }

        @Override
        public void run() {
            try {
                service.applyAudio(body);
            } finally {
                done.countDown();
            }
        }

        boolean await() {
            try {
                return done.await(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** First site-local IPv4 address of this device, for the QR code; null if not on a network. */
    static String localIp() {
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InetAddress a : java.util.Collections.list(ni.getInetAddresses())) {
                    if (a instanceof java.net.Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (java.net.SocketException ignored) {
        }
        return null;
    }
}
