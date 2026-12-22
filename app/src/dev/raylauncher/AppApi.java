package dev.raylauncher;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * API of the phone app's connect screen (assets/ray.html, #local mode), answered only on loopback connections:
 *
 *   GET  /api/discovered TVs announced on the network (mDNS, see Discovery) and not saved yet
 *   GET  /api/devices    saved devices [{"id":"host:port","name":..,"host":..,"port":..}] (keys stay in the app)
 *   POST /api/devices    {"op":"pairstart","host":..,"port":..} | {"op":"pair","host":..,"port":..,"pin":"1234","did":..,"name":..}:
 *                        the TV shows its code (POST /api/pair/start), then the code is traded for its key (POST /api/pair/finish)
 *                        and the TV saved: {"ok":true,"id":..} or {"ok":false,"error":"pin|closed|locked|wait|unreachable"}
 *   GET  /d/{host:port}/api/info   forwarded to that saved device with its pairing key (also after Discovery moved it)
 */
final class AppApi {
    /** Old id -> new id of TVs found at a new address while the app runs, for pages still using the old id. */
    private static final java.util.Map<String, String> MOVED = new java.util.concurrent.ConcurrentHashMap<>();

    static void noteMoved(String oldId, String newId) {
        MOVED.put(oldId, newId);
    }
    
    private AppApi() {
    }

