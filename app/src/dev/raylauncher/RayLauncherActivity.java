package dev.raylauncher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.widget.HorizontalScrollView;
import android.util.DisplayMetrics;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.app.AlertDialog;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RayLauncherActivity extends Activity implements View.OnClickListener, View.OnFocusChangeListener, Runnable {
    private static final int REQUEST_WATCH_HISTORY_PERMISSION = 203;
    private static final String READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS";
    private int BG;
    int TEXT;
    int MUTED;
    static volatile RayLauncherActivity active;

    final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService watchHistoryWorker = Executors.newSingleThreadExecutor();
    final AppCatalog catalog = new AppCatalog(this);
    private final ArrayList<View> appViews = new ArrayList<>();
    SharedPreferences prefs;
    RaySkin skin;
    private AppArt art;
    View focusedApp;
    private final FocusRoutes routes = new FocusRoutes();
    private Object heroItem;
    private long lastMinute = -1;
    private FrameLayout root;
    private FrameLayout cardLayer;
    /** One dp of the 1280x720 reference, in pixels. */
    float unit = 1;
    private RayStockHero stockHero;
    private TextView clock, dateView, vpnBadge, weatherView;
    private final ExecutorService weatherWorker = Executors.newSingleThreadExecutor();
    final Runnable weatherUpdate = new Runnable() { @Override public void run() { updateWeather(); } };
    /** Every 30 min (and on resume): fetch off the UI thread, then repaint. RayWeather.refresh skips a fresh cache. */
    private final Runnable weatherTick = new Runnable() {
        @Override public void run() {
            try { weatherWorker.execute(new Runnable() { @Override public void run() { RayWeather.refresh(RayLauncherActivity.this); main.post(weatherUpdate); } }); }
            catch (RuntimeException destroyed) { return; }
            main.postDelayed(this, 30 * 60 * 1000L);
        }
    };
    private boolean homeFocused;
    private long wpStamp = -1;
    private int wpGeneration;
    private final ExecutorService wallpaperWorker = Executors.newSingleThreadExecutor();
    private LinearLayout connectPanel;
    private RayBackdrop backdrop;
    private RaySynthScene scene;
    AlertDialog showingDialog;
    final HomeDialogs dialogs = new HomeDialogs(this);
    private final PairingDialog pairing = new PairingDialog(this);
    private boolean dayMode;
    RayGlobalControl.Pointer pointer;
    private String category = "home";
    private String appSearch = "";
    /** The part of the drawer on screen: "all" or one of AppCatalog.sections. */
    private String section = "all";
    private final ArrayList<TextView> sectionTabs = new ArrayList<>();
    private GridScroller grid;
    /** The home card the drawer was opened from: Back returns to it. */
    private Object drawerFrom;
    private int searchHits;
    private boolean receiverRegistered;
    private List<RayWatchHistory.Entry> watchHistory = Collections.emptyList();
    private int watchHistoryRequest;
    private final PackageChanges packageChanges = new PackageChanges(this);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        I18n.init(this);
        RayDebug.init(this);
        getPackageManager().setComponentEnabledSetting(
                new android.content.ComponentName(getPackageName(), getPackageName() + ".RayHome"),
                Compat.isTv(this) ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
        if (!Compat.isTv(this)) {
            startActivity(new Intent(this, PhoneActivity.class));
            finish();
            return;
        }
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        prefs = getSharedPreferences(DimService.PREFS, MODE_PRIVATE);
        dayMode = RayDayNight.isDay(this);
        setPalette(dayMode);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        build();
    }

    @Override
    protected void onResume() {
        super.onResume();
        DimService.pairListener = pairing.pairWindow;
        if (scene != null) scene.onResume();
        if ((scene != null) != (skin != null && skin.scene != null && RayGraphics.animated(this) && RaySynthScene.supported(this))) { recreate(); return; } // changed in Settings, or found too slow
        active = this;
        if (skin != null && (!current(this).equals(skin.id) || RayDayNight.isDay(this) != dayMode)) { recreate(); return; } // changed in the settings screen
        if (wpStamp != RayWallpaper.stamp(this)) applyWallpaper();
        catalog.refresh();
        run();
        root.post(afterFirstFrame);
        if (getIntent().getBooleanExtra("manage", false)) { // asked by the settings screen
            getIntent().removeExtra("manage");
            openDrawer(null);
            android.widget.Toast.makeText(this, copy("Hold OK on an app to move, hide or uninstall it", "Tieni premuto OK su un'app per spostarla, nasconderla o disinstallarla"), android.widget.Toast.LENGTH_LONG).show();
        }
        if (getIntent().getBooleanExtra("pair", false)) { // asked by the settings screen
            String hint = getIntent().getStringExtra("pairHint");
            getIntent().removeExtra("pair");
            getIntent().removeExtra("pairHint");
            pairing.show(hint);
        }
    }

    /** The home as it is now, for the debug channel. Null when it is not in front. */
    static JSONObject debugHome() throws org.json.JSONException {
        RayLauncherActivity a = active;
        if (a == null) return new JSONObject().put("active", false);
        JSONArray row = a.debugRow();
        View f = a.getCurrentFocus();
        if (a.category.equals("search")) row.put("searched:" + (a.appSearch.isEmpty() ? "no" : "yes"));
        Object focus = f == null ? null : f.getTag();
        JSONArray labels = a.debugLabels();
        return new JSONObject().put("labels", labels).put("active", true).put("skin", a.skin.id).put("layout", a.skin.layout).put("day", a.dayMode)
                .put("category", a.category).put("apps", a.catalog.apps.size()).put("watch", a.watchHistory.size()).put("row", row)
                .put("focus", focus == null ? "none" : focus instanceof RayWatchHistory.Entry ? "watch:" + ((RayWatchHistory.Entry) focus).title : String.valueOf(focus))
                .put("focusIndex", a.appViews.indexOf(f)).put("stage", a.heroItem == null ? "none" : a.heroItem instanceof AppEntry ? ((AppEntry) a.heroItem).name : String.valueOf(a.heroItem))
                .put("dialog", a.showingDialog != null && a.showingDialog.isShowing())
                .put("pairOpen", a.pairing.isOpen()).put("scene", a.scene != null).put("connectVisible", a.connectPanel != null && a.connectPanel.getVisibility() == View.VISIBLE);
    }

    private JSONArray debugRow() {
        JSONArray row = new JSONArray();
        for (View v : appViews) {
            Object tag = v.getTag();
            row.put(tag instanceof RayWatchHistory.Entry ? "watch:" + ((RayWatchHistory.Entry) tag).title + " (" + ((RayWatchHistory.Entry) tag).packageName + ")" : String.valueOf(tag));
        }
        return row;
    }

    /** Texts and the phone pill, in pixels of a 1080p screen. */
    private JSONArray debugLabels() {
        JSONArray labels = new JSONArray();
        float k = 1920f / Math.max(1, root.getWidth());
        ArrayList<View> shown = new ArrayList<>();
        for (int i = 0; i < root.getChildCount(); i++) shown.add(root.getChildAt(i));
        for (int i = 0; cardLayer != null && i < cardLayer.getChildCount(); i++) shown.add(cardLayer.getChildAt(i));
        for (View v : shown) {
            if (v.getVisibility() != View.VISIBLE || v.getWidth() == 0 || !(v instanceof TextView && ((TextView) v).getText().length() > 0 || v == connectPanel)) continue;
            int[] at = new int[2];
            v.getLocationInWindow(at);
            labels.put(new JSONArray().put(Math.round(at[0] * k)).put(Math.round(at[1] * k)).put(Math.round((at[0] + v.getWidth()) * k)).put(Math.round((at[1] + v.getHeight()) * k)));
        }
        return labels;
    }

    /** Nothing here shows on the first picture of the home: it waits for it, the start is what people feel. */
    private final Runnable afterFirstFrame = new Runnable() {
        @Override public void run() {
            if (active != RayLauncherActivity.this) return;
            // Android switches accessibility off at every update of the app: with Full access on, RAY puts it back by itself
            if (DimAccessibilityService.instance == null && RayAdb.enabled(RayLauncherActivity.this)) Compat.enableAccessibility(RayLauncherActivity.this);
            try { Compat.startForegroundService(RayLauncherActivity.this, new Intent(RayLauncherActivity.this, DimService.class).putExtra("remote", true)); }
            catch (RuntimeException ignored) { }
            registerPackageChanges();
            updateWeather();
            main.removeCallbacks(weatherTick);
            weatherTick.run();
            boolean asking = requestWatchHistoryPermission();
            if (RayAmbient.enabled(RayLauncherActivity.this)) RayAmbient.start(RayLauncherActivity.this);
            if (!asking && showingDialog == null) Updater.check(RayLauncherActivity.this);
            RayDebug.attach(RayLauncherActivity.this, root);
            RaySocket.stateChanged();
        }
    };

    /** The animated background gave up on this device: rebuild the home without it. Any thread. */
    static void graphicsChanged() {
        final RayLauncherActivity a = active;
        if (a != null) a.main.post(new Runnable() { @Override public void run() { if (!a.isFinishing() && !a.isDestroyed()) a.recreate(); } });
    }

    /** The debug pref changed (RayDebug.set): show or hide the panel now. */
    static void debugChanged() {
        RayLauncherActivity a = active;
        if (a != null && a.root != null) RayDebug.attach(a, a.root);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        requestHome();
        catalog.refresh();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_WATCH_HISTORY_PERMISSION && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) catalog.refresh();
    }

    /** True when the system question is now on screen. */
    private boolean requestWatchHistoryPermission() {
        if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED
                || prefs.getBoolean("ray_watch_history_permission_asked", false)) return false;
        prefs.edit().putBoolean("ray_watch_history_permission_asked", true).apply();
        requestPermissions(new String[]{READ_TV_LISTINGS}, REQUEST_WATCH_HISTORY_PERMISSION);
        return true;
    }

    /** Saves the background music choice and applies it now (it only plays while the home is in front). */
    static void setMusic(Context context, boolean on) {
        RayAmbient.set(context, on);
        if (on && active != null) RayAmbient.start(context); else if (!on) RayAmbient.stop();
        RaySocket.stateChanged();
    }

    @Override
    protected void onPause() {
        DimService.pairListener = null;
        if (scene != null) scene.onPause();
        pairing.dismiss();
        if (active == this) active = null;
        if (root != null) root.removeCallbacks(afterFirstFrame);
        RayAmbient.stop();
        RayDebug.detach();
        main.removeCallbacks(this);
        main.removeCallbacks(weatherTick);
        catalog.cancel();
        unregisterPackageChanges();
        RaySocket.stateChanged();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (showingDialog != null) showingDialog.dismiss();
        if (backdrop != null) backdrop.release();
        watchHistoryRequest++;
        catalog.cancel();
        main.removeCallbacksAndMessages(null);
        watchHistoryWorker.shutdownNow();
        catalog.shutdown();
        wallpaperWorker.shutdownNow();
        weatherWorker.shutdownNow();
        wpGeneration++;
        super.onDestroy();
    }

    private void build() {
        DisplayMetrics metrics = getResources().getDisplayMetrics();
        int width = metrics.widthPixels, height = metrics.heightPixels;
        RaySkin base = RaySkin.get(this, prefs.getString("ray_skin", RaySkin.DEFAULT)); // unknown or removed ("classic", "chiaro"): the default
        if (base == null) base = RaySkin.get(this, RaySkin.DEFAULT);
        skin = base.forMode(dayMode); // its day or night variant (day/night follows ray_daynight)
        art = new AppArt(skin);
        root = new FrameLayout(this);
        backdrop = new RayBackdrop(this);
        root.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        scene = null;
        if (skin.scene != null && RayGraphics.animated(this) && RaySynthScene.supported(this)) {
            scene = new RaySynthScene(this, dayMode); // sunset colours by day, neon by night
            root.addView(scene, new FrameLayout.LayoutParams(-1, -1));
        }
        unit = height / 720f;
        buildHome(width, height);
    }

    private void addAt(FrameLayout parent, View view, int width, int height, float[] r) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(Math.round(width * r[2]), Math.round(height * r[3]), Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = Math.round(width * r[0]);
        lp.topMargin = Math.round(height * r[1]);
        parent.addView(view, lp);
        if (view.isFocusable()) routes.spot(view, r);
    }

    void loadWatchHistory() {
        final int request = ++watchHistoryRequest;
        watchHistoryWorker.execute(new Runnable() {
            @Override public void run() {
                final List<RayWatchHistory.Entry> history = RayDemo.on(RayLauncherActivity.this) ? RayDemo.watch() : RayWatchHistory.load(RayLauncherActivity.this);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (request != watchHistoryRequest || active != RayLauncherActivity.this || isFinishing()) return;
                        watchHistory = history;
                        if (category.equals("home")) updateRows();
                    }
                });
            }
        });
    }

    private Object tileItem(View tile) {
        Object tag = tile.getTag();
        return tag instanceof String && ((String) tag).startsWith("ph:") ? tag : tag instanceof String ? catalog.find((String) tag) : tag;
    }

    private static String remaining(int minutes) {
        String left = I18n.t(" left", " rimanenti");
        return (minutes >= 60 ? (minutes / 60) + "h " + String.format(Locale.ROOT, "%02d", minutes % 60) + "min" : minutes + "min") + left;
    }

    /** What the stage shows for the focused card. */
    private void updateStage(Object item, boolean force) {
        if (!force && item == heroItem && item != null) return;
        heroItem = item;
        if (!category.equals("home")) {
            showGridStage(item);
        } else if (item instanceof RayWatchHistory.Entry) {
            RayWatchHistory.Entry e = (RayWatchHistory.Entry) item;
            AppEntry owner = catalog.find(e.packageName);
            String left = e.minutesLeft > 0 ? remaining(e.minutesLeft) : "";
            String meta = (owner == null ? "" : owner.name + ", ") + (left.isEmpty() ? "" : left + ", ") + copy("press OK to continue", "premi OK per continuare");
            stockHero.show(e.artwork, e.title, meta, e.progress, 0);
        } else if (item instanceof AppEntry) {
            AppEntry a = (AppEntry) item;
            stockHero.show(skin.scene != null ? null : art.stageCard(a), a.name, copy("Press OK to open. Hold OK for more", "Premi OK per aprire. Tieni premuto OK per altre opzioni"), -1, skin.scene != null ? 0 : art.tint(a));
        } else if ("ph:apps".equals(item)) {
            stockHero.show(null, copy("All apps", "Tutte le app"), copy("Press OK to see every app", "Premi OK per vederle tutte"), -1, 0);
            int shown = 0;
            for (AppEntry a : catalog.apps) if (catalog.inSection(a, "all")) shown++;
            stockHero.initial(String.valueOf(shown));
        } else stockHero.show(null, "", "", -1, 0);
    }

    private void showGridStage(Object item) {
        boolean inside = item instanceof String && ((String) item).startsWith("ph:find:");
        if (category.equals("search") && searchHits == 0) stockHero.showGrid(String.format(copy("No results for \u201c%s\u201d", "Non trovo \u00ab%s\u00bb"), appSearch),
                inside ? copy("Press OK to search inside this app", "Premi OK per cercare dentro questa app") : copy("Press OK to see all apps", "Premi OK per vedere tutte le app"));
        else if (category.equals("search")) stockHero.showGrid("\u201c" + appSearch + "\u201d", inside ? copy("Press OK to search inside this app", "Premi OK per cercare dentro questa app") : copy("Press OK to open", "Premi OK per aprire"));
        else stockHero.showGrid(copy("All apps", "Tutte le app"), null);
    }

    // ---- the home: layout and look in docs/SKIN_FORMAT.md ----

    /** The four buttons at the top right, in pixels of a 1080p screen (the layout scales them): the disc size is the one number to tune for distance. */
    private static final float ACTION_SIZE = 66, ACTION_X = 1333, ACTION_Y = 72, ACTION_PITCH = 128, ACTION_LABEL = 24, ACTION_LABEL_Y = 151, ACTION_LABEL_BOX = 146;

    /** Text over a wallpaper: a soft shadow, light on light themes. */
    private void shade(TextView t) {
        t.setShadowLayer(6 * unit, 0, 1.5f * unit, skin.light ? 0xE6FFFFFF : 0xE6000000);
    }

    TextView stockText(String text, float dp, Typeface face, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, dp * unit);
        t.setTypeface(face);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private GradientDrawable roundRect(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusDp * unit);
        return g;
    }

    private void tintShadow(View v) {
        if (Build.VERSION.SDK_INT >= 28) { v.setOutlineSpotShadowColor(skin.shadow); v.setOutlineAmbientShadowColor(skin.shadow); }
    }

    private void buildHome(int width, int height) {
        Typeface reg = Fonts.regular(this);
        stockHero = new RayStockHero(this, skin, width, height);
        root.addView(stockHero, new FrameLayout.LayoutParams(-1, -1));
        cardLayer = new FrameLayout(this);
        cardLayer.setClipChildren(false);
        root.addView(cardLayer, new FrameLayout.LayoutParams(-1, -1));
        addClockAndWeather(width, height, reg);
        addActions(width, height);
        addConnectPanel(width, height, reg);

        pointer = new RayGlobalControl.Pointer(this);
        pointer.setVisibility(View.GONE);
        root.addView(pointer, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        selectCategory("home", false);
        if (!appViews.isEmpty()) appViews.get(0).requestFocus();
        applyWallpaper();
    }

    private void addClockAndWeather(int width, int height, Typeface reg) {
        clock = stockText("", 58, skin.cubeA != 0 ? Fonts.chakra(this) : "cinema".equals(skin.layout) ? Fonts.display(this, 400) : Fonts.serif(), skin.textColor);
        shade(clock);
        clock.setLetterSpacing(-.035f);
        addAt(root, clock, width, height, new float[]{.05f, .055f, .24f, .12f});
        dateView = stockText("", 19, reg, skin.mutedColor);
        shade(dateView);
        addAt(root, dateView, width, height, new float[]{.05f, .165f, .3f, .04f});
        weatherView = stockText("", 19, reg, skin.mutedColor);
        shade(weatherView);
        addAt(root, weatherView, width, height, new float[]{.05f, .202f, .3f, .04f});
    }

    private static final String[] ACTIONS = {"search", "pair", "sources", "settings"};

    private void addActions(int width, int height) {
        String[] actions = ACTIONS;
        float[][] actionRects = new float[4][];
        for (int i = 0; i < 4; i++) actionRects[i] = new float[]{(ACTION_X + ACTION_PITCH * i) / 1920f, ACTION_Y / 1080f, ACTION_SIZE / 1920f, ACTION_SIZE / 1080f};
        for (int i = 0; i < actions.length; i++) addActionButton(actions[i], actionRects[i], width, height);
        for (int i = 0; i < actions.length; i++) addActionLabel(actions[i], actionRects[i], width, height);
    }

    private void addActionButton(String tag, float[] rect, int width, int height) {
        StockAction a = new StockAction(this, tag, actionIcon(tag), skin, unit);
        a.setFocusable(true);
        a.setClickable(true);
        a.setTag(tag);
        a.setOnClickListener(this);
        a.setOnFocusChangeListener(this);
        a.setContentDescription("search".equals(tag) ? copy("Search", "Cerca") : "pair".equals(tag) ? copy("Pair a phone", "Collega un telefono") : "sources".equals(tag) ? copy("TV inputs", "Ingressi TV") : copy("Settings", "Impostazioni"));
        tintShadow(a);
        addAt(root, a, width, height, rect);
    }

    private void addActionLabel(String tag, float[] r, int width, int height) {
        TextView word = stockText("search".equals(tag) ? copy("Search", "Cerca") : "pair".equals(tag) ? copy("Phone", "Telefono")
                : "sources".equals(tag) ? copy("Inputs", "Ingressi") : copy("Settings", "Impostazioni"), 13, Fonts.regular(this), skin.textColor);
        word.setGravity(Gravity.CENTER_HORIZONTAL);
        word.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ACTION_LABEL * height / 1080f);
        shade(word);
        addAt(root, word, width, height, new float[]{r[0] + r[2] / 2 - ACTION_LABEL_BOX / 2f / 1920f, ACTION_LABEL_Y / 1080f, ACTION_LABEL_BOX / 1920f, 32 / 1080f});
    }

    /** A pill while a phone is here (a phone is optional), with a VPN badge. */
    private void addConnectPanel(int width, int height, Typeface reg) {
        connectPanel = new LinearLayout(this);
        connectPanel.setGravity(Gravity.TOP | Gravity.END);
        LinearLayout pill = new LinearLayout(this);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(roundRect(skin.panelFill, 20));
        pill.setPadding(Math.round(16 * unit), 0, Math.round(8 * unit), 0);
        View pillDot = new View(this);
        pillDot.setBackground(roundRect(skin.ok, 4));
        pill.addView(pillDot, new LinearLayout.LayoutParams(Math.round(8 * unit), Math.round(8 * unit)));
        TextView pillText = stockText(copy("Phone connected", "Telefono collegato"), 14, reg, skin.textColor);
        LinearLayout.LayoutParams pt = new LinearLayout.LayoutParams(-2, -2);
        pt.leftMargin = Math.round(8 * unit);
        pill.addView(pillText, pt);
        vpnBadge = stockText("VPN", 11, Fonts.bold(this), skin.mutedColor);
        vpnBadge.setBackground(roundRect(skin.panelStrong, 12));
        vpnBadge.setPadding(Math.round(9 * unit), Math.round(4 * unit), Math.round(9 * unit), Math.round(4 * unit));
        LinearLayout.LayoutParams vl = new LinearLayout.LayoutParams(-2, -2);
        vl.leftMargin = Math.round(10 * unit);
        pill.addView(vpnBadge, vl);
        connectPanel.addView(pill, new LinearLayout.LayoutParams(-2, Math.round(40 * unit)));
        addAt(root, connectPanel, width, height, new float[]{.40f, .07f, 1306 / 1920f - .40f, .06f});
        connectPanel.setVisibility(View.GONE);
    }

    /** A phone is optional: the pill (and the VPN badge) shows only while one is connected. */
    private void updateConnectPanel() {
        if (connectPanel == null) return;
        boolean phone = RaySocket.clientCount() > 0;
        connectPanel.setVisibility(phone ? View.VISIBLE : View.GONE);
        if (phone) vpnBadge.setVisibility(RayVpn.state(this).optBoolean("active") ? View.VISIBLE : View.GONE);
    }

    /** Home: one row mixing Watch Next with the apps. Every other category: a whole-screen grid. */
    void updateRows() {
        View oldFocus = getCurrentFocus();
        int oldIndex = appViews.indexOf(oldFocus);
        Object oldTag = oldIndex >= 0 || sectionTabs.contains(oldFocus) ? oldFocus.getTag() : null;
        final int scrolled = grid == null ? 0 : grid.getScrollY();
        for (View tile : appViews) routes.forget(tile);
        for (View tab : sectionTabs) routes.forget(tab);
        appViews.clear();
        sectionTabs.clear();
        grid = null;
        cardLayer.removeAllViews();
        boolean home = category.equals("home");
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels, h = dm.heightPixels, gap = Math.round(.0125f * w), pad = Math.round(.05f * w), padV = Math.round(36 * unit);
        if (home) addHomeRows(gap, pad, padV, w, h);
        else addCategoryGrid(gap, pad, w, h);
        int chrome = home ? View.VISIBLE : View.GONE;
        clock.setVisibility(chrome);
        dateView.setVisibility(chrome);
        weatherView.setVisibility(chrome);
        restoreFocus(oldFocus, oldIndex, oldTag);
        routes.wire();
        wireTabs();
        if (grid != null && scrolled > 0) { // same place after an app was installed, hidden or removed
            final GridScroller shown = grid;
            shown.post(new Runnable() { @Override public void run() {
                shown.scrollTo(0, scrolled);
                View f = getCurrentFocus();
                if (f != null) f.requestRectangleOnScreen(new Rect(0, 0, f.getWidth(), f.getHeight()), true);
            } });
        }
        View focused = getCurrentFocus();
        updateStage(focused != null && appViews.contains(focused) ? tileItem(focused) : appViews.isEmpty() ? null : tileItem(appViews.get(0)), true); // touch mode has no focus: the stage is never empty
    }

    private void addHomeRows(int gap, int pad, int padV, int w, int h) {
        ArrayList<Object> items = new ArrayList<>();
        // what you were watching above, the apps below; with nothing to continue the apps have the screen
        items.addAll(catalog.homeApps());
        ArrayList<Object> watch = new ArrayList<>();
        Set<String> hidden = AppCatalog.hidden(this);
        for (RayWatchHistory.Entry e : watchHistory) if (watch.size() < 10 && !hidden.contains(e.packageName)) watch.add(e);
        boolean two = !watch.isEmpty();
        if (two) addRow(watch, WATCH_TOP, 6, gap, pad, padV, w, h);
        addRow(items, two ? APPS_TOP : ROW_TOP, 6, gap, pad, padV, w, h);
        if (two) rowTitle(copy("Continue watching", "Continua a guardare"), WATCH_TOP, pad, h);
        rowTitle(copy("Your apps", "Le tue app"), two ? APPS_TOP : ROW_TOP, pad, h);
        TextView hint = stockText(copy("Down for all apps", "Gi\u00f9 per tutte le app"), 17, Fonts.regular(this), skin.mutedColor);
        shade(hint);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
        lp.rightMargin = pad;
        lp.topMargin = Math.round((two ? APPS_TOP : ROW_TOP) * h - (skin.cubeCards() ? TITLE_ABOVE + 5 : TITLE_ABOVE) * unit);
        cardLayer.addView(hint, lp);
        stockHero.textBottom(two ? .522f : .69f);
    }

    private void addCategoryGrid(int gap, int pad, int w, int h) {
        ArrayList<Object> items = new ArrayList<>();
        final java.text.Collator order = java.text.Collator.getInstance();
        final boolean search = category.equals("search");
        ArrayList<AppEntry> found = new ArrayList<>();
        for (AppEntry app : catalog.apps) if (categoryMatches(app, category) && !(search && catalog.inSection(app, "hidden"))) found.add(app);
        Collections.sort(found, new java.util.Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                int byRank = search ? Integer.compare(RaySearch.rank(a.name, appSearch), RaySearch.rank(b.name, appSearch)) : 0;
                return byRank != 0 ? byRank : order.compare(a.name, b.name);
            }
        });
        if (search) addSearchItems(found, items);
        else {
            addTabs(pad, w, h);
            for (AppEntry app : found) if (catalog.inSection(app, section)) items.add(app);
        }
        addGrid(items, 6, gap, pad, w, h);
    }

    /** The parts of the drawer, on one line under the heading; none when every app is of the same kind. */
    private void addTabs(int pad, int w, int h) {
        List<String> sections = catalog.sections();
        if (!sections.contains(section)) section = "all";
        if (sections.size() < 2) return;
        int inset = Math.round(16 * unit), x = pad - inset, height = Math.round(38 * unit);
        for (final String id : sections) {
            final TextView tab = stockText(sectionName(id), 19, skin.cubeA != 0 ? Fonts.chakra(this) : Fonts.bold(this), skin.mutedColor);
            tab.setTag("section:" + id);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(inset, 0, inset, 0);
            tab.setFocusable(true);
            tab.setClickable(true);
            tab.setSelected(id.equals(section));
            tab.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showSection(id); } });
            tab.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean focused) {
                    paintTab(tab);
                    if (focused) main.post(new Runnable() { @Override public void run() { if (tab.isFocused()) showSection(id); } });
                }
            });
            paintTab(tab);
            tab.measure(0, 0);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(tab.getMeasuredWidth(), height);
            lp.leftMargin = x;
            lp.topMargin = Math.round(TABS_TOP * h);
            cardLayer.addView(tab, lp);
            routes.spot(tab, new float[]{(float) x / w, TABS_TOP, (float) lp.width / w, (float) height / h});
            sectionTabs.add(tab);
            x += lp.width + Math.round(4 * unit);
        }
    }

    private void paintTab(TextView tab) {
        boolean focused = tab.isFocused();
        tab.setTextColor(focused ? skin.focusInk() : tab.isSelected() ? skin.textColor : skin.mutedColor);
        GradientDrawable fill = roundRect(skin.ring, skin.cardRadius);
        if (skin.cubeA != 0) { fill.setOrientation(GradientDrawable.Orientation.BL_TR); fill.setColors(new int[]{skin.cubeA, skin.cubeB}); }
        tab.setBackground(focused ? fill : tab.isSelected() ? roundRect(skin.panelStrong, skin.cardRadius) : null);
    }

    private String sectionName(String id) {
        return "video".equals(id) ? copy("Video", "Video") : "games".equals(id) ? copy("Games", "Giochi") : "music".equals(id) ? copy("Music", "Musica")
                : "other".equals(id) ? copy("Other", "Altro") : "hidden".equals(id) ? copy("Hidden", "Nascoste") : copy("All", "Tutte");
    }

    private void showSection(String id) {
        if (id.equals(section) || !category.equals("apps")) return;
        section = id;
        grid = null; // another list: from its top
        updateRows();
    }

    /** Up from the grid, or down from the discs, lands on the open section, not on the nearest one: focus alone switches it. */
    private void wireTabs() {
        View open = null;
        for (View tab : sectionTabs) if (tab.isSelected()) open = tab;
        if (open == null) return;
        for (int i = 0; i < appViews.size() && i < 6; i++) appViews.get(i).setNextFocusUpId(open.getId());
        for (String disc : ACTIONS) root.findViewWithTag(disc).setNextFocusDownId(open.getId());
        root.findViewWithTag(ACTIONS[0]).setNextFocusLeftId(open.getId());
        if (appViews.isEmpty()) return;
        for (View tab : sectionTabs) tab.setNextFocusDownId(appViews.get(0).getId());
        // the ends of the first row: a tab is the nearest thing on that side, and focus alone would switch the section
        View first = appViews.get(0), last = appViews.get(Math.min(appViews.size(), 6) - 1);
        first.setNextFocusLeftId(first.getId());
        last.setNextFocusRightId(last.getId());
    }

    void openDrawer(Object from) {
        drawerFrom = from;
        section = "all";
        selectCategory("apps", true);
    }

    private void backHome() {
        Object from = category.equals("apps") ? drawerFrom : null;
        selectCategory("home", true);
        for (View tile : appViews) if (tile.getTag().equals(from)) tile.requestFocus();
    }

    /** The name starts with it, then what you were watching, then word starts and the rest, then the same words inside each app that takes them. */
    private void addSearchItems(List<AppEntry> found, List<Object> items) {
        Set<String> hidden = AppCatalog.hidden(this);
        int i = 0;
        while (i < found.size() && RaySearch.rank(found.get(i).name, appSearch) == 0) items.add(found.get(i++));
        for (RayWatchHistory.Entry e : watchHistory) if (RaySearch.matches(e.title, appSearch) && !hidden.contains(e.packageName)) items.add(e);
        while (i < found.size()) items.add(found.get(i++));
        searchHits = items.size();
        for (AppEntry app : catalog.apps) if (catalog.isSearchable(app.packageName) && !hidden.contains(app.packageName)) items.add("ph:find:" + app.packageName);
        if (searchHits == 0) items.add("ph:apps"); // no result: All apps is a target for OK
    }

    private void restoreFocus(View oldFocus, int oldIndex, Object oldTag) {
        View target = null;
        if (oldTag != null) for (View t : appViews) if (oldTag.equals(t.getTag())) target = t;
        if (oldTag != null) for (View t : sectionTabs) if (oldTag.equals(t.getTag())) target = t;
        if (target == null && oldIndex > 0 && !appViews.isEmpty()) target = appViews.get(Math.min(oldIndex, appViews.size() - 1)); // its app is gone: the one that took its place
        if (target == null && (oldFocus == null || oldIndex >= 0) && !appViews.isEmpty()) target = appViews.get(0);
        if (oldIndex == 0 && category.equals("home") && !appViews.isEmpty()) target = appViews.get(0); // the first card stays the first when Watch Next arrives
        if (!homeFocused && appViews.size() > 1) { target = appViews.get(0); homeFocused = true; } // not the lone All apps of an empty list
        if (target != null) target.requestFocus();
        if (getCurrentFocus() == null && !appViews.isEmpty()) appViews.get(0).requestFocus();
        if (!appViews.isEmpty()) appViews.get(0).setFocusedByDefault(true); // leaving touch mode lands here, not on a disc
    }

    private void addRow(List<Object> list, float topFrac, int per, int gap, int pad, int padV, int w, int h) {
        int cw = Math.round((w - 2f * pad - (per - 1) * gap) / per), ch = Math.round(cw * 9f / 16);
        HorizontalScrollView scroller = newRowScroller(pad, padV);
        LinearLayout row = new LinearLayout(this);
        row.setClipChildren(false);
        scroller.addView(row, new FrameLayout.LayoutParams(-2, -1));
        for (int i = 0; i < list.size(); i++) {
            CardView tile = itemCard(list.get(i), ch, true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cw, ch);
            lp.rightMargin = i < list.size() - 1 ? gap : 0;
            row.addView(tile, lp);
            appViews.add(tile);
            routes.freeHoriz.add(tile);
            if (i < per) routes.spot(tile, new float[]{(pad + i * (float) (cw + gap)) / w, topFrac, (float) cw / w, (float) ch / h});
        }
        keepRowEnds(row);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, ch + 2 * padV);
        lp.topMargin = Math.round(topFrac * h) - padV;
        cardLayer.addView(scroller, lp);
    }

    private HorizontalScrollView newRowScroller(int pad, int padV) {
        HorizontalScrollView scroller = new RowScroller(this);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setClipChildren(false);
        scroller.setClipToPadding(false);
        scroller.setHorizontalFadingEdgeEnabled(true); // never drawn (RowScroller), but its length is the margin a scrolled-to card keeps from the edge
        scroller.setFadingEdgeLength(pad);
        scroller.setPadding(pad, padV, pad, padV);
        return scroller;
    }

    private void keepRowEnds(LinearLayout row) {
        if (row.getChildCount() > 0) { // the ends of a row stay in the row
            View first = row.getChildAt(0), last = row.getChildAt(row.getChildCount() - 1);
            if (first.getId() == View.NO_ID) first.setId(View.generateViewId());
            if (last.getId() == View.NO_ID) last.setId(View.generateViewId());
            first.setNextFocusLeftId(first.getId());
            last.setNextFocusRightId(last.getId());
        }
    }

    private void rowTitle(String text, float top, int pad, int h) {
        TextView title = stockText(text, 18, skin.cubeA != 0 ? Fonts.chakra(this) : Fonts.bold(this), skin.textColor);
        if (skin.cubeA != 0) title.getPaint().setShader(skin.neon(title.getPaint().measureText(text), title.getTextSize()));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2);
        lp.leftMargin = pad;
        lp.topMargin = Math.round(top * h - (skin.cubeCards() ? TITLE_ABOVE + 5 : TITLE_ABOVE) * unit);
        cardLayer.addView(title, lp);
    }

    private static final float ROW_TOP = .76f, WATCH_TOP = .585f, APPS_TOP = .79f, TABS_TOP = .155f, GRID_TOP = .215f, TITLE_ABOVE = 30;

    /** named: the name goes on a card without a banner; in the grid it is written under every card instead. */
    private CardView itemCard(Object item, int ch, boolean named) {
        if (item instanceof String && ((String) item).startsWith("ph:find:")) {
            AppEntry target = catalog.find(((String) item).substring(8));
            return homeCard(item, null, null, art.tint(target), copy("Search in ", "Cerca in ") + target.name, -1, ch, false, named);
        }
        if ("ph:apps".equals(item)) {
            return homeCard("ph:apps", null, null, AppArt.mix(skin.ring, skin.light ? Color.WHITE : Color.BLACK, .68f), copy("All apps", "Tutte le app"), -1, ch, false, named);
        }
        if (item instanceof RayWatchHistory.Entry) {
            RayWatchHistory.Entry e = (RayWatchHistory.Entry) item;
            return homeCard(e, e.artwork, null, 0, e.title, e.progress, ch, true, named);
        }
        final AppEntry a = (AppEntry) item;
        CardView card = homeCard(a.packageName, null, a.banner != null && !art.blank(a) ? a.banner : null, art.tint(a), a.name, -1, ch, false, named);
        card.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) { dialogs.showAppMenu(a); return true; }
        });
        return card;
    }

    /** Cards with their name underneath, scrolling down under the heading. */
    private void addGrid(List<Object> list, int per, int gap, int pad, int w, int h) {
        int cw = Math.round((w - 2f * pad - (per - 1) * gap) / per), ch = Math.round(cw * 9f / 16);
        int nameTop = Math.round(9 * unit), nameHeight = Math.round(22 * unit), rowGap = Math.round(20 * unit), padV = Math.round(28 * unit);
        int cell = ch + nameTop + nameHeight + rowGap;
        grid = new GridScroller(this, Math.round(36 * unit), nameTop + nameHeight);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipChildren(false);
        column.setClipToPadding(false);
        column.setPadding(pad, padV, pad, padV);
        grid.addView(column, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout row = null;
        for (int i = 0; i < list.size(); i++) {
            int r = i / per, c = i % per;
            if (c == 0) {
                row = new LinearLayout(this);
                row.setClipChildren(false);
                column.addView(row, new LinearLayout.LayoutParams(-1, cell));
            }
            CardView tile = itemCard(list.get(i), ch, false);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setClipChildren(false);
            box.addView(tile, new LinearLayout.LayoutParams(cw, ch));
            tile.name = stockText(String.valueOf(tile.getContentDescription()), 17, Fonts.regular(this), skin.mutedColor);
            tile.name.setSingleLine(true);
            tile.name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tile.name.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams nl = new LinearLayout.LayoutParams(cw, nameHeight);
            nl.topMargin = nameTop;
            box.addView(tile.name, nl);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cw, -1);
            lp.rightMargin = c < per - 1 ? gap : 0;
            row.addView(box, lp);
            appViews.add(tile);
            routes.spot(tile, new float[]{(pad + c * (float) (cw + gap)) / w, GRID_TOP + (padV + r * (float) cell) / h, (float) cw / w, (float) ch / h});
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h - Math.round(GRID_TOP * h));
        lp.topMargin = Math.round(GRID_TOP * h);
        cardLayer.addView(grid, lp);
    }

    /** Rounded card: artwork (or the app colour), scrim + name for Watch Next, centered name for apps without a banner. */
    private CardView homeCard(Object tag, Bitmap bitmap, Drawable drawable, int tint, String title, float progress, int ch, boolean watch, boolean named) {
        CardView tile = new CardView(this, skin, unit);
        tile.setFocusable(true);
        tile.setClickable(true);
        tile.setTag(tag);
        tile.setOnClickListener(this);
        tile.setOnFocusChangeListener(this);
        tile.setContentDescription(title);
        ImageView artView = new ImageView(this);
        artView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        boolean image = bitmap != null || drawable != null;
        if (bitmap != null) artView.setImageBitmap(bitmap);
        else {
            if (drawable != null) artView.setImageDrawable(drawable);
            int base = tint != 0 ? tint : 0xff3c4a63;
            artView.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, new int[]{AppArt.mix(base, Color.WHITE, .14f), base}));
        }
        tile.addView(artView, new FrameLayout.LayoutParams(-1, -1));
        if (watch) {
            tile.progress = progress; // the title is on the stage when it has the focus
        } else if (!image) {
            addCardName(tile, tag, named ? title : null, ch);
        }
        tile.setFocusLook(false);
        return tile;
    }

    /** No usable banner: the app icon (or the All apps glyph), over its name unless that is null. */
    private void addCardName(CardView tile, Object tag, String title, int ch) {
        TextView name = stockText(title, 15, Fonts.bold(this), Color.WHITE);
        name.setGravity(Gravity.CENTER);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        name.setPadding(Math.round(8 * unit), 0, Math.round(8 * unit), 0);
        AppEntry owner = tag instanceof String ? catalog.find(((String) tag).replace("ph:find:", "")) : null;
        Drawable glyph = "ph:apps".equals(tag) ? actionIcon("apps") : owner == null ? null : owner.icon;
        if (glyph != null) {
            LinearLayout stack = new LinearLayout(this);
            stack.setOrientation(LinearLayout.VERTICAL);
            stack.setGravity(Gravity.CENTER_HORIZONTAL);
            ImageView icon = new ImageView(this);
            icon.setImageDrawable(glyph);
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            int size = Math.round(ch * (title == null ? .56f : .42f));
            stack.addView(icon, new LinearLayout.LayoutParams(size, size));
            if (title != null) stack.addView(name, new LinearLayout.LayoutParams(-1, -2));
            tile.addView(stack, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        } else tile.addView(name, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
    }

    /** The skin's own icon if it has one, otherwise the bundled line icon (res/drawable/ray_ic_*). */
    private Drawable actionIcon(String tag) {
        Drawable themed = RayIcons.get(this, skin, tag);
        if (themed != null) return themed;
        int id = getResources().getIdentifier("ray_ic_" + tag, "drawable", getPackageName());
        return id == 0 ? null : getDrawable(id).mutate();
    }

    /** Rebuilds the wallpaper-based scene off the UI thread. */
    private void applyWallpaper() {
        if (backdrop == null || wallpaperWorker.isShutdown()) return;
        wpStamp = RayWallpaper.stamp(this);
        final int generation = ++wpGeneration;
        final RaySkin forSkin = skin;
        try {
            wallpaperWorker.execute(new Runnable() {
                @Override public void run() {
                    final Bitmap scene = RayWallpaper.stockScene(RayLauncherActivity.this, forSkin);
                    main.post(new Runnable() {
                        @Override public void run() {
                            if (generation == wpGeneration && !isFinishing() && !isDestroyed()) backdrop.setScene(scene);
                            else if (scene != null) scene.recycle();
                        }
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException destroyed) { }
    }

    /** Called by the remote server after the wallpaper changed. */
    static void wallpaperChanged() {
        final RayLauncherActivity activity = active;
        if (activity != null) activity.main.post(new Runnable() {
            @Override public void run() { if (!activity.isFinishing() && !activity.isDestroyed()) activity.applyWallpaper(); }
        });
    }

    private boolean categoryMatches(AppEntry app, String selected) {
        return !selected.equals("search") || RaySearch.matches(app.name, appSearch);
    }

    private void setPalette(boolean day) {
        BG = day ? Color.rgb(0, 67, 82) : Color.rgb(3, 14, 31);
        TEXT = Color.rgb(247, 253, 255);
        MUTED = day ? Color.rgb(190, 237, 243) : Color.rgb(151, 192, 211);
    }

    /** "Auto" / "Giorno" / "Notte" for the mode button. */
    private String modeLabel() {
        String m = RayDayNight.mode(this);
        return "auto".equals(m) ? "Auto" : "day".equals(m) ? copy("Day", "Giorno") : copy("Night", "Notte");
    }

    /** Rebuilds the home when day or night changed (sunrise, sunset, or the pref); true if it did. A rebuild reads the same answer, so it cannot loop. */
    private boolean checkDayNight() {
        if (RayDayNight.isDay(this) == dayMode || isFinishing() || isDestroyed()) return false;
        recreate();
        return true;
    }

    /** Saves ray_daynight (auto, day, night) and applies it now. */
    static void setDayNight(Context context, String mode) {
        RayDayNight.set(context, mode);
        final RayLauncherActivity activity = active;
        if (activity != null) activity.main.post(new Runnable() { @Override public void run() { activity.checkDayNight(); activity.showModeToast(); } });
        RaySocket.stateChanged();
    }

    private void showModeToast() {
        android.widget.Toast.makeText(this, copy("Day/night: ", "Giorno/notte: ") + modeLabel(), android.widget.Toast.LENGTH_SHORT).show();
    }

    private void selectCategory(String value, boolean focusFirst) {
        category = value;
        RayDebug.log("category " + value);
        grid = null; // another list: from its top
        updateRows();
        if (focusFirst && !appViews.isEmpty()) appViews.get(0).requestFocus();
    }

    @Override
    public void onClick(View view) {
        if ("pair".equals(view.getTag())) {
            pairing.show(null);
        } else if ("search".equals(view.getTag())) {
            dialogs.showSearch();
        } else if ("sources".equals(view.getTag())) {
            Intent intent = new Intent("android.media.tv.action.SETUP_INPUTS");
            if (intent.resolveActivity(getPackageManager()) == null) intent = new Intent(Settings.ACTION_SETTINGS);
            startActivity(intent);
        } else if ("settings".equals(view.getTag())) {
            showSettings();
        } else if (view.getTag() instanceof RayWatchHistory.Entry) {
            RayWatchHistory.Entry item = (RayWatchHistory.Entry) view.getTag();
            if (!RayWatchHistory.launch(this, item)) launch(item.packageName);
        } else if (view.getTag() instanceof String && ((String) view.getTag()).startsWith("ph:")) {
            placeholderAction(((String) view.getTag()).substring(3));
        } else if (view.getTag() instanceof String) {
            launch((String) view.getTag());
        }
    }

    static void openSoundSettings(Context context) {
        try { context.startActivity(new Intent(Settings.ACTION_SOUND_SETTINGS)); }
        catch (RuntimeException unavailable) {
            try { context.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) { }
        }
    }

    private void placeholderAction(String what) {
        if (what.startsWith("find:")) {
            if (!RayMedia.search(this, what.substring(5), appSearch)) android.widget.Toast.makeText(this, copy("This app did not take the search", "Questa app non ha accettato la ricerca"), android.widget.Toast.LENGTH_SHORT).show();
        } else if ("apps".equals(what)) openDrawer("ph:apps");
        else if ("search".equals(what)) dialogs.showSearch();
        else if ("pair".equals(what)) pairing.show(null);
        else if ("settings".equals(what)) showSettings();
        else try { startActivity(new Intent(Settings.ACTION_APPLICATION_SETTINGS)); }
        catch (RuntimeException unavailable) { openSoundSettings(this); }
    }

    private static Intent voiceIntent() {
        return new Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
    }

    /** The microphone of the remote, where the device has a speech service; otherwise the search box. */
    void startVoice() {
        try { startActivityForResult(voiceIntent(), REQUEST_VOICE); }
        catch (RuntimeException none) { dialogs.showSearch(); }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQUEST_VOICE || result == RESULT_CANCELED) return;
        ArrayList<String> said = result == RESULT_OK && data != null ? data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS) : null;
        if (said != null && !said.isEmpty() && !said.get(0).trim().isEmpty()) runSearch(said.get(0));
        else android.widget.Toast.makeText(this, copy("Didn't catch that, try again", "Non ho capito, riprova"), android.widget.Toast.LENGTH_SHORT).show();
    }

    /** "Speak" needs a recognizer and a microphone on some connected input device (the remote's). */
    boolean canSpeak() {
        if (voiceIntent().resolveActivity(getPackageManager()) == null) return false;
        for (int id : android.view.InputDevice.getDeviceIds()) {
            android.view.InputDevice d = android.view.InputDevice.getDevice(id);
            if (d != null && d.hasMicrophone()) return true;
        }
        return false;
    }

    private static final int REQUEST_VOICE = 42;

    void runSearch(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) return;
        appSearch = q;
        RayDebug.log("search");
        selectCategory("search", true);
    }

    /** A search typed or spoken on the phone. Any thread. */
    static boolean remoteSearch(final String query) {
        final RayLauncherActivity a = active;
        if (a == null || query == null || query.trim().isEmpty() || query.length() > 200) return false;
        a.main.post(new Runnable() { @Override public void run() { if (a.showingDialog != null) a.showingDialog.dismiss(); a.runSearch(query); } });
        return true;
    }

    @Override
    public void onFocusChange(View view, boolean hasFocus) {
        if (view instanceof StockAction) {
            ((StockAction) view).focusLook(hasFocus);
            float grow = skin.cubeA != 0 || !hasFocus ? 1f : 1.1f, lift = skin.cubeA != 0 && hasFocus ? 4 * unit : 0; // cubes lift, discs grow
            view.animate().scaleX(grow).scaleY(grow).translationX(lift).translationY(-lift).setDuration(160)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            return;
        }
        if (view instanceof CardView) ((CardView) view).setFocusLook(hasFocus);
        float raise = hasFocus && skin.cubeCards() ? 5 * unit : 0;
        view.animate().scaleX(hasFocus ? skin.focusScale : 1f).scaleY(hasFocus ? skin.focusScale : 1f).translationX(raise).translationY(-raise).setDuration(160)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        if (hasFocus && appViews.contains(view)) {
            focusedApp = view;
            updateStage(tileItem(view), false);
            Object tag = view.getTag();
            String pkg = tag instanceof String ? (String) tag
                    : tag instanceof RayWatchHistory.Entry ? ((RayWatchHistory.Entry) tag).packageName : null;
            if (pkg != null && !pkg.startsWith("ph:")) {
                prefs.edit().putString("ray_focused", pkg).apply();
                RaySocket.stateChanged();
            }
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        RayDebug.key(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getKeyCode() >= KeyEvent.KEYCODE_DPAD_UP
                && event.getKeyCode() <= KeyEvent.KEYCODE_DPAD_RIGHT) RayGlobalControl.arrowKey();
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_HOME) return true;
            if (event.getKeyCode() == KeyEvent.KEYCODE_SEARCH || event.getKeyCode() == KeyEvent.KEYCODE_VOICE_ASSIST) {
                if (voiceIntent().resolveActivity(getPackageManager()) != null) startVoice(); else dialogs.showSearch();
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) { if (!category.equals("home")) backHome(); return true; }
            View f = getCurrentFocus();
            if (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN && category.equals("home") && appViews.contains(f) && f.getTag() instanceof String) {
                openDrawer(f.getTag());
                return true;
            }
            if (event.getKeyCode() == KeyEvent.KEYCODE_MENU) {
                if (f != null && f.getTag() instanceof String && catalog.find((String) f.getTag()) != null) dialogs.showAppMenu(catalog.find((String) f.getTag()));
                else showSettings();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    void launch(String packageName) {
        if (!launchPackage(this, packageName)) {
            android.widget.Toast.makeText(this, copy("App not available", "App non disponibile"), android.widget.Toast.LENGTH_SHORT).show();
            catalog.refresh(); // probably uninstalled
        }
    }

    static boolean launchPackage(Context context, String packageName) {
        PackageManager pm = context.getPackageManager();
        Intent intent = pm.getLeanbackLaunchIntentForPackage(packageName);
        if (intent == null) intent = pm.getLaunchIntentForPackage(packageName);
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
        } catch (RuntimeException unavailable) { // ActivityNotFound, Security...
            return false;
        }
        RayDebug.log("launch " + packageName);
        SharedPreferences prefs = context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE);
        String[] current = prefs.getString("ray_recent", "").split("\\n");
        StringBuilder recent = new StringBuilder(packageName);
        for (String name : current) if (!name.isEmpty() && !name.equals(packageName) && recent.length() < 160) recent.append('\n').append(name);
        prefs.edit().putString("ray_recent", recent.toString()).putString("ray_focused", packageName)
                .putString("ray_launched", packageName).apply();
        return true;
    }

    public static JSONObject rayState(Context context) {
        return RayState.build(context);
    }

    public static JSONObject command(Context context, JSONObject command) {
        return RayCommands.run(context, command);
    }

    private void showSettings() {
        startActivity(new Intent(this, MainActivity.class));
    }

    /** Id of the skin in use (an unknown saved id, e.g. the removed "classic", counts as the default). */
    static String current(Context context) {
        RaySkin s = RaySkin.get(context, context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE).getString("ray_skin", RaySkin.DEFAULT));
        return s == null ? RaySkin.DEFAULT : s.id;
    }

    /** The phone remote's skin: "match" follows the TV, otherwise a listed skin id. Phones get it on the next push. */
    static boolean setRemoteSkin(Context context, String id) {
        if (!"match".equals(id) && RaySkin.get(context, id) == null) return false;
        context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE).edit().putString("ray_remote_skin", id).apply();
        RaySocket.stateChanged();
        return true;
    }

    /** Saves the skin and rebuilds the home screen with its layout. */
    static boolean setSkin(Context context, String id) {
        if (RaySkin.get(context, id) == null) return false;
        context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE).edit().putString("ray_skin", id).apply();
        final RayLauncherActivity activity = active;
        if (activity != null) activity.main.post(new Runnable() {
            @Override public void run() { if (!activity.isFinishing() && !activity.isDestroyed()) activity.recreate(); }
        });
        return true;
    }

    void requestHome() {
        if (showingDialog != null) showingDialog.dismiss();
        if (!category.equals("home")) selectCategory("home", true);
        View target = appViews.contains(focusedApp) ? focusedApp : (appViews.isEmpty() ? getWindow().getDecorView() : appViews.get(0));
        target.requestFocus();
    }

    /** UI thread: focus whatever is under the air-mouse pointer (the render thread decides when). */
    static void focusUnderPointer() {
        RayLauncherActivity a = active;
        if (a != null) a.focusAt(RayGlobalControl.x(), RayGlobalControl.y());
        else MainActivity.focusUnderPointer();
    }

    boolean focusAt(double x, double y) {
        if (Double.isNaN(x) || Double.isInfinite(x) || Double.isNaN(y) || Double.isInfinite(y)
                || x < 0 || x > 1 || y < 0 || y > 1) return false;
        int[] rootPos = new int[2];
        root.getLocationOnScreen(rootPos);
        float px = (float) x * root.getWidth();
        float py = (float) y * root.getHeight();
        int screenX = Math.round(rootPos[0] + px);
        int screenY = Math.round(rootPos[1] + py);
        View nearest = null;
        View underPointer = null;
        double best = Double.MAX_VALUE;
        double bestUnderPointer = Double.MAX_VALUE;
        Rect visible = new Rect();
        List<View> touchables = showingDialog != null && showingDialog.isShowing()
                && showingDialog.getWindow() != null
                ? showingDialog.getWindow().getDecorView().getTouchables() : root.getTouchables();
        for (View candidate : touchables) {
            if (!candidate.isShown() || !candidate.isFocusable() || !candidate.getGlobalVisibleRect(visible)) continue;
            int[] pos = new int[2], inWindow = new int[2];
            candidate.getLocationOnScreen(pos);
            candidate.getLocationInWindow(inWindow);
            visible.offset(pos[0] - inWindow[0], pos[1] - inWindow[1]); // a dialog's window does not start at 0,0
            double dx = pos[0] - rootPos[0] + candidate.getWidth() / 2.0 - px;
            double dy = pos[1] - rootPos[1] + candidate.getHeight() / 2.0 - py;
            double distance = dx * dx + dy * dy;
            if (distance < best && !sectionTabs.contains(candidate)) { best = distance; nearest = candidate; }
            if (visible.contains(screenX, screenY) && distance < bestUnderPointer) {
                bestUnderPointer = distance;
                underPointer = candidate;
            }
        }
        if (underPointer != null) nearest = underPointer;
        if (nearest != null) nearest.requestFocus();
        return nearest != null;
    }

    static boolean isHomeActive() { return active != null; }

    /** Notification access lets RAY see and control other apps' media sessions; usage access tells which app is on screen. */
    static void openMediaAccess(Context context) {
        for (String action : new String[]{"android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS",
                Settings.ACTION_USAGE_ACCESS_SETTINGS}) {
            try {
                context.startActivity(new Intent(action));
                return;
            } catch (RuntimeException unavailable) { }
        }
        android.widget.Toast.makeText(context, "adb shell cmd notification allow_listener "
                + context.getPackageName() + "/" + RayMediaListener.class.getName(), android.widget.Toast.LENGTH_LONG).show();
    }

    private void openPointerPermission() { openPointerPermission(this); }

    static void openPointerPermission(Context context) {
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                context.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + context.getPackageName())));
                return;
            } catch (RuntimeException ignored) { }
        }
        try {
            context.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (RuntimeException ignored) {
            try { context.startActivity(new Intent(Settings.ACTION_SETTINGS)); }
            catch (RuntimeException unavailable) { }
        }
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    String copy(String en, String it) { return I18n.t(en, it); }

    /** Weekday, day and month in the system language's own order, capitalised. */
    private static String longDate() {
        Locale l = Locale.getDefault();
        String d = new java.text.SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(l, "EEEEdMMMM"), l).format(new java.util.Date());
        return d.isEmpty() ? d : d.substring(0, 1).toUpperCase(l) + d.substring(1);
    }

    @Override
    public void run() {
        long minute = System.currentTimeMillis() / 60000;
        if (minute != lastMinute) { // the clock only changes once a minute
            lastMinute = minute;
            clock.setText(android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date()));
            if (dateView != null) dateView.setText(longDate());
            if (heroItem == null && stockHero != null) updateStage(null, true);
            if (checkDayNight()) return; // the skin is rebuilt in its other variant
        }
        updateConnectPanel();
        main.postDelayed(this, 2000);
    }

    /** Paints the weather: a text line under the date. */
    private void updateWeather() {
        if (weatherView == null) return;
        boolean demo = RayDemo.on(this);
        JSONObject w = demo ? RayDemo.weather() : RayWeather.cached(this);
        String city = demo ? "Roma" : prefs.getString("ray_weather_city", "");
        weatherView.setText(w == null ? "" : RayWeather.glyph(w.optInt("code"), w.optBoolean("day", true)) + "︎ " + w.optInt("temp") + "°  " + city);
    }

    /** Sets provider, key and city (network: never on the UI thread). Empty key keeps the stored one for the same provider. */
    static boolean applyWeather(Context context, String city, String provider, String key) {
        city = city == null ? "" : city.trim();
        SharedPreferences p = context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE);
        if ((key == null || key.trim().isEmpty()) && provider.equals(p.getString("ray_weather_provider", "openmeteo")))
            key = p.getString("ray_weather_key", "");
        boolean ok = RayWeather.setProvider(context, provider, key) && RayWeather.setCity(context, city);
        RayLauncherActivity a = active;
        if (a != null) a.main.post(a.weatherUpdate);
        RaySocket.stateChanged();
        return ok;
    }

    private void registerPackageChanges() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addDataScheme("package");
        registerReceiver(packageChanges, filter);
        receiverRegistered = true;
    }

    private void unregisterPackageChanges() {
        if (receiverRegistered) unregisterReceiver(packageChanges);
        receiverRegistered = false;
    }

    private static final class PackageChanges extends BroadcastReceiver {
        private final RayLauncherActivity activity;
        PackageChanges(RayLauncherActivity activity) { this.activity = activity; }
        @Override public void onReceive(Context context, Intent intent) { activity.catalog.refresh(); }
    }
}
