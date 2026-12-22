package dev.raylauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.webkit.ValueCallback;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.regex.Pattern;

import static dev.raylauncher.MainActivity.t;

/**
 * Phone remote, hosted in the app WebView. One screen decides what is shown: the RAY page of the chosen TV when it
 * answers, otherwise the RAY connect screen (assets/ray.html on this phone, #local mode) where TVs are chosen and
 * paired.
 */
public class PhoneActivity extends Activity implements DialogInterface.OnClickListener {
    static final String UA_SUFFIX = " RayApp/1";
    static final String LAST_DEVICE = "ray_phone_device";
    private static final int SCAN = 1;
    private static final String LOOPBACK = "http://127.0.0.1:" + RemoteServer.PORT;
    private static final int RAY_BG = Color.rgb(2, 6, 13);
    private static final int RAY_TEXT = Color.rgb(231, 245, 250);
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9.\\-]{1,253}");
    private static final Pattern KEY = Pattern.compile("[0-9a-f]{1,128}");

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WebView web;
    private AppWebClient client;
    private Discovery discovery;
    private PhoneAirMouse mouse;
    private SeekBar sensitivityInput;
    /** The user left the TV: connect screen. false: the saved TV, if it answers. */
    private boolean localPage;
    private boolean started;
    /** The TV page is loaded (not the connect screen). */
    private boolean onTv;
    private boolean failed;
    /** Extra for the next connect screen: "&rejected=id". */
    private String notice = "";
    private volatile int gen; // a newer open() drops the probe of an older one
    private volatile boolean resumed;
    private boolean rayPage;
    /** The page says it is signed in to the TV. */
    private boolean online;
    private boolean volumeOurs;
    private long volumeAt;
    private static final int VOLUME_REPEAT_MS = 120; // every step is answered with a whole snapshot
    private final Runnable reopen = new Runnable() {
        @Override public void run() {
            open();
        }
    };

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        return volumeKey(event) || super.dispatchKeyEvent(event);
    }

    /** Pointer on: volume down selects, volume up recentres. Pointer off: the volume of the connected TV, else the phone's. */
    private boolean volumeKey(KeyEvent event) {
        boolean up = event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP;
        if (!up && event.getKeyCode() != KeyEvent.KEYCODE_VOLUME_DOWN) return false;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN, first = down && event.getRepeatCount() == 0;
        if (first) volumeOurs = resumed && rayPage && (mouse.enabled || online); // repeats and release follow the press
        if (!volumeOurs) return false;
        if (!down) mouse.press(false);
        else if (mouse.enabled) {
            if (!first) return true;
            RayDebug.log(up ? "volume key: recenter" : "volume key: select");
            mouse.press(true);
            web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (up) recenter();
            else web.evaluateJavascript("window.RayNativeSelect&&window.RayNativeSelect()", null);
        } else if (first || event.getEventTime() - volumeAt >= VOLUME_REPEAT_MS) {
            volumeAt = event.getEventTime();
            web.evaluateJavascript("window.RayNativeVolume&&window.RayNativeVolume(" + (up ? 1 : -1) + ")", null);
        }
        return true;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        RayDebug.init(this);
        current = this;
        I18n.init(this);
        if (Compat.isTv(this)) {
            startActivity(new Intent(this, RayLauncherActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            finish();
            return;
        }
        prefs = getSharedPreferences(DimService.PREFS, MODE_PRIVATE);
        getWindow().setStatusBarColor(RAY_BG);
        getWindow().setNavigationBarColor(RAY_BG);
        buildWebView();
        createDiscovery();
        mouse = new PhoneAirMouse(this, prefs, main, web);
        // recreated (dark mode, process killed) or opened from the recents: the old link must not run again
        if (savedInstanceState == null && (getIntent().getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) handleIntent(getIntent());
    }

    private void buildWebView() {
        FrameLayout body = new FrameLayout(this);
        body.setBackgroundColor(RAY_BG);
        web = new WebView(this);
        web.setBackgroundColor(RAY_BG);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setUserAgentString(settings.getUserAgentString() + UA_SUFFIX);
        client = new AppWebClient(this);
        web.setWebViewClient(client);
        web.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                int action = e.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) mouse.press(true);
                else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mouse.press(false);
                return false;
            }
        });
        body.addView(web, new FrameLayout.LayoutParams(-1, -1));
        Compat.padForSystemBars(body);
        setContentView(body);
    }

    private void createDiscovery() {
        // a saved TV seen at a new address: the open page follows it
        discovery = new Discovery(this, prefs, new Runnable() {
            @Override public void run() {
                main.post(new Runnable() {
                    @Override public void run() {
                        if (started && !localPage) open();
                    }
                });
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web == null) { finish(); return; }
        resumed = true;
        Compat.startForegroundService(this, new Intent(this, DimService.class).putExtra("local", true));
        if (!started) {
            started = true;
            open();
        }
        web.onResume();
        discovery.start();
        startMotion();
        syncMotionState();
    }

    @Override
    protected void onPause() {
        if (web == null) { super.onPause(); return; }
        resumed = false;
        stopMotion();
        mouse.enabled = false; // the page is told too: page and field stay in step
        syncMotionState();
        web.onPause();
        main.removeCallbacks(reopen);
        discovery.stop();
        Compat.startForegroundService(this, new Intent(this, DimService.class).putExtra("local", false));
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    /** From a TV back to the connect screen (its own steps first), then out. */
    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.RayBack&&window.RayBack()", new ValueCallback<String>() {
            @Override public void onReceiveValue(String consumed) {
                if ("true".equals(consumed)) return;
                PhoneActivity.super.onBackPressed();
            }
        });
    }

    private static boolean reach(String host, int port, int timeout) {
        java.net.Socket s = new java.net.Socket();
        try {
            s.connect(new java.net.InetSocketAddress(host, port), timeout);
            return true;
        } catch (java.io.IOException e) {
            return false;
        } finally {
            try { s.close(); } catch (java.io.IOException ignored) { }
        }
    }

    /**
     * The one place that loads a page: probes the chosen TV (1.2 s) off the main thread, then shows its remote, or the
     * connect screen (after the loopback server, started by DimService, accepts) with that TV listed as not reachable.
     */
    private void open() {
        final int g = ++gen;
        main.removeCallbacks(reopen);
        web.setVisibility(View.INVISIBLE);
        final JSONObject device = selectedDevice();
        new Thread(new Runnable() {
            @Override public void run() {
                boolean ok = false, refused = false;
                if (device != null && reach(device.optString("host"), device.optInt("port"), 1200)) {
                    try {
                        ok = AppApi.mayGetKey(prefs, device);
                        refused = !ok; // the page would hand our key to that device
                    } catch (java.io.IOException notAnswering) {
                    }
                }
                final boolean up = ok, otherKey = refused;
                for (int i = 0; !up && i < 25 && g == gen && !reach("127.0.0.1", RemoteServer.PORT, 200); i++) {
                    try { Thread.sleep(200); } catch (InterruptedException x) { return; }
                    // a quick pause and resume can lose the service's start: ask again once
                    if (i == 4 && resumed) Compat.startForegroundService(PhoneActivity.this, new Intent(PhoneActivity.this, DimService.class).putExtra("local", true));
                }
                main.post(new Runnable() {
                    @Override public void run() {
                        if (g != gen || isDestroyed()) return;
                        if (otherKey) notice = "&rejected=" + Uri.encode(id(device));
                        show(device, up);
                    }
                });
            }
        }).start();
    }

    private void show(JSONObject device, boolean up) {
        failed = false;
        stopMotion();
        mouse.enabled = false;
        mouse.recalibrate();
        onTv = up;
        rayPage = online = false;
        if (!up && sharedUrl != null) { // TV off: the link is dropped, it must not open later
            sharedUrl = null;
            android.widget.Toast.makeText(this, t("The TV can't be reached", "La TV non è raggiungibile"), android.widget.Toast.LENGTH_LONG).show();
        }
        if (up) {
            client.origin = "http://" + device.optString("host") + ":" + device.optInt("port");
            web.loadUrl(target(device));
            return;
        }
        client.origin = LOOPBACK;
        String key = DimService.pairingKey(prefs);
        String extra = !notice.isEmpty() ? notice : device != null ? "&down=" + Uri.encode(id(device)) : "";
        notice = "";
        web.loadUrl(LOOPBACK + "/ray#local=" + key + extra);
    }

    private JSONObject selectedDevice() {
        if (localPage) return null;
        JSONObject device = Devices.byId(prefs, prefs.getString(LAST_DEVICE, ""));
        if (device == null) {
            JSONArray all = Devices.load(prefs);
            for (int i = 0; i < all.length(); i++) {
                JSONObject candidate = all.optJSONObject(i);
                if (candidate != null && target(candidate) != null) {
                    prefs.edit().putString(LAST_DEVICE, id(candidate)).apply();
                    return candidate;
                }
            }
        }
        return device != null && target(device) != null ? device : null;
    }

    private static String id(JSONObject device) {
        return device.optString("host") + ":" + device.optInt("port");
    }

    private static String target(JSONObject device) {
        String host = device.optString("host", "");
        String key = device.optString("key", "");
        int port = device.optInt("port", -1);
        if (!HOST.matcher(host).matches() || !KEY.matcher(key).matches() || port < 1 || port > 65535) return null;
        return "http://" + host + ":" + port + "/ray#k=" + key;
    }

    private void showConnect() {
        localPage = true;
        open();
    }

    /** Makes a saved TV the chosen one and loads it; asks it for its name and network id when they are not known yet. */
    private void openDevice(String id) {
        JSONObject device = Devices.byId(prefs, id);
        if (device == null || target(device) == null) return;
        prefs.edit().putString(LAST_DEVICE, id).apply();
        localPage = false;
        if (device.optString("did").isEmpty() || device.optString("name").equals(device.optString("host")))
            new Thread(new InfoFetch(this, main, device.optString("host"), device.optInt("port"), device.optString("key"))).start();
        if (started) open();
    }

    /** The TV refused this phone's key: connect screen with that TV marked, to pair it again with the code. */
    void keyRejected() {
        if (!onTv) return;
        onTv = false; // the TV page keeps reporting until it is replaced
        notice = "&rejected=" + Uri.encode(prefs.getString(LAST_DEVICE, ""));
        showConnect();
    }

    /** Main frame failed to load: the TV went away after the probe (connect screen), or the loopback server is not up yet. */
    void loadFailed() {
        failed = true;
        if (onTv) show(selectedDevice(), false);
        else main.postDelayed(reopen, 2000);
    }

    private void sendShared() {
        web.evaluateJavascript("!!window.RayShare&&(window.RayShare(" + JSONObject.quote(sharedUrl) + "),true)", new ValueCallback<String>() {
            @Override public void onReceiveValue(String taken) {
                if (!"true".equals(taken)) appAction("share/refused"); // an older RAY on the TV
            }
        });
        sharedUrl = null;
    }

    void pageDone(String url) {
        rayPage = isRayPageUrl(url);
        if (rayPage && sharedUrl != null) {
            sendShared();
        }
        if (!failed && url != null && url.startsWith(client.origin)) web.setVisibility(View.VISIBLE);
        if (!rayPage) stopMotion();
        startMotion();
        syncMotionState();
    }

    void pageStarted() {
        failed = false;
        rayPage = online = false;
        stopMotion();
    }

    boolean isRayPageUrl(String url) {
        if (!onTv || url == null) return false;
        Uri page = Uri.parse(url);
        Uri origin = Uri.parse(client.origin);
        return origin.getScheme().equals(page.getScheme()) && origin.getHost().equals(page.getHost())
                && origin.getPort() == page.getPort() && "/ray".equals(page.getPath());
    }

    void appAction(String what) {
        try {
            if ("settings/motion".equals(what)) showSensitivity();
            else if (what.startsWith("settings/motion/")) setSensitivity(Integer.parseInt(what.substring(16)));
            else if ("devices/select".equals(what)) showConnect();
            else if (what.startsWith("open/")) openDevice(Uri.decode(what.substring(5)));
            else if ("rejected".equals(what)) keyRejected();
            else if ("scan".equals(what)) scan();
            else if (what.startsWith("share/"))
                android.widget.Toast.makeText(this, "ok".equals(what.substring(6)) ? t("Sent to the TV", "Inviato alla TV")
                        : "down".equals(what.substring(6)) ? t("The TV can't be reached", "La TV non è raggiungibile")
                        : t("The TV could not open it", "La TV non riesce ad aprirlo"), android.widget.Toast.LENGTH_SHORT).show();
            else if ("overlay".equals(what)) startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            else if ("accessibility".equals(what)) {
                Compat.enableOrOpenAccessibility(this);
                web.evaluateJavascript("setTimeout(function(){document.dispatchEvent(new Event('visibilitychange'))},1500)", null);
            } else if ("motion/start".equals(what)) {
                setMotionEnabled(true);
            } else if ("motion/stop".equals(what)) {
                setMotionEnabled(false);
            } else if ("motion/recenter".equals(what)) {
                recenter();
            } else if ("motion/online".equals(what)) online = true;
            else if ("motion/offline".equals(what)) online = false;
        } catch (RuntimeException failed) { RayDebug.log("app action " + what + ": " + failed); }
    }

    private void scan() {
        Intent scan = new Intent("com.google.zxing.client.android.SCAN").putExtra("SCAN_MODE", "QR_CODE_MODE");
        if (scan.resolveActivity(getPackageManager()) != null) {
            startActivityForResult(scan, SCAN);
            return;
        }
        try { startActivity(new Intent("android.media.action.STILL_IMAGE_CAMERA")); }
        catch (RuntimeException e) {
            android.widget.Toast.makeText(this, t("No camera app found", "Nessuna app fotocamera"), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != SCAN || resultCode != RESULT_OK || data == null) return;
        String text = data.getStringExtra("SCAN_RESULT");
        String id = text == null ? null : Devices.addLink(prefs, Uri.parse(text.trim()));
        if (id == null) {
            android.widget.Toast.makeText(this, t("Not a RAY link", "Non è un link RAY"), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        openDevice(id);
    }

    /** Link waiting for the TV page to load; the page sends it (url.open) once it is signed in. */
    private String sharedUrl;
    private static final Pattern LINK = Pattern.compile("https?://[^\\s<>\"]+");

    /** ACTION_SEND text/plain: the first http(s) link in the text goes to the chosen TV; no TV saved: a toast and nothing else. */
    private void share(Intent intent) {
        setIntent(new Intent());
        String text = intent.getStringExtra(Intent.EXTRA_TEXT);
        java.util.regex.Matcher link = LINK.matcher(text == null ? "" : text);
        if (!link.find()) {
            android.widget.Toast.makeText(this, t("No link to send", "Nessun link da inviare"), android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        JSONArray all = Devices.load(prefs);
        boolean any = false;
        for (int i = 0; i < all.length(); i++) any |= all.optJSONObject(i) != null && target(all.optJSONObject(i)) != null;
        if (!any) {
            android.widget.Toast.makeText(this, t("Add a TV in RAY first", "Aggiungi prima una TV in RAY"), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        sharedUrl = link.group();
        if (rayPage && !localPage) {
            sendShared();
        } else {
            localPage = false;
            if (started) open();
        }
    }

    private void handleIntent(Intent intent) {
        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction()) && "text/plain".equals(intent.getType())) {
            share(intent);
            return;
        }
        final Uri uri = intent == null ? null : intent.getData();
        if (uri == null) return;
        setIntent(new Intent());
        String host = !uri.isHierarchical() ? null : "raylauncher".equals(uri.getScheme()) ? uri.getQueryParameter("host") : uri.getHost();
        if (host == null || !HOST.matcher(host).matches()) return;
        // any web page can open these links: ask before a TV is added or its key replaced
        new AlertDialog.Builder(this).setTitle(t("Add this TV?", "Aggiungere questa TV?"))
                .setMessage(host + "\n" + t("Only continue if you scanned the code on your TV.", "Continua solo se hai inquadrato il codice sulla tua TV."))
                .setNegativeButton(t("Cancel", "Annulla"), null)
                .setPositiveButton(t("Add", "Aggiungi"), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        String id = Devices.addLink(prefs, uri);
                        if (id != null) openDevice(id);
                    }
                }).show();
    }

    void deviceNamed(String host, int port, String name, String did) {
        JSONObject device = Devices.byId(prefs, host + ":" + port);
        if (device == null) return;
        if (did.matches("[0-9a-f]{1,32}")) Devices.setField(prefs, host, port, "did", did);
        if (device.optString("name").equals(host)) Devices.rename(prefs, host, port, Devices.cleanName(name));
    }

    @Override
    public void onClick(DialogInterface dialog, int which) {
        if (which != DialogInterface.BUTTON_NEGATIVE && sensitivityInput != null) setSensitivity(sensitivityInput.getProgress());
        sensitivityInput = null;
    }

    private static final int MIN_SENSITIVITY = 25; // below, the pointer looks stuck

    private void setSensitivity(int percent) {
        mouse.sens = Math.max(MIN_SENSITIVITY, Math.min(400, percent));
        prefs.edit().putInt("ray_motion_sensitivity", mouse.sens).apply();
    }

    /** Only for the page of a TV with an older RAY: a newer one has the slider itself. */
    private void showSensitivity() {
        sensitivityInput = new SeekBar(this);
        sensitivityInput.setMin(MIN_SENSITIVITY);
        sensitivityInput.setMax(400);
        sensitivityInput.setProgress(prefs.getInt("ray_motion_sensitivity", 100));
        LinearLayout settings = new LinearLayout(this);
        settings.setOrientation(LinearLayout.VERTICAL);
        settings.setPadding(dp(16), 0, dp(16), 0);
        settings.addView(sensitivityInput);
        TextView volumeHelp = new TextView(this);
        volumeHelp.setText(t("Volume −: select · Volume +: recenter", "Volume −: seleziona · Volume +: ricentra"));
        volumeHelp.setTextColor(RAY_TEXT);
        settings.addView(volumeHelp);
        new AlertDialog.Builder(this).setTitle(t("Motion sensitivity", "Sensibilità movimento"))
                .setView(settings).setNegativeButton(t("Cancel", "Annulla"), this)
                .setPositiveButton(t("Done", "Fatto"), this)
                .setOnKeyListener(new DialogInterface.OnKeyListener() {
                    @Override public boolean onKey(DialogInterface d, int code, KeyEvent event) { return volumeKey(event); }
                }).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void setMotionEnabled(boolean enabled) {
        mouse.enabled = enabled;
        if (mouse.enabled) startMotion(); else stopMotion();
        syncMotionState();
    }

    private void syncMotionState() {
        if (rayPage) {
            boolean available = mouse.available();
            web.evaluateJavascript("window.RayNativeMotionEnabled&&window.RayNativeMotionEnabled(" + mouse.enabled
                    + "," + available + "," + Math.max(MIN_SENSITIVITY, prefs.getInt("ray_motion_sensitivity", 100)) + ")", null);
        }
    }

    /** Pointer back to the centre of the TV (absolute, over the WebSocket) and the integrator restarted. */
    private void recenter() {
        mouse.recalibrate();
        web.evaluateJavascript("window.RayNativeRecenter&&window.RayNativeRecenter()", null);
    }

    private void startMotion() {
        if (!resumed || !rayPage || !mouse.canStart()) return;
        mouse.start(selectedDevice());
        if (!mouse.running()) mouse.enabled = false; // the sensor refused: the page must not say "on"
    }

    private void stopMotion() {
        mouse.stop();
    }

    private static volatile PhoneActivity current;

    /** This phone as it is now, for the debug channel: page, motion, where "up" is and how far the pointer was sent. */
    static org.json.JSONObject debugPhone() throws org.json.JSONException {
        PhoneActivity a = current;
        if (a == null) return new org.json.JSONObject().put("active", false);
        org.json.JSONObject out = new org.json.JSONObject().put("active", a.resumed).put("rayPage", a.rayPage)
                .put("localPage", a.localPage);
        a.mouse.debug(out);
        return out.put("savedDevices", Devices.load(a.prefs).length());
    }
}