    static String devices(SharedPreferences p) {
        JSONArray a = Devices.load(p), out = new JSONArray();
        try {
            for (int i = 0; i < a.length(); i++) {
                JSONObject d = a.optJSONObject(i);
                if (d == null) continue;
                out.put(new JSONObject().put("id", d.optString("host") + ":" + d.optInt("port"))
                        .put("name", d.optString("name")).put("host", d.optString("host")).put("port", d.optInt("port"))
                        .put("type", d.optString("type")).put("did", d.optString("did")));
            }
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return out.toString();
    }

    /** Starts or finishes pairing; returns the JSON answer, null if the request is not valid. */
    static String changeDevices(SharedPreferences p, JSONObject j) {
        String op = j.optString("op");
        if (!op.equals("pairstart") && !op.equals("pair")) return null;
        return pair(p, op.equals("pair"), j.optString("host"), j.optInt("port", RemoteServer.PORT), j.optString("pin"),
                j.optString("did"), Devices.cleanName(j.optString("name", null)));
    }

    /** Pairs with a TV by the code on its screen; the JSON answer says what went wrong. */
    private static String pair(SharedPreferences p, boolean finish, String host, int port, String pin, String did, String name) {
        if (!host.matches("[A-Za-z0-9.-]{1,253}") || port < 1 || port > 65535 || (finish && !pin.matches("[0-9]{4}"))) return null;
        String error = "unreachable";
        try {
            byte[] body = (finish ? "{\"pin\":\"" + pin + "\"}" : "{}").getBytes(StandardCharsets.UTF_8);
            Object[] r = call(host, port, "", finish ? "/api/pair/finish" : "/api/pair/start", "POST", body, body.length);
            int code = (Integer) r[0];
            JSONObject a = new JSONObject(text((byte[]) r[1], ((byte[]) r[1]).length));
            if (code == 200 && !finish) return "{\"ok\":true,\"shown\":" + a.optBoolean("shown") + "}";
            if (code == 200) {
                String k = a.optString("k");
                if (k.matches("[0-9a-f]{1,128}")) {
                    try { // the row tapped may be another TV that had this address before: its own name and id count
                        r = call(host, port, k, "/api/info", "GET", new byte[0], 0);
                        a = new JSONObject(text((byte[]) r[1], ((byte[]) r[1]).length));
                        if (!a.optString("name").isEmpty()) name = Devices.cleanName(a.optString("name"));
                        if (!a.optString("id").isEmpty()) did = a.optString("id");
                    } catch (IOException | JSONException e) {
                        did = ""; // paired all the same: PhoneActivity asks for them when it opens the TV
                    }
                    Devices.upsert(p, name, host, port, k);
                    if (did.matches("[0-9a-f]{1,32}")) Devices.setField(p, host, port, "did", did);
                    return "{\"ok\":true,\"id\":" + JSONObject.quote(host + ":" + port) + "}";
                }
            } else if (code == 429) {
                error = "wait";
            } else if (code == 403) {
                error = a.optString("error");
                if (!error.equals("closed") && !error.equals("locked")) error = "pin";
            }
        } catch (IOException | JSONException e) {
            // unreachable
        }
        return "{\"ok\":false,\"error\":\"" + error + "\"}";
    }

    /** Forwards /d/{host:port}/api/info to the saved device and writes its answer (502 if unreachable). */
    static void forward(SharedPreferences p, String path, String method, byte[] body, int length, OutputStream out)
            throws IOException {
        int slash = path.indexOf('/', 3);
        String id = slash > 3 ? path.substring(3, slash) : "";
        try {
            id = java.net.URLDecoder.decode(id, "UTF-8"); // the page may send "host%3Aport"
        } catch (IllegalArgumentException e) {
            id = "";
        }
        String rest = slash > 3 ? path.substring(slash) : "";
        JSONObject d = Devices.byId(p, id);
        if (d == null && MOVED.containsKey(id)) d = Devices.byId(p, MOVED.get(id));
        if (d == null || !rest.equals("/api/info") || !method.equals("GET")) {
            RemoteServer.send(out, 404, "application/json", "{\"error\":\"not found\"}");
            return;
        }
        String host = d.optString("host");
        int port = d.optInt("port");
        Object[] r;
        try {
            if (!mayGetKey(p, d)) {
                RemoteServer.send(out, 403, "application/json", "{\"error\":\"pairing key\"}");
                return;
            }
            r = call(host, port, d.optString("key"), rest, method, body, length);
        } catch (IOException e) { // a TV at a new address is followed by Discovery (mDNS)
            RemoteServer.send(out, 502, "application/json", "{\"error\":\"unreachable\"}");
            return;
        }
        RemoteServer.send(out, (Integer) r[0], "application/json", (byte[]) r[1]);
    }

    /**
     * False when a TV that could prove it holds its key (/api/proof) no longer does: another device has its address
     * (other Wi-Fi, DHCP) or its key was changed. A TV that never proved it (older version, port forwarding) is trusted.
     */
    static boolean mayGetKey(SharedPreferences p, JSONObject d) throws IOException {
        String host = d.optString("host");
        int port = d.optInt("port");
        if (proves(host, port, d.optString("key"))) {
            if (d.optString("proof").isEmpty()) Devices.setField(p, host, port, "proof", "1");
            return true;
        }
        return d.optString("proof").isEmpty();
    }

    /** Asks that address for a hash only the holder of the key can make; the key itself is not sent. */
    static boolean proves(String host, int port, String key) throws IOException {
        byte[] random = new byte[16];
        new java.security.SecureRandom().nextBytes(random);
        StringBuilder nonce = new StringBuilder();
        for (byte x : random) nonce.append(String.format("%02x", x));
        byte[] ask = ("{\"n\":\"" + nonce + "\"}").getBytes(StandardCharsets.UTF_8);
        Object[] r = call(host, port, "", "/api/proof", "POST", ask, ask.length);
        if ((Integer) r[0] != 200) return false;
        String address = java.net.InetAddress.getByName(host).getHostAddress(); // the TV hashes its address, not its name
        try {
            String proof = new JSONObject(text((byte[]) r[1], ((byte[]) r[1]).length)).optString("proof");
            return java.security.MessageDigest.isEqual(PinGate.proof(key, nonce.toString(), address).getBytes(StandardCharsets.UTF_8),
                    proof.getBytes(StandardCharsets.UTF_8));
        } catch (JSONException e) {
            return false;
        }
    }

    /** One request to a TV: {status code, body}. */
    static Object[] call(String host, int port, String key, String rest, String method, byte[] body, int length)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + host + ":" + port + rest)
                .openConnection();
        c.setInstanceFollowRedirects(false); // X-Key would follow to any address
        c.setConnectTimeout(2500);
        c.setReadTimeout(4000);
        c.setRequestMethod(method);
        c.setRequestProperty("X-Key", key);
        if (method.equals("POST")) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body, 0, length);
            }
        }
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        byte[] answer = in == null ? new byte[0] : readAll(in);
        return new Object[] {code, answer};
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = i.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > 256 * 1024) throw new IOException("too large");
            }
            return b.toByteArray();
        }
    }

    static String text(byte[] body, int length) {
        return new String(body, 0, length, StandardCharsets.UTF_8);
    }
}
