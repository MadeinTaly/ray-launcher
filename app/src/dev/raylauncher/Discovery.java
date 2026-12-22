package dev.raylauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Finds RAY TVs on the local network with mDNS / DNS-SD while the phone screen is open (like the WLED app:
 * NsdManager discovery plus a Wi-Fi multicast lock, services resolved one at a time). A saved TV seen at a new
 * address is moved there at once; TVs not saved yet are listed for "Add device" (GET /api/discovered).
 */
final class Discovery {
    /** Devices seen in this session, by id: {id, name, type, host, port}. */
    private static final Map<String, JSONObject> FOUND = new LinkedHashMap<>();

    private final NsdManager nsd;
    private final WifiManager.MulticastLock lock;
    private static final java.util.Set<String> PENDING = new java.util.HashSet<>();

    private final SharedPreferences prefs;
    private final Runnable moved; // called on a background thread after a saved TV was moved to a new address
    private final ArrayDeque<NsdServiceInfo> queue = new ArrayDeque<>();
    private boolean running;
    private Listener discovery, resolver; // resolver: the resolve in progress

    Discovery(Context context, SharedPreferences prefs, Runnable moved) {
        this.prefs = prefs;
        this.moved = moved;
        nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        lock = wifi == null ? null : wifi.createMulticastLock("ray-discovery");
        if (lock != null) lock.setReferenceCounted(false);
    }

