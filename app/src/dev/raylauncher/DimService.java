package dev.raylauncher;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PatternMatcher;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.security.SecureRandom;
import java.util.Calendar;

/**
 * Full-screen, click-through overlay that dims the screen and adds a warm (red) tint.
 * Values change live, without restarting anything:
 *
 *   am start-foreground-service -n dev.raylauncher/.DimService --ei red 60 --ei bright 40 --ei temp 1100
 *   am start-foreground-service -n dev.raylauncher/.DimService --ez off true
 *   am start-foreground-service -n dev.raylauncher/.DimService --ez remote true    (phone remote on/off)
 *
 * red    0-100      strength of the warm filter
 * bright 5-100      100 = no dimming
 * temp   1000-6500  filter colour temperature in kelvin (default 1100, a deep red)
 *
 * It also runs the phone remote (RemoteServer) and the daily schedule: time slots, the active one is the
 * last slot whose time has passed (wrapping over 00:00), applied once when it becomes active, so a manual
 * change lasts until the next slot. Checked every minute.
 * Current state: dumpsys activity service dev.raylauncher/.DimService
 */
public class DimService extends Service implements Runnable {
    static final String PREFS = "dim";
    private static final String CHANNEL = "dim";
    static final int DEFAULT_TEMP = 1100;

    /** The running service, for the link with MidnightBeam (LinkProvider). */
    private static volatile DimService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private final DimOverlay overlay = new DimOverlay(this);
    private final DimSchedule schedule = new DimSchedule();
    private RemoteServer server;
    private Advertiser advertiser;
    private Osd osd;

    // Read by the server thread, so volatile.
    private volatile int red;
    private volatile int bright = 100;
    private volatile int temp = DEFAULT_TEMP;
    private volatile boolean off;
    private volatile boolean remote;
    private boolean local; // phone UI open: serve the page on loopback only (not persisted)

    @Override
    public void onCreate() {
        super.onCreate();
        RayDebug.init(this);
        I18n.init(this);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        RayVpn.start(this);
        instance = this;
        IntentFilter peer = new IntentFilter();
        peer.addAction(Intent.ACTION_PACKAGE_ADDED);
        peer.addAction(Intent.ACTION_PACKAGE_REMOVED);
        peer.addAction(Intent.ACTION_PACKAGE_REPLACED);
        peer.addDataScheme("package");
        peer.addDataSchemeSpecificPart(LinkProvider.PEER, PatternMatcher.PATTERN_LITERAL);
        registerReceiver(peerWatch, peer);
        LinkProvider.sync(this);
    }

