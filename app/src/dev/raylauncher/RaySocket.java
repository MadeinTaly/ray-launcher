package dev.raylauncher;

import android.os.Handler;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class RaySocket {
    private static final java.util.Timer AUTH_TIMER = new java.util.Timer("ray-auth-deadline", true);
    private static final CopyOnWriteArrayList<RaySocket> CLIENTS = new CopyOnWriteArrayList<>();
    private static final ExecutorService PUSH = Executors.newSingleThreadExecutor();
    private final DimService service;
    private final RemoteServer server;
    private final Handler main;
    private final Socket socket;
    private final SocketCommands commands;
    private final AtomicLong snapshotSeq = new AtomicLong();
    private long lastPush;
    private volatile OutputStream output;
    private final AtomicBoolean pushQueued = new AtomicBoolean();
    private long commandWindow;
    private int slowCount, fastCount;

    RaySocket(RemoteServer server, DimService service, Handler main, Socket socket) {
        this.server = server;
        this.service = service;
        this.main = main;
        this.socket = socket;
        this.commands = new SocketCommands(service, main);
    }

    void run() throws IOException {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        output = out;
        int[] op = new int[1];
        if (!authenticate(in, out, op)) return;
        // companions send a ping every 5 s: a phone that vanished from the Wi-Fi is dropped instead of counting forever
        socket.setSoTimeout(45000);
        sendJson(out, message("auth.ok", "protocol", 1));
        CLIENTS.add(this);
        snapshot(out);
        commandWindow = android.os.SystemClock.uptimeMillis();
        slowCount = 0;
        fastCount = 0;
        while (!socket.isClosed()) {
            byte[] payload = WebSocketFrames.readFrame(in, out, op);
            if (payload == null) return;
            int opcode = op[0];
            if (opcode == 8) { WebSocketFrames.frame(out, 8, payload); return; }
            if (opcode == 9) { WebSocketFrames.frame(out, 10, payload); continue; }
            if (opcode == 10) continue;
            if (opcode != 1) { WebSocketFrames.close(out, 1003); return; }
            if (!onText(out, payload)) return;
        }
    }

    /** The first frame ({"type":"auth","key":..}) must arrive within 5 s. */
    private boolean authenticate(InputStream in, OutputStream out, int[] op) throws IOException {
        java.util.TimerTask deadline = new java.util.TimerTask() {
            @Override public void run() { try { socket.close(); } catch (IOException ignored) { } }
        };
        AUTH_TIMER.schedule(deadline, 5000);
        byte[] authBytes;
        try { authBytes = WebSocketFrames.readFrame(in, out, op); }
        finally { deadline.cancel(); AUTH_TIMER.purge(); }
        if (authBytes == null || op[0] != 1) return false;
        JSONObject auth;
        try { auth = new JSONObject(new String(authBytes, StandardCharsets.UTF_8)); }
        catch (Exception e) { auth = new JSONObject(); }
        if (!"auth".equals(auth.optString("type")) || !serviceServerKeyMatches(auth.optString("key", ""))) {
            sendJson(out, message("auth.error", "error", "pairing key"));
            WebSocketFrames.close(out, 1008);
            return false;
        }
        return true;
    }

    /** One text frame: rate limit, then ping, or a command and its ack. False ends the session. */
    private boolean onText(OutputStream out, byte[] payload) throws IOException {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - commandWindow >= 1000) { commandWindow = now; slowCount = 0; fastCount = 0; }
        JSONObject request;
        try {
            request = new JSONObject(new String(payload, StandardCharsets.UTF_8));
        } catch (Exception badJson) {
            sendJson(out, message("ack", "ok", false, "error", "bad json"));
            return true;
        }
        JSONObject payloadObject = request.optJSONObject("payload");
        if (payloadObject == null) payloadObject = request;
        String command = request.optString("type", request.optString("command", ""));
        String id = request.optString("id", "");
        // pointer packets have their own, much higher cap: the 60/s limit used to kill a 100 Hz mouse
        boolean fast = SocketCommands.isFast(command);
        if (fast ? ++fastCount > 500 : ++slowCount > 60) { WebSocketFrames.close(out, 1008); return false; }
        // the app on screen can change without any event reaching RAY: each ping refreshes the companion
        if (command.equals("ping")) { snapshot(out); return true; }
        if (!SocketCommands.allowed(command)) {
            sendJson(out, message("ack", "id", id, "ok", false, "error", "command"));
            return true;
        }
        JSONObject result = commands.execute(command, payloadObject);
        boolean ok = result != null && result.optBoolean("ok", false);
        if (!fast) {
            sendJson(out, message("ack", "id", id, "ok", ok, "error", ok ? "" : result == null ? "UNSUPPORTED_ACTION" : result.optString("error", "UNSUPPORTED_ACTION")));
            snapshot(out);
        }
        return true;
    }

    private boolean serviceServerKeyMatches(String key) {
        return server.keyMatches(key);
    }

    void remove() { CLIENTS.remove(this); }

    static int clientCount() { return CLIENTS.size(); }

    static void stateChanged() {
        for (RaySocket client : CLIENTS) {
            if (!client.pushQueued.compareAndSet(false, true)) continue;
            PUSH.execute(new Runnable() {
            @Override public void run() {
                try {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (!CLIENTS.contains(client)) return;
                    long delay = 100 - (now - client.lastPush);
                    if (delay > 0) Thread.sleep(delay);
                    client.lastPush = now;
                    client.sendSnapshot(client.output);
                } catch (IOException ignored) { client.remove(); try { client.socket.close(); } catch (IOException e) { } }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                finally { client.pushQueued.set(false); }
            }
            });
        }
    }

    /** One companion command without a socket (the MCP endpoint): the same checks and results as the phone's. */
    static JSONObject exec(DimService service, Handler main, String name, JSONObject request) {
        if (!SocketCommands.allowed(name)) return message("result", "ok", false, "error", "command");
        return new SocketCommands(service, main).execute(name, request);
    }

    /** The snapshot a phone receives, for the MCP endpoint. */
    static JSONObject state(DimService service, Handler main) {
        return new RaySocket(null, service, main, null).snapshotData();
    }

    private void snapshot(OutputStream out) throws IOException {
        sendSnapshot(out);
    }

    private void sendSnapshot(OutputStream out) throws IOException {
        JSONObject data = snapshotData();
        synchronized (out) {
            sendJson(out, message("state.snapshot", "seq", snapshotSeq.incrementAndGet(),
                    "ts", System.currentTimeMillis(), "payload", data));
        }
    }

    static JSONObject message(String type, Object... values) {
        JSONObject result = new JSONObject();
        try {
            result.put("type", type);
            for (int i = 0; i + 1 < values.length; i += 2) result.put((String) values[i], values[i + 1]);
        } catch (org.json.JSONException ignored) { }
        return result;
    }

    private JSONObject snapshotData() {
        JSONObject[] result = new JSONObject[1];
        Runnable capture = new Runnable() {
            @Override public void run() {
                JSONObject data;
                try {
                    data = RayLauncherActivity.rayState(service);
                    data.put("filter", new JSONObject(service.stateJson()));
                    data.put("audio", new JSONObject(service.audioJson()));
                    data.put("home", RayHomeFeed.row(service, data.optJSONArray("apps")));
                    try { data.put("version", service.getPackageManager().getPackageInfo(service.getPackageName(), 0).versionName); }
                    catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
                    if (RayDebug.open) data.put("debug", RayDebug.state(service));
                } catch (Exception ignored) { data = new JSONObject(); }
                result[0] = data;
            }
        };
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            capture.run();
            return result[0];
        }
        CountDownLatch done = new CountDownLatch(1);
        main.post(new Runnable() { @Override public void run() { try { capture.run(); } finally { done.countDown(); } } });
        try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return result[0] == null ? new JSONObject() : result[0];
    }

    private static void sendJson(OutputStream out, JSONObject value) throws IOException {
        WebSocketFrames.frame(out, 1, value.toString().getBytes(StandardCharsets.UTF_8));
    }
}
