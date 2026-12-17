package dev.raylauncher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps the screen filter in step with MidnightBeam (dev.midnightbeam) when it is installed on the same device
 * (link protocol 1): its calls to us land here ("get" / "set", only from that package), ours go to its provider
 * from one background thread. The side with the newer time of last user change (prefs "link_ts") wins.
 */
public class LinkProvider extends ContentProvider {
    static final String PEER = "dev.midnightbeam";
    private static final String PEER_AUTHORITY = "dev.midnightbeam.link";
    private static final String TS = "link_ts";
    private static final int MAX_SCHEDULE = 200000;
    private static final Object LOCK = new Object();

    /** The last answer from MidnightBeam says it draws the filter: this app then draws none (two would dim twice). */
    static volatile boolean peerDraws;

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "ray-link");
            t.setDaemon(true);
            return t;
        }
    });
    private static final AtomicReference<Bundle> PENDING = new AtomicReference<>();

    /** Who takes whose settings: the peer if its change is newer; on a tie only when asked to (first contact, both 0). */
    static boolean peerWins(long peerTs, long localTs, boolean tieToPeer) {
        return peerTs > localTs || (tieToPeer && peerTs == 0 && localTs == 0);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!PEER.equals(getCallingPackage())) throw new SecurityException("only " + PEER);
        Context c = getContext();
        if ("get".equals(method)) return state(c);
        if (!"set".equals(method)) return null;
        if (extras != null) {
            try {
                receive(c, extras, false);
            } catch (RuntimeException untrusted) {
            }
        }
        return state(c);
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE);
    }

    /** The filter as the peer sees it: values, schedule, time of the last user change, and whether this app can draw. */
    static Bundle state(Context c) {
        SharedPreferences p = prefs(c);
        Bundle b = new Bundle();
        b.putInt("proto", 1);
        b.putInt("red", p.getInt("red", 0));
        b.putInt("bright", p.getInt("bright", 100));
        b.putInt("temp", p.getInt("temp", DimService.DEFAULT_TEMP));
        b.putBoolean("off", p.getBoolean("off", false));
        b.putString("schedule", DimService.scheduleJson(p));
        b.putLong("ts", p.getLong(TS, 0));
        b.putBoolean("draws", DimAccessibilityService.instance != null || Settings.canDrawOverlays(c));
        return b;
    }

    private static int num(Bundle x, String key, int current) {
        Object o = x.get(key);
        return o instanceof Integer ? (Integer) o : current;
    }

    /** Reads "draws" from a peer bundle (null or unreadable = does not draw); true when the flag changed. */
    private static boolean noteDraws(Bundle x) {
        boolean draws;
        try {
            draws = x != null && x.getBoolean("draws");
        } catch (RuntimeException e) {
            draws = false;
        }
        boolean changed = draws != peerDraws;
        peerDraws = draws;
        return changed;
    }

    /**
     * Takes the peer's state when peerWins says so: persisted first, then the service re-reads it (started if needed).
     * A strictly newer change is a user change there, so it also holds until the next slot like a local one.
     */
    static void receive(Context c, Bundle x, boolean tie) {
        boolean changed = noteDraws(x);
        SharedPreferences p = prefs(c);
        synchronized (LOCK) {
            long local = p.getLong(TS, 0), ts = x.getLong("ts");
            if (peerWins(ts, local, tie)) {
                DimService.storeValues(p, num(x, "red", p.getInt("red", 0)), num(x, "bright", p.getInt("bright", 100)),
                        num(x, "temp", p.getInt("temp", DimService.DEFAULT_TEMP)),
                        x.get("off") instanceof Boolean ? (Boolean) x.get("off") : p.getBoolean("off", false));
                Object s = x.get("schedule");
                if (s instanceof String && ((String) s).length() <= MAX_SCHEDULE && !s.equals(DimService.scheduleJson(p))) {
                    try {
                        JSONObject o = new JSONObject((String) s);
                        DimService.storeSchedule(p, o.optBoolean("enabled", false), o);
                    } catch (JSONException bad) {
                    }
                }
                if (ts > local) DimService.holdManual(p);
                p.edit().putLong(TS, ts).apply();
                changed = true;
            }
        }
        if (changed) DimService.reload(c);
    }

    /** A change made by the user here (not one from the peer or the schedule tick): stamped, then pushed to the peer. */
    static void changed(Context c) {
        synchronized (LOCK) {
            prefs(c).edit().putLong(TS, System.currentTimeMillis()).apply();
        }
        final Context app = c.getApplicationContext();
        PENDING.set(state(app));
        IO.execute(new Runnable() {
            @Override public void run() {
                if (PENDING.getAndSet(null) != null) pushNow(app); // a newer change already took this one's place
            }
        });
    }

    /** On the link thread: sends the current state; the answer only tells whether the peer draws. */
    private static void pushNow(Context app) {
        Bundle answer = call(app, "set", state(app));
        if (noteDraws(answer)) DimService.reload(app);
    }

    /** Service start, or MidnightBeam installed, updated or removed: asks the peer and takes or sends the newer state. */
    static void sync(Context c) {
        final Context app = c.getApplicationContext();
        IO.execute(new Runnable() {
            @Override public void run() {
                Bundle peer = call(app, "get", null);
                if (peer == null) {
                    if (noteDraws(null)) DimService.reload(app);
                    return;
                }
                boolean flag = noteDraws(peer);
                long ts = peer.getLong("ts"), local = prefs(app).getLong(TS, 0);
                if (peerWins(ts, local, true)) {
                    receive(app, peer, true);
                } else {
                    if (ts < local) pushNow(app);
                    if (flag) DimService.reload(app);
                }
            }
        });
    }

    /** One call to the peer; null for any failure (not installed, old version without provider, refused). */
    private static Bundle call(Context app, String method, Bundle extras) {
        try {
            return app.getContentResolver().call(Uri.parse("content://" + PEER_AUTHORITY), method, null, extras);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