    synchronized void start() {
        if (running || nsd == null) return;
        try {
            if (lock != null) lock.acquire();
            synchronized (FOUND) {
                FOUND.clear(); // the phone may be on another network now
            }
            resolver = null;
            discovery = new Listener();
            nsd.discoverServices(Advertiser.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
            running = true;
        } catch (RuntimeException e) {
            release();
        }
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        queue.clear();
        try {
            nsd.stopServiceDiscovery(discovery);
        } catch (RuntimeException ignored) {
        }
        release();
    }

    private void release() {
        try {
            if (lock != null && lock.isHeld()) lock.release();
        } catch (RuntimeException ignored) {
        }
    }

    /** TVs seen on the network and not saved yet. */
    static String unsaved(SharedPreferences p) {
        JSONArray saved = Devices.load(p), out = new JSONArray();
        synchronized (FOUND) {
            for (JSONObject d : FOUND.values()) {
                boolean known = false;
                for (int i = 0; i < saved.length(); i++) {
                    JSONObject s = saved.optJSONObject(i);
                    if (s != null && (d.optString("id").equals(s.optString("did"))
                            // another TV at the address of a saved one is still a TV to add
                            || (s.optString("did").isEmpty() && d.optString("host").equals(s.optString("host")) && d.optInt("port") == s.optInt("port")))) {
                        known = true;
                    }
                }
                if (!known) out.put(d);
            }
        }
        return out.toString();
    }

    // ---- discovery ----

    private static final java.util.concurrent.ScheduledThreadPoolExecutor TIMER = new java.util.concurrent.ScheduledThreadPoolExecutor(1, new java.util.concurrent.ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "ray-discovery");
            t.setDaemon(true);
            return t;
        }
    });

    private static void later(Runnable r, long ms) { TIMER.schedule(r, ms, java.util.concurrent.TimeUnit.MILLISECONDS); }

    /** Resolves the queued services one at a time (older Android allows only one resolve at once). */
    private void next() {
        NsdServiceInfo s;
        Listener l;
        synchronized (this) {
            if (resolver != null || queue.isEmpty() || !running) return;
            l = resolver = new Listener();
            s = queue.poll();
        }
        final Listener asked = l;
        later(new Runnable() {
            @Override public void run() { // a TV that left can keep a resolve waiting for good
                synchronized (Discovery.this) {
                    if (resolver != asked) return;
                    resolver = null;
                }
                next();
            }
        }, 5000);
        try {
            nsd.resolveService(s, l);
        } catch (RuntimeException e) {
            synchronized (this) {
                if (resolver == l) resolver = null;
            }
        }
    }

    private void found(final String id, String name, String type, final String host, final int port) {
        if (!id.matches("[0-9a-f]{1,32}")) return;
        try {
            JSONObject d = new JSONObject().put("id", id).put("name", Devices.cleanName(name)).put("type", type)
                    .put("host", host).put("port", port);
            synchronized (FOUND) {
                FOUND.put(id, d);
            }
        } catch (JSONException e) {
            return;
        }
        // a saved TV announced at a new address (DHCP after a reboot): follow it
        JSONArray saved = Devices.load(prefs);
        for (int i = 0; i < saved.length(); i++) {
            JSONObject s = saved.optJSONObject(i);
            if (s == null || !id.equals(s.optString("did"))) continue;
            if (!s.optString("host").equals(host) || s.optInt("port") != port) {
                final String key = s.optString("key"), pend = id + "@" + host + ":" + port;
                synchronized (PENDING) {
                    if (!PENDING.add(pend)) continue;
                }
                // the announcement is unauthenticated: move only once the new address proves it holds the key
                Thread t = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            if (!AppApi.proves(host, port, key)) return;
                            String old = Devices.move(prefs, id, host, port);
                            if (old == null) return;
                            AppApi.noteMoved(old, host + ":" + port);
                            moved.run();
                        } catch (java.io.IOException e) {
                            // not that device (or not answering): keep the saved address
                        } finally {
                            synchronized (PENDING) {
                                PENDING.remove(pend);
                            }
                        }
                    }
                }, "ray-move");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    /** One per call: NsdManager refuses a listener still in use ("listener already in use"), also for another kind of call. */
    private final class Listener implements NsdManager.DiscoveryListener, NsdManager.ResolveListener {
        @Override
        public void onServiceFound(NsdServiceInfo service) {
            synchronized (Discovery.this) {
                if (!running || this != discovery) return;
                queue.add(service);
            }
            next();
        }

        @Override
        public void onServiceLost(NsdServiceInfo service) {
            String name = Devices.cleanName(service.getServiceName());
            if (this != discovery) return;
            synchronized (FOUND) {
                for (java.util.Iterator<JSONObject> i = FOUND.values().iterator(); i.hasNext(); )
                    if (i.next().optString("name").equals(name)) i.remove();
            }
        }

        @Override
        public void onServiceResolved(NsdServiceInfo s) {
            synchronized (Discovery.this) {
                if (this != resolver) return; // from before a stop
                resolver = null;
            }
            InetAddress a = s.getHost();
            Map<String, byte[]> attrs = s.getAttributes();
            byte[] idBytes = attrs == null ? null : attrs.get("id");
            if (a instanceof Inet4Address && idBytes != null) {
                String id = new String(idBytes, StandardCharsets.UTF_8);
                byte[] t = attrs.get("type");
                found(id, s.getServiceName(), t == null ? "tv" : new String(t, StandardCharsets.UTF_8), a.getHostAddress(), s.getPort());
            }
            next();
        }

        @Override
        public void onResolveFailed(NsdServiceInfo s, int errorCode) {
            boolean busy = errorCode == NsdManager.FAILURE_ALREADY_ACTIVE; // one from before a pause still runs
            synchronized (Discovery.this) {
                if (this != resolver) return;
                resolver = null;
                if (busy && running) queue.add(s);
            }
            if (!busy) next();
            else later(new Runnable() {
                @Override public void run() { next(); }
            }, 500);
        }

        @Override
        public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            synchronized (Discovery.this) {
                if (this != discovery) return;
                running = false;
            }
            release();
        }

        @Override
        public void onDiscoveryStarted(String serviceType) {
        }

        @Override
        public void onDiscoveryStopped(String serviceType) {
        }

        @Override
        public void onStopDiscoveryFailed(String serviceType, int errorCode) {
        }
    }
}
