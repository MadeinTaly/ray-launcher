package dev.raylauncher;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;

/** Plain JVM, with a real org.json jar before the android.jar on the classpath (the android.jar has only stubs). */
public class DevicesTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    /** Preferences in memory: strings only. */
    static SharedPreferences prefs() {
        final Map<String, Object> m = new ConcurrentHashMap<>();
        final ClassLoader cl = DevicesTest.class.getClassLoader();
        final Object[] editor = new Object[1];
        editor[0] = Proxy.newProxyInstance(cl, new Class<?>[] {SharedPreferences.Editor.class}, new InvocationHandler() {
            @Override public Object invoke(Object p, Method f, Object[] a) {
                if (f.getName().startsWith("put")) m.put((String) a[0], a[1]);
                return f.getReturnType() == boolean.class ? (Object) true : f.getReturnType() == void.class ? null : editor[0];
            }
        });
        return (SharedPreferences) Proxy.newProxyInstance(cl, new Class<?>[] {SharedPreferences.class}, new InvocationHandler() {
            @Override public Object invoke(Object p, Method f, Object[] a) {
                if (f.getName().equals("edit")) return editor[0];
                Object v = m.get((String) a[0]);
                return v == null ? a[1] : v;
            }
        });
    }

    static void tv(SharedPreferences p, String name, String host, String key, String did) {
        Devices.upsert(p, name, host, 8766, key);
        Devices.setField(p, host, 8766, "did", did);
    }

    static String keyAt(SharedPreferences p, String host) {
        JSONObject d = Devices.byId(p, host + ":8766");
        return d == null ? null : d.optString("key");
    }

    public static void main(String[] args) throws Exception {
        // the router gave two saved TVs each other's address: neither may be lost, and the chosen TV stays the chosen one
        SharedPreferences p = prefs();
        tv(p, "A", "10.0.0.2", "aa", "a1");
        tv(p, "B", "10.0.0.3", "bb", "b1");
        p.edit().putString(PhoneActivity.LAST_DEVICE, "10.0.0.2:8766").apply();
        check("10.0.0.2:8766".equals(Devices.move(p, "a1", "10.0.0.3", 8766)), "A moved");
        check("aa".equals(keyAt(p, "10.0.0.3")) && "bb".equals(keyAt(p, "10.0.0.2")), "swap keeps both: " + Devices.load(p));
        check(Devices.move(p, "b1", "10.0.0.2", 8766) == null, "B is already there");
        check("aa".equals(keyAt(p, "10.0.0.3")) && "bb".equals(keyAt(p, "10.0.0.2")), "still both");
        check("10.0.0.3:8766".equals(p.getString(PhoneActivity.LAST_DEVICE, "")), "the chosen TV is still A");

        // an older entry of the same TV at the new address is replaced
        p = prefs();
        tv(p, "A", "10.0.0.2", "aa", "a1");
        Devices.upsert(p, null, "10.0.0.9", 8766, "aa");
        Devices.move(p, "a1", "10.0.0.9", 8766);
        check(Devices.load(p).length() == 1 && "aa".equals(keyAt(p, "10.0.0.9")), "one entry for one TV");

        // the same TV paired again at a new address: its entry at the old address goes
        p = prefs();
        tv(p, "A", "10.0.0.2", "aa", "a1");
        tv(p, "A", "10.0.0.7", "aa", "a1");
        check(Devices.load(p).length() == 1 && "aa".equals(keyAt(p, "10.0.0.7")), "not listed twice");

        // another TV paired at the address of a saved one: nothing of the old one stays
        p = prefs();
        tv(p, "A", "10.0.0.2", "aa", "a1");
        Devices.upsert(p, null, "10.0.0.2", 8766, "bb");
        JSONObject d = Devices.byId(p, "10.0.0.2:8766");
        check(!d.has("did") && d.optString("name").equals("10.0.0.2"), "id and name of the old TV dropped: " + d);
        Devices.upsert(p, "B", "10.0.0.2", 8766, "bb");
        Devices.upsert(p, null, "10.0.0.2", 8766, "bb");
        check(Devices.byId(p, "10.0.0.2:8766").optString("name").equals("B"), "same key: name kept");

        // the server, mDNS and main threads change the list at the same time
        final SharedPreferences q = prefs();
        final CountDownLatch go = new CountDownLatch(1);
        Thread[] t = new Thread[8];
        for (int i = 0; i < t.length; i++) {
            final int n = i;
            t[i] = new Thread() {
                @Override public void run() {
                    try { go.await(); } catch (InterruptedException e) { return; }
                    for (int j = 0; j < 20; j++) Devices.upsert(q, "x", "10.0." + n + "." + j, 8766, "cc");
                }
            };
            t[i].start();
        }
        go.countDown();
        for (Thread x : t) x.join();
        JSONArray all = Devices.load(q);
        check(all.length() == 160, "no lost TVs: " + all.length() + " of 160");
        System.out.println("Devices ok");
    }
}
