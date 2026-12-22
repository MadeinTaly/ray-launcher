package dev.raylauncher;

import android.os.Handler;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.raylauncher.RaySocket.message;

/** The companion commands, shared by the phone's WebSocket and the MCP endpoint; callers check allowed() first. */
final class SocketCommands {
    private final DimService service;
    private final Handler main;
    private final java.util.concurrent.atomic.AtomicReference<JSONObject> pendingMove = new java.util.concurrent.atomic.AtomicReference<>();

    SocketCommands(DimService service, Handler main) {
        this.service = service;
        this.main = main;
    }

    static boolean allowed(String command) {
        return command.equals("up") || command.equals("down") || command.equals("left") || command.equals("right")
                || command.equals("ok") || command.equals("back") || command.equals("home") || command.equals("apps")
                || command.equals("launch") || command.equals("touch") || command.equals("motion") || command.equals("recenter")
                || command.equals("remote.key") || command.equals("remote.pointer") || command.equals("remote.motion") || command.equals("remote.delta")
                || command.equals("launcher.home") || command.equals("app.launch") || command.equals("filter.set")
                || command.equals("audio.set") || command.equals("scene.apply") || command.equals("theme.set") || command.equals("weather.set")
                || command.equals("weather.consent") || command.equals("vpn.open") || command.equals("music.set") || command.equals("debug.set")
                || command.equals("media.control") || command.equals("media.search") || command.equals("media.open")
                || command.equals("watch.open") || command.equals("url.open");
    }

    /** Pointer packets have their own, much higher rate cap. */
    static boolean isFast(String command) {
        return command.equals("remote.motion") || command.equals("remote.pointer") || command.equals("remote.delta");
    }

    JSONObject execute(String name, JSONObject request) {
        if (!name.startsWith("remote.") || name.equals("remote.key")) RayDebug.log("cmd " + name + " " + request);
        if (name.equals("debug.set")) return setDebug(request);
        if (name.equals("remote.key") || name.equals("ok") || name.equals("back")
                || name.equals("up") || name.equals("down") || name.equals("left") || name.equals("right")) {
            return keyCommand(name, request);
        }
        if (name.equals("remote.delta")) return delta(request);
        if (name.equals("media.search") && RayLauncherActivity.isHomeActive()) // with the home in front a search is the home's search
            return message("result", "ok", RayLauncherActivity.remoteSearch(request.optString("query")));
        if (name.startsWith("media.")) return media(name, request);
        if (name.equals("watch.open")) return message("result", "ok", RayHomeFeed.openWatch(service, request.optInt("index", -1), request.optString("title")));
        if (name.equals("url.open")) return message("result", "ok", openUrl(request.optString("url")));
        if (name.equals("weather.set")) return setWeather(request);
        if (name.equals("filter.set")) return setFilter(request);
        if (name.equals("audio.set")) return setAudio(request);
        if (name.equals("scene.apply")) return applyScene(request);
        return toLauncher(name, request);
    }

    private JSONObject setDebug(JSONObject request) {
        if (!RayDebug.open || !(request.opt("on") instanceof Boolean)) return message("result", "ok", false);
        RayDebug.set(service, request.optBoolean("on"));
        return message("result", "ok", true);
    }

    private JSONObject keyCommand(String name, JSONObject request) {
        String key = keyName(request.optString("key", name));
        int code = keyCode(key);
        if (code == 0) return message("result", "ok", false);
        if (code >= 19 && code <= 22) RayGlobalControl.arrowKey();
        if (code != 3 && code < 85 && MainActivity.remoteKey(code)) return message("result", "ok", true);
        if (code == 3) return toLauncher("launcher.home", request);
        if (!RayLauncherActivity.isHomeActive() || code >= 85) {
            // OK clicks under the air-mouse pointer when it is showing, otherwise it is the D-pad centre
            boolean applied = code == 23 && RayGlobalControl.state(service).optBoolean("pointerActive")
                    ? RayGlobalControl.tap(service) : RayGlobalControl.injectKey(service, code);
            return applied ? message("result", "ok", true)
                    : message("result", "ok", false, "error", DimAccessibilityService.instance == null ? "accessibility" : "unsupported");
        }
        return toLauncher(name, request);
    }

