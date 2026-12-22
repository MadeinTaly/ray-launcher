package dev.raylauncher;

import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Saved devices of the phone app: a JSON array [{name, host, port, key, type, did, proof}] in the shared preferences.
 * The server, mDNS and main threads change it: every change is one synchronized read and write.
 */
final class Devices {
    private static final String PREF = "devices";
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.\\-]{1,253}");
    private static final Pattern KEY = Pattern.compile("[0-9a-f]{1,128}");
    private static final Pattern FRAGMENT_KEY = Pattern.compile("(?:^|&)k=([0-9a-f]+)");

    private Devices() {
    }

    static JSONArray load(SharedPreferences p) {
        try {
            return new JSONArray(p.getString(PREF, "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    static int find(JSONArray a, String host, int port) {
        for (int i = 0; i < a.length(); i++) {
            JSONObject d = a.optJSONObject(i);
            if (d != null && d.optString("host").equals(host) && d.optInt("port") == port) return i;
        }
        return -1;
    }

    /** Adds the device, or updates its name when one is given. Another key at a saved address is another TV: it starts afresh. */
    static synchronized void upsert(SharedPreferences p, String name, String host, int port, String key) {
        JSONArray a = load(p);
        int i = find(a, host, port);
        try {
            JSONObject d = i >= 0 ? a.getJSONObject(i) : new JSONObject();
            if (i >= 0 && !key.equals(d.optString("key"))) a.put(i, d = new JSONObject());
            d.put("host", host).put("port", port).put("key", key);
            if (name != null && !name.isEmpty()) d.put("name", name);
            else if (!d.has("name")) d.put("name", host);
            if (i < 0) a.put(d);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        p.edit().putString(PREF, a.toString()).apply();
    }

    static synchronized void rename(SharedPreferences p, String host, int port, String name) {
        JSONArray a = load(p);
        int i = find(a, host, port);
        if (i < 0 || name.isEmpty()) return;
        try {
            a.getJSONObject(i).put("name", name);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        p.edit().putString(PREF, a.toString()).apply();
    }

    /**
     * The TV with this network id proved it is at a new address: its old "host:port" id, or null if it was there already.
     * Another TV saved at that address takes the old one (the router swapped them) until it is seen itself.
     */
    static synchronized String move(SharedPreferences p, String did, String host, int port) {
        JSONArray a = load(p);
        JSONObject d = null;
        for (int i = 0; i < a.length() && d == null; i++) {
            JSONObject x = a.optJSONObject(i);
            if (x != null && did.equals(x.optString("did"))) d = x;
        }
        if (d == null || (d.optString("host").equals(host) && d.optInt("port") == port)) return null;
        String old = d.optString("host") + ":" + d.optInt("port"), now = host + ":" + port, last = p.getString(PhoneActivity.LAST_DEVICE, "");
        SharedPreferences.Editor e = p.edit();
        if (last.equals(old)) e.putString(PhoneActivity.LAST_DEVICE, now);
        int i = find(a, host, port);
        try {
            if (i >= 0) {
                JSONObject other = a.getJSONObject(i);
                if (other.optString("key").equals(d.optString("key"))) {
                    a.remove(i); // the same TV, added again by its link
                } else {
                    other.put("host", d.optString("host")).put("port", d.optInt("port"));
                    if (last.equals(now)) e.putString(PhoneActivity.LAST_DEVICE, old);
                }
            }
            d.put("host", host).put("port", port).put("proof", "1");
        } catch (JSONException x) {
            throw new IllegalStateException(x);
        }
        e.putString(PREF, a.toString()).apply();
        return old;
    }

    /** Sets one string field of a saved device (e.g. "did", its network id). */
    static synchronized void setField(SharedPreferences p, String host, int port, String key, String value) {
        JSONArray a = load(p);
        int i = find(a, host, port);
        if (i < 0) return;
        try {
            a.getJSONObject(i).put(key, value);
            if (key.equals("did")) // the same TV saved before at another address
                for (int j = a.length() - 1; j >= 0; j--) if (j != i && value.equals(a.getJSONObject(j).optString("did"))) a.remove(j);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        p.edit().putString(PREF, a.toString()).apply();
    }

    /** JSON object of the device with this "host:port" id, or null. */
    static JSONObject byId(SharedPreferences p, String id) {
        int c = id.lastIndexOf(':');
        if (c <= 0) return null;
        try {
            JSONArray a = load(p);
            int i = find(a, id.substring(0, c), Integer.parseInt(id.substring(c + 1)));
            return i >= 0 ? a.optJSONObject(i) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Saves the device of a pairing link: raylauncher://add?host=..&port=..&k=..&name=.. or the TV's QR link
     * http://IP:8766/#k=... Returns its "host:port" id, or null if the link is not valid.
     */
    static String addLink(SharedPreferences p, Uri u) {
        if (u == null || !u.isHierarchical()) return null; // "http:x" in a QR: getQueryParameter would throw
        String host, key, name = null;
        int port = RemoteServer.PORT;
        if ("raylauncher".equals(u.getScheme())) {
            host = u.getQueryParameter("host");
            key = u.getQueryParameter("k");
            name = u.getQueryParameter("name");
            try {
                String ps = u.getQueryParameter("port");
                if (ps != null) port = Integer.parseInt(ps);
            } catch (NumberFormatException e) {
                return null;
            }
        } else if ("http".equals(u.getScheme())) {
            host = u.getHost();
            if (u.getPort() > 0) port = u.getPort();
            key = u.getQueryParameter("k");
            String f = u.getFragment();
            if (key == null && f != null) {
                Matcher m = FRAGMENT_KEY.matcher(f);
                if (m.find()) key = m.group(1);
            }
        } else {
            return null;
        }
        if (host == null || !HOST.matcher(host).matches() || key == null || !KEY.matcher(key).matches()
                || port < 1 || port > 65535) return null;
        upsert(p, cleanName(name), host, port, key);
        return host + ":" + port;
    }

    /** Device name without control characters, at most 40 characters; null stays null. */
    static String cleanName(String name) {
        if (name == null) return null;
        name = name.replaceAll("\\p{Cntrl}", "").trim();
        return name.length() > 40 ? name.substring(0, 40) : name;
    }
}