    private final BroadcastReceiver peerWatch = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            LinkProvider.sync(context);
        }
    };

    /** From any thread: re-reads the prefs and renders; starts the service if it is not running (persisted prefs are enough if that fails). */
    static void reload(Context context) {
        final DimService s = instance;
        if (s != null) {
            s.main.post(new Runnable() { @Override public void run() { s.reloadAndRender(); } });
            return;
        }
        try {
            Compat.startForegroundService(context, new Intent(context, DimService.class));
        } catch (RuntimeException backgroundStart) {
        }
    }

    private void reloadAndRender() {
        load();
        main.removeCallbacks(this);
        run();
        render();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(1, buildNotification());
        load();
        if (intent != null) {
            boolean newValues = intent.hasExtra("red") || intent.hasExtra("bright") || intent.hasExtra("temp");
            if (newValues || intent.hasExtra("off")) {
                setValues(intent.getIntExtra("red", red), intent.getIntExtra("bright", bright),
                        intent.getIntExtra("temp", temp), intent.getBooleanExtra("off", !newValues && off));
                holdManual(prefs);
                LinkProvider.changed(this);
            }
            if (intent.hasExtra("remote")) {
                remote = intent.getBooleanExtra("remote", false);
                prefs.edit().putBoolean("remote", remote).apply();
            }
            if (intent.hasExtra("refresh")) overlay.remove(); // re-created in the right window by render()
            if (intent.hasExtra("local")) local = intent.getBooleanExtra("local", false);
            if (intent.getBooleanExtra("newkey", false)) newPairingKey(prefs);
            if (intent.hasExtra("schedule")) { // the TV's own night filter (MainActivity)
                try { applySchedule(intent.getBooleanExtra("scheduleOn", true), new JSONObject(intent.getStringExtra("schedule"))); }
                catch (JSONException bad) { }
            }
        }
        main.removeCallbacks(this);
        run(); // schedule tick now, then every minute
        return render();
    }

    private void load() {
        red = prefs.getInt("red", 0);
        bright = prefs.getInt("bright", 100);
        temp = prefs.getInt("temp", DEFAULT_TEMP);
        off = prefs.getBoolean("off", false);
        remote = prefs.getBoolean("remote", Compat.isTv(this)); // on TVs the phone remote is on by default
        schedule.load(prefs);
    }

    static void storeValues(SharedPreferences p, int r, int b, int t, boolean o) {
        p.edit().putInt("red", clamp(r, 0, 100)).putInt("bright", clamp(b, 5, 100)).putInt("temp", clamp(t, 1000, 6500))
                .putBoolean("off", o).apply();
    }

    private void setValues(int r, int b, int t, boolean o) {
        storeValues(prefs, r, b, t, o);
        red = prefs.getInt("red", 0);
        bright = prefs.getInt("bright", 100);
        temp = prefs.getInt("temp", DEFAULT_TEMP);
        off = o;
    }

    /** Shows/updates/removes the overlay and the server, and stops the service when nothing needs it. */
    private int render() {
        boolean visible = !off && !(red == 0 && bright == 100);
        if (visible && !LinkProvider.peerDraws) overlay.show(DimOverlay.overlayColor(red, bright, temp)); else overlay.remove(); // MidnightBeam draws it: one overlay only
        if (server != null && (!(remote || local) || server.lan != remote)) {
            server.shutdown();
            RayPointerUdp.stop();
            server = null;
            if (advertiser != null) advertiser.stop();
        }
        if ((remote || local) && server == null) {
            pairingKey(prefs);
            server = new RemoteServer(this, remote);
            server.start();
            if (remote) RayPointerUdp.start(this);
            if (remote) { // announced on the network only when it is reachable from it
                if (advertiser == null) advertiser = new Advertiser(this);
                advertiser.start(deviceName(), deviceId(prefs), Compat.deviceType(this));
            }
        }
        if (!visible && !remote && !local && !schedule.on) {
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        getSystemService(NotificationManager.class).notify(1, buildNotification());
        return START_STICKY;
    }

    // ---- Phone remote (called on the main thread by RemoteServer tasks) ----

    void applyRemote(RemoteServer.SetTask t) {
        boolean newValues = t.red >= 0 || t.bright >= 0 || t.temp >= 0;
        boolean o = t.on >= 0 ? t.on == 0 : (!newValues && off);
        setValues(t.red >= 0 ? t.red : red, t.bright >= 0 ? t.bright : bright, t.temp >= 0 ? t.temp : temp, o);
        holdManual(prefs);
        LinkProvider.changed(this);
        render();
    }

    /** Media volume for the phone: {"volume":{"level","min","max"}}. */
    String audioJson() {
        AudioManager am = getSystemService(AudioManager.class);
        try {
            return new JSONObject().put("volume", new JSONObject()
                    .put("level", am.getStreamVolume(AudioManager.STREAM_MUSIC))
                    .put("min", Build.VERSION.SDK_INT >= 28 ? am.getStreamMinVolume(AudioManager.STREAM_MUSIC) : 0)
                    .put("max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Sets the media volume ({"volume":n}, clamped) and shows it on screen (called on the main thread by AudioTask). */
    void applyAudio(JSONObject body) {
        if (!body.has("volume")) return;
        AudioManager am = getSystemService(AudioManager.class);
        int min = Build.VERSION.SDK_INT >= 28 ? am.getStreamMinVolume(AudioManager.STREAM_MUSIC) : 0;
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamp(body.optInt("volume"), min, max), 0);
        } catch (RuntimeException ignored) { // fixed volume or Do Not Disturb restrictions: the OSD shows what it is
        }
        if (osd == null) osd = new Osd(this);
        int pct = Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / Math.max(1, max));
        osd.show(MainActivity.t("Volume", "Volume"), pct + "%", pct);
    }

    static void storeSchedule(SharedPreferences prefs, boolean enabled, JSONObject body) {
        DimSchedule.storeSchedule(prefs, enabled, body);
    }

    /** The user's new schedule: stored, the slot active now applied, the linked app told. */
    void applySchedule(boolean enabled, JSONObject body) {
        storeSchedule(prefs, enabled, body);
        reloadAndRender();
        LinkProvider.changed(this); // after the tick: the values sent are those of the slot active now
    }

    static String todaySlots(String resolved) {
        return DimSchedule.todaySlots(resolved);
    }

    String pairingKey() {
        return prefs.getString("key", null);
    }

    /** Pairing window (POST /api/pair/start .. finish): one code, 120 s. */
    static final PinGate PAIR = new PinGate();

    /**
     * Set by the home screen while it is in front: run on the main thread each time the pairing window opens or closes
     * (read {@link #pairCode()}; null = closed). While it is null the code is drawn by the Osd overlay instead.
     */
    static volatile Runnable pairListener;

    /** The code of the open pairing window, or null. */
    static String pairCode() {
        return PAIR.code(System.currentTimeMillis());
    }

    /** Main thread: shows the pairing code over everything for its lifetime (null hides it); false if it cannot be drawn. */
    boolean pinOsd(String pin) {
        if (osd == null) osd = new Osd(this);
        if (pin == null) osd.hide();
        return pin == null || osd.showPin(MainActivity.t("Pairing code", "Codice di abbinamento"), pin, PinGate.TTL);
    }

    /** Device name and model, for naming this device in the phone app. */
    String infoJson() {
        try {
            JSONObject control = RayGlobalControl.state(this);
            return new JSONObject().put("name", deviceName()).put("model", android.os.Build.MODEL)
                    .put("type", Compat.deviceType(this)).put("id", deviceId(prefs))
                    .put("ray", new JSONObject().put("supported", true).put("protocol", 1).put("ws", true)
                            .put("controlTier", RayGlobalControl.controlTier(this))
                            .put("globalInput", control.optBoolean("globalInput"))
                            .put("rootChecked", control.optBoolean("rootChecked"))
                            .put("rootAvailable", control.optBoolean("rootAvailable"))
                            .put("motionPointer", control.optBoolean("motionPointer"))).toString();
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    String stateJson() {
        return state(red, bright, temp, off).toString();
    }

    /** State as it will be once a SetTask posted to the main thread has run. */
    String stateJsonWith(RemoteServer.SetTask t) {
        boolean newValues = t.red >= 0 || t.bright >= 0 || t.temp >= 0;
        boolean o = t.on >= 0 ? t.on == 0 : (!newValues && off);
        return state(t.red >= 0 ? clamp(t.red, 0, 100) : red, t.bright >= 0 ? clamp(t.bright, 5, 100) : bright,
                t.temp >= 0 ? clamp(t.temp, 1000, 6500) : temp, o).toString();
    }

    String scheduleJson() {
        return scheduleJson(prefs);
    }

    static String scheduleJson(SharedPreferences p) {
        return DimSchedule.scheduleJson(p);
    }

    private JSONObject state(int r, int b, int t, boolean o) {
        try {
            Calendar now = Calendar.getInstance();
            return new JSONObject().put("on", !o).put("red", r).put("bright", b).put("temp", t)
                    .put("schedule", schedule.on)
                    .put("mode", DimAccessibilityService.instance != null ? "accessibility" : "overlay")
                    .put("clamped", overlay.clamped)
                    .put("blocked", overlay.blocked)
                    // device clock, minutes since 00:00: the page draws the "now" line with it
                    .put("minute", now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                            + now.get(Calendar.SECOND) / 60.0);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    String deviceName() {
        String name = android.provider.Settings.Global.getString(getContentResolver(), "device_name");
        return name != null && !name.isEmpty() ? name : android.os.Build.MODEL;
    }

    /** Random, stable id of this device: it names it on the network (mDNS), unlike the pairing key it is not secret. */
    static String deviceId(SharedPreferences p) {
        String id = p.getString("device_id", null);
        if (id != null) return id;
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        p.edit().putString("device_id", sb.toString()).apply();
        return sb.toString();
    }

    static String pairingKey(SharedPreferences p) {
        String k = p.getString("key", null);
        return k != null ? k : newPairingKey(p);
    }

    static String newPairingKey(SharedPreferences p) {
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        p.edit().putString("key", sb.toString()).commit();
        return sb.toString();
    }

    // ---- Schedule tick ----

    /**
     * Schedule tick. Applies the active slot; in the last minutes of a slot (the transition, default 30 min, at most
     * half the slot) the values glide towards the next slot's, so the change is not noticeable. A manual change
     * (app, phone, adb) holds until the next slot starts. Runs every minute, every 15 s during a transition.
     */
    @Override
    public void run() {
        if (!schedule.on) return;
        Calendar now = Calendar.getInstance();
        long delay = (60 - now.get(Calendar.SECOND)) * 1000L + 500;
        DimSchedule.Target t = schedule.tick(now, prefs);
        if (t != null) {
            if (t.red != red || t.bright != bright || t.temp != temp || t.off != off) {
                setValues(t.red, t.bright, t.temp, t.off);
                render();
            }
            if (t.ramping) delay = 15000;
        }
        main.postDelayed(this, delay);
    }

    static void holdManual(SharedPreferences prefs) {
        DimSchedule.holdManual(prefs);
    }

    /** Foreground notification; NotificationChannel & co. are API 26, reached by reflection (API 23 stubs). */
    private Notification buildNotification() {
        try {
            Class<?> channelClass = Class.forName("android.app.NotificationChannel");
            Object channel = channelClass.getConstructor(String.class, CharSequence.class, int.class)
                    .newInstance(CHANNEL, "RAY", 1 /* IMPORTANCE_MIN */);
            NotificationManager nm = getSystemService(NotificationManager.class);
            NotificationManager.class.getMethod("createNotificationChannel", channelClass).invoke(nm, channel);
            Notification.Builder b = Notification.Builder.class
                    .getConstructor(Context.class, String.class).newInstance(this, CHANNEL);
            String text = off ? "off" : "filter " + red + "%, brightness " + bright + "%, " + temp + " K";
            if (remote) text += " · phone remote on";
            if (schedule.on) text += " · schedule on";
            return b.setSmallIcon(Icon.createWithResource("android", android.R.drawable.ic_menu_view))
                    .setContentTitle("RAY")
                    .setContentText(text)
                    .build();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        try {
            unregisterReceiver(peerWatch);
        } catch (RuntimeException ignored) {
        }
        RayVpn.stop();
        main.removeCallbacks(this);
        overlay.remove();
        if (server != null) {
            server.shutdown();
            RayPointerUdp.stop();
            server = null;
        }
        if (advertiser != null) advertiser.stop();
        if (osd != null) osd.hide();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter pw, String[] args) {
        if (args.length > 0 && args[0].equals("debug")) { pw.println(RayDebug.dump(this)); return; }
        pw.println("red=" + red + " bright=" + bright + " temp=" + temp + " visible=" + overlay.visible()
                + " off=" + off + " mode=" + (DimAccessibilityService.instance != null ? "accessibility" : "overlay")
                + " clamped=" + overlay.clamped + " blocked=" + overlay.blocked + " remote=" + (server != null) + " schedule=" + schedule.on);
    }

    static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