    private JSONObject delta(JSONObject request) { // relative motion: summed (never latest-wins), moved once per vsync
        RayPointerUdp.delta(service, (int) Math.max(-32767, Math.min(32767, request.optDouble("dx", 0))),
                (int) Math.max(-32767, Math.min(32767, request.optDouble("dy", 0))));
        return message("result", "ok", true);
    }

    private JSONObject setWeather(JSONObject request) { // network: runs on this reader thread, never on the UI thread
        try { return RayLauncherActivity.command(service, new JSONObject(request.toString()).put("type", "weather.set")); }
        catch (org.json.JSONException e) { return message("result", "ok", false); }
    }

    private JSONObject applyScene(JSONObject request) {
        String scene = request.optString("id", request.optString("scene", ""));
        try {
            if (scene.equals("cinema")) return setFilter(new JSONObject().put("on", true).put("red", 15).put("bright", 55).put("temp", 1500));
            if (scene.equals("night")) return setFilter(new JSONObject().put("on", true).put("red", 20).put("bright", 10).put("temp", 1100));
            if (scene.equals("reset")) return setFilter(new JSONObject().put("on", true).put("red", 0).put("bright", 100).put("temp", 1100));
        } catch (org.json.JSONException ignored) { }
        return new JSONObject();
    }

    /** The commands the launcher activity runs on the UI thread: build its payload, then hand it over. */
    private JSONObject toLauncher(String name, JSONObject request) {
        JSONObject payload = launcherPayload(name, request);
        if (payload == null) return new JSONObject();
        if (payload.optString("type").startsWith("remote.") && !payload.has("visible")
                && (name.equals("remote.motion") || name.equals("remote.pointer") || name.equals("motion") || name.equals("touch"))) {
            postLatestMove(payload);
            return message("result", "ok", true);
        }
        return runOnMain(payload);
    }

    private JSONObject launcherPayload(String name, JSONObject request) {
        JSONObject payload = new JSONObject();
        try {
            if (name.equals("app.launch") || name.equals("launch")) payload.put("type", "app.launch").put("package", request.optString("package"));
            else if (name.equals("remote.motion") || name.equals("motion")) payload.put("type", "remote.motion").put("x", request.optDouble("x", -1)).put("y", request.optDouble("y", -1));
            else if (name.equals("remote.pointer") || name.equals("touch")) {
                payload.put("type", "remote.pointer").put("x", request.optDouble("x", -1)).put("y", request.optDouble("y", -1));
                if (request.has("visible")) payload.put("visible", request.optBoolean("visible"));
            }
            else if (name.equals("recenter")) payload.put("type", "remote.pointer").put("x", 0.5).put("y", 0.5);
            else if (name.equals("theme.set")) {
                payload.put("type", "theme.set");
                if (request.has("color")) payload.put("color", request.get("color"));
                if (request.has("style")) payload.put("style", request.get("style"));
                if (request.has("skin")) payload.put("skin", request.get("skin"));
                if (request.has("remoteSkin")) payload.put("remoteSkin", request.get("remoteSkin"));
                if (request.has("daynight")) payload.put("daynight", request.get("daynight"));
            }
            else if (name.equals("vpn.open")) payload.put("type", "vpn.open").put("package", request.optString("pkg", request.optString("package", "")));
            else if (name.equals("weather.consent")) payload.put("type", "weather.consent").put("accepted", request.optBoolean("accepted"));
            else if (name.equals("music.set")) payload.put("type", "music.set").put("on", request.opt("on"));
            else if (name.equals("launcher.home") || name.equals("home") || name.equals("apps")) payload.put("type", "launcher.home");
            else payload.put("type", "remote.key").put("key", keyName(request.optString("key", name)));
        } catch (org.json.JSONException e) {
            return null;
        }
        return payload;
    }

    /** Latest wins: the reader thread never waits for the UI thread, so a busy frame cannot back packets up into a burst. */
    private void postLatestMove(JSONObject payload) {
        if (pendingMove.getAndSet(payload) == null) main.post(new Runnable() {
            @Override public void run() {
                JSONObject p = pendingMove.getAndSet(null);
                if (p != null) try { RayLauncherActivity.command(service, p); } catch (Exception ignored) { }
            }
        });
    }

    private JSONObject runOnMain(JSONObject payload) {
        CountDownLatch done = new CountDownLatch(1);
        JSONObject[] result = new JSONObject[1];
        main.post(new Runnable() {
            @Override public void run() {
                try { result[0] = RayLauncherActivity.command(service, payload); }
                catch (Exception ignored) { }
                finally { done.countDown(); }
            }
        });
        try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return result[0];
    }

    /** A link shared from the phone, opened on the TV by whatever app handles it. Only http and https. */
    private boolean openUrl(String url) {
        if (url == null || url.length() > 2048) return false;
        android.net.Uri uri = android.net.Uri.parse(url.trim());
        String scheme = uri.getScheme();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) || uri.getHost() == null || uri.getHost().isEmpty()) return false;
        // from the background Android blocks it silently, so saying "sent" would be a lie
        if (!RayLauncherActivity.isHomeActive() && !android.provider.Settings.canDrawOverlays(service)) return false;
        try {
            service.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
                    .addCategory(android.content.Intent.CATEGORY_BROWSABLE).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (RuntimeException noHandler) {
            return false;
        }
    }

    /** Companion for the app on screen: transport controls, its search and its recommendations. */
    private JSONObject media(String name, JSONObject request) {
        String pkg = RayMedia.foreground(service);
        boolean ok;
        if (name.equals("media.control")) ok = RayMedia.control(service, pkg, request.optString("action"), request.optLong("ms", 0));
        else if (name.equals("media.search")) ok = RayMedia.search(service, pkg, request.optString("query"));
        else ok = RayMedia.openSuggestion(service, pkg, request.optString("id", ""));
        return message("result", "ok", ok);
    }

    private JSONObject setFilter(JSONObject values) {
        RemoteServer.SetTask task = new RemoteServer.SetTask(service,
                values.has("red") ? values.optInt("red", -1) : -1,
                values.has("brightness") ? values.optInt("brightness", -1) : values.has("bright") ? values.optInt("bright", -1) : -1,
                values.has("temp") ? values.optInt("temp", -1) : -1,
                values.has("on") ? (values.optBoolean("on") ? 1 : 0) : -1);
        CountDownLatch done = new CountDownLatch(1);
        main.post(new Runnable() { @Override public void run() { task.run(); done.countDown(); } });
        try { done.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        JSONObject result = new JSONObject();
        try { result.put("ok", done.getCount() == 0); } catch (org.json.JSONException ignored) { }
        return result;
    }

    private JSONObject setAudio(JSONObject values) {
        RemoteServer.AudioTask task = new RemoteServer.AudioTask(service, values);
        main.post(task);
        boolean applied = task.await();
        JSONObject result = new JSONObject();
        try { result.put("ok", applied); } catch (org.json.JSONException ignored) { }
        return result;
    }

    private static String keyName(String key) {
        String k = key.toUpperCase(java.util.Locale.ROOT);
        return k.startsWith("DPAD_") ? k.substring(5) : k.equals("ENTER") ? "OK" : k;
    }

    private static int keyCode(String key) {
        return "UP".equals(key) ? 19 : "DOWN".equals(key) ? 20 : "LEFT".equals(key) ? 21
                : "RIGHT".equals(key) ? 22 : "OK".equals(key) || "ENTER".equals(key) || "CENTER".equals(key) ? 23
                : "BACK".equals(key) ? 4 : "HOME".equals(key) ? 3 : "MENU".equals(key) ? 82
                : "MEDIA_PLAY_PAUSE".equals(key) ? 85 : "MEDIA_REWIND".equals(key) ? 89
                : "MEDIA_FAST_FORWARD".equals(key) ? 90 : 0;
    }
}
