package dev.raylauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * The TV settings screen, made for a D-pad at 3 metres: sections on the left, the rows of the focused section on the
 * right. UP/DOWN move, RIGHT enters the rows, BACK goes back, OK acts. LEFT/RIGHT change a choice or a slider; on any
 * other row, and on a slider at its minimum, LEFT goes back too. Colours, head font and corner radius come from the skin. No real view focus is used: this class tracks the selection, SettingsView draws it.
 */
public class MainActivity extends Activity implements Runnable {
    /** UI language: see I18n. */
    static String t(String en, String it) {
        return I18n.t(en, it);
    }

    // The on-screen display (Osd) still draws with these.
    static final int PRIMARY = Color.rgb(0xFF, 0x2B, 0x2B);
    static final int LIGHT = Color.rgb(0xFF, 0xD9, 0xB3);

    private static final String READ_TV_LISTINGS = "android.permission.READ_TV_LISTINGS";
    private static volatile MainActivity shown;

    /** kind: a action done here, o opens another screen, t toggle, c choice, s slider, i read only. */
    static final class Row {
        final char kind;
        final String id, label, value, sub;
        /** Slider position, 0..1, and the colour of its filled part (0 = the skin's). */
        float frac = -1;
        int tint;
        /** Toggles: drawn as a switch; null shows the value in words. */
        Boolean on;
        /** Starts a new group: some air above. */
        boolean gap;
        /** The theme row: a chip for each skin. */
        List<RaySkin> chips;

        Row(char kind, String id, String label, String value, String sub) {
            this.kind = kind;
            this.id = id;
            this.label = label;
            this.value = value == null ? "" : value;
            this.sub = sub;
        }
    }

    static final class Section {
        final String id, name;
        final ArrayList<Row> rows = new ArrayList<>();

        Section(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshIfShown = new Runnable() {
        @Override public void run() {
            if (shown != MainActivity.this) return;
            readFilter(); // the schedule or the phone may have changed it
            refresh();
        }
    };
    private final ArrayList<Section> sections = new ArrayList<>();
    private SharedPreferences prefs;
    private RaySkin skin;
    private SettingsView view;
    private float unit;
    private int sec, row, tickSignature;
    private boolean inRows, resetScroll, confirmForget, confirmNight, updates;
    private boolean filterOn, remoteOn, adbBusy;
    private AlertDialog dialog;
    private int red, bright, temp;
    private volatile String[] dbgRows = new String[0];
    private volatile String dbgSection = "";
    private volatile int dbgFocus = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        I18n.init(this);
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
        updates = Updater.available(this);
        unit = getResources().getDisplayMetrics().heightPixels / 720f;
        int width = getResources().getDisplayMetrics().widthPixels;
        view = new SettingsView(this, unit);
        setContentView(view.build(width));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (prefs == null) return;
        shown = this;
        readFilter();
        remoteOn = prefs.getBoolean("remote", true);
        // the phone remote is on by default on TVs: make sure its server runs
        if (remoteOn) Compat.startForegroundService(this, new Intent(this, DimService.class).putExtra("remote", true));
        refresh();
        main.postDelayed(this, 2000);
        if (RayAdb.enabled(this)) new Thread(new Runnable() { // Full access is on: does it still answer?
            @Override public void run() {
                RayAdb.probe();
                main.post(refreshIfShown);
            }
        }, "ray-adb-probe").start();
    }

    private void readFilter() {
        filterOn = !prefs.getBoolean("off", false);
        red = prefs.getInt("red", 0);
        bright = prefs.getInt("bright", 100);
        temp = prefs.getInt("temp", DimService.DEFAULT_TEMP);
    }

    @Override
    protected void onPause() {
        if (shown == this) shown = null;
        main.removeCallbacks(this);
        super.onPause();
    }

    /** Every 2 s: repaint when the number of phones or the accessibility service changed. */
    @Override
    public void run() {
        if (tickSignature != signature()) refresh();
        main.postDelayed(this, 2000);
    }

    private int signature() {
        return RaySocket.clientCount() * 2 + (DimAccessibilityService.instance != null ? 1 : 0);
    }

    /** A key from the phone remote while this screen is in front; no accessibility service needed. False when it is not. */
    static boolean remoteKey(final int code) {
        final MainActivity a = shown;
        if (a == null) return false;
        a.main.post(new Runnable() {
            @Override public void run() {
                boolean click = code == KeyEvent.KEYCODE_DPAD_CENTER && RayGlobalControl.pointerShown();
                if (a.dialog != null && a.dialog.isShowing()) {
                    if (click) RayCommands.tap(a.dialog.getWindow().getDecorView()); else dialogKey(a.dialog, code);
                    return;
                }
                if (click && !focusUnderPointer()) return; // a click on nothing
                a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
            }
        });
        return true;
    }

    private int aimX = -1, aimY = -1;
    private boolean aimHit;

    /** The row or section under the phone's pointer becomes the selected one. False when there is none. */
    static boolean focusUnderPointer() {
        MainActivity a = shown;
        if (a == null || a.dialog != null && a.dialog.isShowing()) return false;
        android.util.DisplayMetrics screen = a.getResources().getDisplayMetrics();
        int x = Math.round(RayGlobalControl.x() * screen.widthPixels), y = Math.round(RayGlobalControl.y() * screen.heightPixels);
        if (x == a.aimX && y == a.aimY) return a.aimHit; // selecting can scroll the list under a still arrow: OK presses what was lit
        a.aimX = x;
        a.aimY = y;
        int hitRow = a.view.rowAt(x, y), hitSection = a.view.sectionAt(x, y);
        if (hitRow >= 0) {
            if (a.inRows && a.row == hitRow) return a.aimHit = true;
            a.inRows = true;
            a.row = hitRow;
            a.paint();
        } else if (hitSection >= 0 && (a.inRows || a.sec != hitSection)) {
            a.inRows = false;
            a.moveVertical(hitSection - a.sec, null);
        }
        return a.aimHit = hitRow >= 0 || hitSection >= 0;
    }

    /** Keys sent straight to a dialog skip the system's focus search: done here for the arrows. */
    private static void dialogKey(AlertDialog d, int code) {
        if (code == KeyEvent.KEYCODE_BACK) { d.cancel(); return; }
        boolean used = d.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        d.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        int dir = code == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP : code == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                : code == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : code == KeyEvent.KEYCODE_DPAD_RIGHT ? View.FOCUS_RIGHT : 0;
        View from = d.getCurrentFocus(), to = used || dir == 0 || from == null ? null : from.focusSearch(dir);
        if (to != null) to.requestFocus(dir);
    }

    void show(AlertDialog d) {
        dialog = d;
        d.show();
        view.styleDialog(d);
    }

    static JSONObject debugSettings() throws JSONException {
        MainActivity a = shown;
        if (a == null) return new JSONObject().put("active", false);
        JSONArray list = new JSONArray();
        for (String r : a.dbgRows) list.put(r);
        return new JSONObject().put("active", true).put("section", a.dbgSection).put("focusedRow", a.dbgFocus).put("rows", list);
    }

    // ---- State to rows ----

    private static String onOff(boolean on) {
        return on ? t("on", "attivo") : t("off", "spento");
    }

    private RaySkin baseSkin() {
        RaySkin s = RaySkin.get(this, RayLauncherActivity.current(this));
        return s != null ? s : RaySkin.get(this, RaySkin.DEFAULT);
    }

    private Row add(Section s, char kind, String id, String label, String value, String sub) {
        Row r = new Row(kind, id, label, value, sub);
        s.rows.add(r);
        return r;
    }

    private Row toggle(Section s, String id, String label, boolean on, String sub) {
        Row r = add(s, 't', id, label, onOff(on), sub);
        r.on = on;
        return r;
    }

    /** The row just added starts a new group. */
    private static void gap(Section s) {
        s.rows.get(s.rows.size() - 1).gap = true;
    }

    private Row slider(Section s, String id, String label, int v, int min, int max, String unitText) {
        Row r = add(s, 's', id, label, v + unitText, null);
        r.frac = Math.max(0f, Math.min(1f, (v - min) / (float) (max - min)));
        return r;
    }

    private void collect() {
        sections.clear();
        Section[] all = {lookSection(), screenSection(), soundSection(), phoneSection(), homeSection(), aboutSection()};
        for (Section s : all) if (!s.rows.isEmpty()) sections.add(s);
        tickSignature = signature();
    }

    private Section lookSection() {
        final boolean italian = "it".equals(Locale.getDefault().getLanguage());
        RaySkin base = baseSkin();

        Section look = new Section("look", t("Look", "Aspetto"));
        Row theme = add(look, 'c', "skin", t("Theme", "Tema"), base.title(italian), null);
        List<RaySkin> skins = RaySkin.list(this);
        if (skins.size() <= 6) { // more would not fit next to the name
            theme.chips = new ArrayList<>();
            for (RaySkin s : skins) theme.chips.add(s.forMode(RayDayNight.isDay(this)));
        }
        String dn = RayDayNight.mode(this);
        add(look, 'c', "daynight", t("Day and night", "Giorno e notte"),
                "auto".equals(dn) ? t("Automatic", "Automatico") : "day".equals(dn) ? t("Day", "Giorno") : t("Night", "Notte"), null);
        if (skin.scene != null) {
            String anim = prefs.getString(RayGraphics.PREF, "auto");
            boolean auto = !"on".equals(anim) && !"off".equals(anim), moving = RayGraphics.animated(this);
            add(look, 'c', "anim", t("Animated background", "Sfondo animato"), !auto ? moving ? t("On", "Acceso") : t("Off", "Spento")
                    : moving ? t("Automatic: on", "Automatico: acceso") : t("Automatic: off", "Automatico: spento"),
                    auto && !moving ? t("Off because it would slow this device down", "Spento perché rallenterebbe questo dispositivo") : null);
        }
        if ("cinema".equals(skin.layout)) {
            add(look, 'o', "wp", t("Wallpaper from phone", "Sfondo dal telefono"),
                    RayWallpaper.failed ? t("not available", "non disponibile")
                            : RayWallpaper.file(this).exists() ? t("custom", "personalizzato") : t("default", "predefinito"),
                    t("On the phone: Settings > TV wallpaper > choose a picture", "Dal telefono: Impostazioni > Sfondo TV > scegli un’immagine"));
            if (RayWallpaper.file(this).exists())
                add(look, 'a', "wpreset", t("Restore default wallpaper", "Ripristina sfondo predefinito"), null, null);
        }
        String rs = prefs.getString("ray_remote_skin", "match");
        RaySkin remoteSkin = "match".equals(rs) ? null : RaySkin.get(this, rs);
        add(look, 'c', "rskin", t("Phone remote theme", "Tema del telecomando"),
                remoteSkin == null ? t("Same as the TV", "Come la TV") : remoteSkin.title(italian), null);
        return look;
    }

    private Section screenSection() {
        Section screen = new Section("screen", t("Screen", "Schermo"));
        boolean dark = DimAccessibilityService.instance != null;
        toggle(screen, "filter", t("Screen filter", "Filtro schermo"), filterOn, dark || Settings.canDrawOverlays(this) ? null
                : t("Android does not let RAY draw it yet: open “Cover the whole screen” below", "Android non permette ancora a RAY di mostrarlo: apri “Copri tutto lo schermo” qui sotto"));
        slider(screen, "red", t("Warm filter", "Filtro caldo"), red, 0, 100, "%");
        slider(screen, "bright", t("Brightness", "Luminosità"), bright, 5, 100, "%");
        slider(screen, "temp", t("Filter colour", "Colore del filtro"), temp, 1000, 4000, " K").tint = DimOverlay.colorFromTemperature(temp);
        addNightRows(screen);
        add(screen, 'o', "a11y", t("Cover the whole screen", "Copri tutto lo schermo"), onOff(dark), dark ? null
                : t("To cover the screensaver and the system bars too (and for full darkness), enable RAY in Accessibility",
                "Per coprire anche lo screensaver e le barre di sistema (e per il buio totale), attiva RAY in Accessibilità"));
        gap(screen);

        boolean module = getPackageManager().getLaunchIntentForPackage(LinkProvider.PEER) != null;
        add(screen, 'o', "midnightbeam", "MidnightBeam", !module ? t("Add", "Aggiungi") : LinkProvider.peerDraws ? t("Connected", "Collegato") : t("Open", "Apri"),
                module ? t("Advanced filter: weekly schedule and more. Settings are shared with RAY", "Filtro avanzato: programmazione settimanale e altro. Le impostazioni sono condivise con RAY")
                        : t("Optional app for an advanced filter: weekly schedule and more", "App facoltativa per un filtro avanzato: programmazione settimanale e altro"));
        return screen;
    }

    private void addNightRows(Section screen) {
        int night = nightKind();
        boolean on = night == 1 && prefs.getBoolean("schedule_on", false);
        add(screen, 't', "night", t("Night filter", "Filtro di notte"), confirmNight ? t("press OK again", "premi di nuovo OK") : onOff(on),
                confirmNight ? t("This replaces the schedule made on the phone", "Sostituisce la programmazione fatta dal telefono")
                        : night == 2 ? t("Set from the phone", "Impostato dal telefono")
                        : t("Turns the filter on by itself between these hours", "Accende il filtro da solo tra questi orari")).on = confirmNight ? null : on;
        gap(screen);
        add(screen, 'c', "nfrom", t("From", "Dalle"), hhmm(prefs.getInt("night_from", 22 * 60)), null);
        add(screen, 'c', "nto", t("To", "Alle"), hhmm(prefs.getInt("night_to", 7 * 60)), null);
    }

    private Section soundSection() {
        Section sound = new Section("sound", t("Sound", "Audio"));
        toggle(sound, "music", t("Background music", "Musica di sottofondo"), RayAmbient.enabled(this), null);
        add(sound, 'o', "sound", t("Android sound settings", "Impostazioni audio di Android"), null, null);
        return sound;
    }

    private Section phoneSection() {
        Section phone = new Section("phone", t("Phone", "Telefono"));
        toggle(phone, "remote", t("Phone remote", "Telecomando dal telefono"), remoteOn, null);
        add(phone, 'o', "pair", t("Pair a phone", "Collega un telefono"), null, null);
        add(phone, 'i', "phones", t("Connected phones", "Telefoni collegati"), String.valueOf(RaySocket.clientCount()), null);
        add(phone, 'a', "forget", t("Forget all phones", "Dimentica tutti i telefoni"),
                confirmForget ? t("press OK again", "premi di nuovo OK") : null, t("They will have to pair again", "Dovranno collegarsi di nuovo"));
        return phone;
    }

    private Section homeSection() {
        Section home = new Section("home", t("Home", "Home"));
        boolean adb = RayAdb.enabled(this), adbWords = adbBusy || adb && RayAdb.broken;
        add(home, 't', "adb", t("Full access", "Accesso completo"), adbBusy ? t("One moment…", "Un momento…")
                : adbWords ? t("Unavailable, try again", "Non disponibile, riprova") : onOff(adb), t(
                "Shows what you were watching in every app and lets the phone work over them. Also downloads the posters those apps publish. Not every device allows it.",
                "Mostra cosa stavi guardando in ogni app e fa funzionare il telefono anche sopra le app. Scarica anche le locandine che pubblicano. Non tutti i dispositivi lo consentono.")).on = adbWords ? null : adb;
        if (checkSelfPermission(READ_TV_LISTINGS) != PackageManager.PERMISSION_GRANTED)
            add(home, 'o', "watch", t("Watch Next access", "Accesso a Guarda dopo"), t("not allowed", "non consentito"),
                    t("Lets the home show what you were watching", "Permette alla home di mostrare cosa stavi guardando"));
        boolean consent = RayWeather.consent(this);
        toggle(home, "weather", t("Weather", "Meteo"), consent, consent ? null : RayWeather.consentText());
        if (consent) {
            String city = prefs.getString("ray_weather_city", "");
            add(home, 'o', "city", t("City", "Città"), city.isEmpty() ? t("not set", "non impostata") : city, null);
        }
        add(home, 'o', "apps", t("Manage apps", "Gestisci le app"), null, null);
        gap(home);
        add(home, 'o', "inputs", t("TV inputs", "Ingressi TV"), null, null);
        return home;
    }

    private Section aboutSection() {
        Section about = new Section("about", t("Advanced", "Avanzate"));
        add(about, 'o', "pointer", t("Pointer over apps", "Puntatore sopra le app"), onOff(Settings.canDrawOverlays(this)), null);
        add(about, 'o', "media", t("Playback access", "Accesso alla riproduzione"), onOff(RayMedia.hasAccess(this)),
                t("Shows and controls what the other apps are playing", "Mostra e comanda cosa riproducono le altre app"));
        addVpnRows(about);
        if (updates) {
            toggle(about, "upd", t("Updates", "Aggiornamenti"), Updater.enabled(this), null);
            gap(about);
            toggle(about, "beta", t("Beta versions", "Versioni beta"), Updater.beta(this),
                    !Updater.beta(this) && Updater.versionName(this).contains("-")
                            ? t("Stays on this beta until a newer stable is out", "Resta su questa beta finché non esce una stabile più nuova") : null);
        }
        boolean mcp = RayMcp.enabled(this);
        toggle(about, "mcp", t("AI assistants", "Assistenti AI"), mcp,
                t("Lets an AI assistant on your network control this TV like the phone remote. It needs the pairing key.",
                "Permette a un assistente AI nella tua rete di comandare questa TV come il telecomando. Serve la chiave di abbinamento."));
        gap(about);
        String command = mcp ? RayMcp.command(this) : null;
        // the command carries the pairing key: on screen only when asked for
        if (command != null) add(about, 'o', "mcpcommand", t("Show the command to paste", "Mostra il comando da incollare"), null, null);
        if (RayDebug.open) toggle(about, "debug", t("Debug", "Debug"), RayDebug.enabled(this), null);
        add(about, 'o', "android", t("Android settings", "Impostazioni Android"), null, null);
        gap(about);
        add(about, 'i', "version", t("Version", "Versione"), Updater.versionName(this), null);
        add(about, 'i', "support", t("Support the project", "Sostieni il progetto"), "linktr.ee/made_in_Taly", null);
        return about;
    }

    private void addVpnRows(Section about) {
        JSONObject vpn = RayVpn.state(this);
        add(about, 'i', "vpnstate", "VPN", vpn.optBoolean("active") ? t("in use", "in uso") : t("not in use", "non in uso"), null);
        gap(about);
        JSONArray apps = vpn.optJSONArray("apps");
        String preferred = vpn.optString("preferred");
        for (int pass = 0; pass < 2 && apps != null; pass++)
            for (int i = 0; i < apps.length(); i++) {
                JSONObject a = apps.optJSONObject(i);
                if (a.optString("pkg").equals(preferred) == (pass == 0))
                    add(about, 'o', "vpn:" + a.optString("pkg"), t("Open ", "Apri ") + a.optString("name"), null, null);
            }
        add(about, 'o', "vpn:", t("VPN settings", "Impostazioni VPN"), null, null);
    }

    // ---- Actions ----

    /** MidnightBeam itself, or where to get it: its page in the F-Droid app, else on the web (it is not on Google Play). */
    private void openMidnightBeam() {
        if (RayLauncherActivity.launchPackage(this, LinkProvider.PEER)) return;
        String page = "f-droid.org/packages/" + LinkProvider.PEER;
        Intent web = new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://" + page));
        for (Intent i : new Intent[]{new Intent(web).setPackage("org.fdroid.fdroid"), web}) {
            try {
                startActivity(i);
                return;
            } catch (RuntimeException noApp) { }
        }
        Toast.makeText(this, page, Toast.LENGTH_LONG).show();
    }

    private void press(Row r) {
        if (pressLook(r) || pressScreen(r) || pressSound(r) || pressPhone(r) || pressHome(r) || pressAbout(r)) return;
        refresh();
    }

    /** The press handlers return true when the row is theirs; they refresh unless the action leaves the screen or does it itself. */
    private boolean pressLook(Row r) {
        switch (r.id) {
            case "skin": case "rskin": case "daynight": case "anim": step(r, 1); return true;
            case "wp": openLauncher(t("On the phone: Settings > TV wallpaper > choose a picture", "Dal telefono: Impostazioni > Sfondo TV > scegli un’immagine")); return true;
            case "wpreset":
                RayWallpaper.reset(this);
                Toast.makeText(this, t("Default wallpaper restored", "Sfondo predefinito ripristinato"), Toast.LENGTH_SHORT).show();
                break;
            default: return false;
        }
        refresh();
        return true;
    }

    private boolean pressScreen(Row r) {
        switch (r.id) {
            case "filter": filterOn = !filterOn; applyFilter(); break;
            case "night": {
                int kind = nightKind();
                if (kind == 2 && !confirmNight) { confirmNight = true; break; } // replaces the schedule made on the phone
                confirmNight = false;
                setNight(!(kind == 1 && prefs.getBoolean("schedule_on", false)));
                return true;
            }
            case "a11y":
                Compat.enableOrOpenAccessibility(this);
                break;
            case "midnightbeam": openMidnightBeam(); return true;
            default: return false;
        }
        refresh();
        return true;
    }

    private boolean pressSound(Row r) {
        switch (r.id) {
            case "music": RayLauncherActivity.setMusic(this, !RayAmbient.enabled(this)); break;
            case "sound": RayLauncherActivity.openSoundSettings(this); return true;
            default: return false;
        }
        refresh();
        return true;
    }

    private boolean pressPhone(Row r) {
        switch (r.id) {
            case "remote":
                remoteOn = !remoteOn;
                if (remoteOn) DimService.pairingKey(prefs);
                Compat.startForegroundService(this, new Intent(this, DimService.class).putExtra("remote", remoteOn));
                break;
            case "pair": openLauncher(null); return true;
            case "forget":
                if (confirmForget) {
                    DimService.newPairingKey(prefs); // phones paired with the old code stop working
                    confirmForget = false;
                    Toast.makeText(this, t("All paired phones forgotten", "Tutti i telefoni abbinati dimenticati"), Toast.LENGTH_SHORT).show();
                } else confirmForget = true;
                break;
            default: return false;
        }
        refresh();
        return true;
    }

    private boolean pressHome(Row r) {
        switch (r.id) {
            case "adb":
                if (RayAdb.enabled(this) && !RayAdb.broken) { RayAdb.disable(this); break; }
                setupAdb();
                return true;
            case "watch": requestPermissions(new String[]{READ_TV_LISTINGS}, 1); return true;
            case "weather":
                RayWeather.setConsent(this, !RayWeather.consent(this));
                RaySocket.stateChanged();
                if (RayWeather.consent(this)) openCity(); // without a city there is no weather
                break;
            case "city": openCity(); return true;
            case "apps": startActivity(new Intent(this, RayLauncherActivity.class).putExtra("manage", true)); return true;
            case "inputs": {
                Intent intent = new Intent("android.media.tv.action.SETUP_INPUTS");
                if (intent.resolveActivity(getPackageManager()) == null) intent = new Intent(Settings.ACTION_SETTINGS);
                startActivity(intent);
                return true;
            }
            default: return false;
        }
        refresh();
        return true;
    }

    private void openCity() {
        new CityDialog(this, prefs, view, main, refreshIfShown).show();
    }

    private boolean pressAbout(Row r) {
        switch (r.id) {
            case "pointer": RayLauncherActivity.openPointerPermission(this); return true;
            case "media": RayLauncherActivity.openMediaAccess(this); return true;
            case "upd": Updater.setEnabled(this, !Updater.enabled(this)); break;
            case "beta": Updater.setBeta(this, !Updater.beta(this)); break;
            case "mcp":
                RayMcp.set(this, !RayMcp.enabled(this));
                RayDebug.log("mcp " + (RayMcp.enabled(this) ? "on" : "off"));
                break;
            case "mcpcommand": {
                String line = RayMcp.command(this);
                if (line != null) show(new AlertDialog.Builder(this).setTitle(t("AI assistants", "Assistenti AI")).setMessage(line)
                        .setPositiveButton(t("Close", "Chiudi"), null).create());
                break;
            }
            case "debug": RayDebug.toggle(this); break;
            case "android":
                try { startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) { }
                return true;
            default:
                if (r.id.startsWith("vpn:")) { RayVpn.open(this, r.id.substring(4)); return true; }
                return false;
        }
        refresh();
        return true;
    }

    private void setupAdb() {
        if (adbBusy) return;
        adbBusy = true;
        refresh();
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = RayAdb.setup(MainActivity.this);
                main.post(new Runnable() {
                    @Override public void run() {
                        adbBusy = false;
                        if (isFinishing() || isDestroyed()) return;
                        if (ok && DimAccessibilityService.instance == null) Compat.enableOrOpenAccessibility(MainActivity.this);
                        Toast.makeText(MainActivity.this, ok ? t("Full access on", "Accesso completo attivo")
                                : t("This device does not allow it", "Questo dispositivo non lo consente"), Toast.LENGTH_LONG).show();
                        refresh();
                    }
                });
            }
        }, "ray-adb").start();
    }

    /** Choices and sliders: d is -1 or +1. */
    private void step(Row r, int d) {
        if (!stepLook(r, d)) stepScreen(r, d);
        refresh();
    }

    private boolean stepLook(Row r, int d) {
        switch (r.id) {
            case "skin": {
                List<RaySkin> list = RaySkin.list(this);
                int at = 0;
                for (int i = 0; i < list.size(); i++) if (list.get(i).id.equals(baseSkin().id)) at = i;
                RayLauncherActivity.setSkin(this, list.get(wrap(at + d, list.size())).id);
                return true;
            }
            case "rskin": {
                ArrayList<String> ids = new ArrayList<>();
                ids.add("match");
                for (RaySkin s : RaySkin.list(this)) ids.add(s.id);
                RayLauncherActivity.setRemoteSkin(this, ids.get(wrap(Math.max(0, ids.indexOf(prefs.getString("ray_remote_skin", "match"))) + d, ids.size())));
                return true;
            }
            case "daynight": {
                List<String> modes = Arrays.asList("auto", "day", "night");
                RayLauncherActivity.setDayNight(this, modes.get(wrap(modes.indexOf(RayDayNight.mode(this)) + d, 3)));
                return true;
            }
            case "anim": {
                List<String> modes = Arrays.asList("auto", "on", "off");
                String next = modes.get(wrap(Math.max(0, modes.indexOf(prefs.getString(RayGraphics.PREF, "auto"))) + d, 3));
                prefs.edit().putString(RayGraphics.PREF, next).putBoolean(RayGraphics.SLOW, false).apply();
                return true;
            }
            default: return false;
        }
    }

    private void stepScreen(Row r, int d) {
        switch (r.id) {
            case "nfrom": case "nto": {
                String k = r.id.equals("nfrom") ? "night_from" : "night_to";
                prefs.edit().putInt(k, wrap(prefs.getInt(k, r.id.equals("nfrom") ? 22 * 60 : 7 * 60) + d * 30, 1440)).apply();
                if (nightKind() == 1 && prefs.getBoolean("schedule_on", false)) setNight(true);
                break;
            }
            case "red": filterOn = true; red = Math.max(0, Math.min(100, red + d * 5)); applyFilter(); break;
            case "bright": filterOn = true; bright = Math.max(5, Math.min(100, bright + d * 5)); applyFilter(); break;
            case "temp": filterOn = true; temp = Math.max(1000, Math.min(4000, temp + d * 100)); applyFilter(); break;
        }
    }

    private static int wrap(int i, int n) {
        return (i % n + n) % n;
    }

    private static String hhmm(int minutes) {
        return String.format(Locale.ROOT, "%02d:%02d", minutes / 60, minutes % 60);
    }

    /** 1 the TV's own night filter is the schedule, 2 a schedule made on the phone is, 0 none. */
    private int nightKind() {
        try {
            JSONArray slots = new JSONArray(DimService.todaySlots(prefs.getString("schedule", "[]")));
            for (int i = 0; i < slots.length(); i++) if (!"tv".equals(slots.getJSONObject(i).optString("model"))) return 2;
            return slots.length() > 0 ? 1 : 0;
        } catch (JSONException bad) { return 0; }
    }

    /** The night filter as two daily slots through the schedule of the service: the current look from "From", off from "To". */
    private void setNight(boolean on) {
        try {
            JSONArray slots = new JSONArray()
                    .put(new JSONObject().put("time", hhmm(prefs.getInt("night_from", 22 * 60))).put("on", true)
                            .put("red", red == 0 ? 40 : red).put("bright", bright).put("temp", temp).put("model", "tv"))
                    .put(new JSONObject().put("time", hhmm(prefs.getInt("night_to", 7 * 60))).put("on", false).put("model", "tv"));
            Compat.startForegroundService(this, new Intent(this, DimService.class)
                    .putExtra("schedule", new JSONObject().put("resolved", slots).toString()).putExtra("scheduleOn", on));
        } catch (JSONException impossible) { }
        main.postDelayed(refreshIfShown, 500);
    }

    /** Sends the filter to the service; moving a slider also turns the filter on. */
    private void applyFilter() {
        Intent i = new Intent(this, DimService.class);
        if (filterOn) i.putExtra("red", red).putExtra("bright", bright).putExtra("temp", temp);
        else i.putExtra("off", true);
        Compat.startForegroundService(this, i);
    }

    /** The home shows the pairing dialog (a hint replaces the usual line). */
    private void openLauncher(String hint) {
        startActivity(new Intent(this, RayLauncherActivity.class).putExtra("pair", true).putExtra("pairHint", hint));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (prefs != null) refresh();
    }

    // ---- Keys ----

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        boolean ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER;
        if (prefs == null || sections.isEmpty() || !(ok || k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_DPAD_UP
                || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT || k == KeyEvent.KEYCODE_DPAD_RIGHT))
            return super.dispatchKeyEvent(e);
        RayDebug.key(e);
        if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
        Section s = sections.get(sec);
        Row r = inRows ? s.rows.get(row) : null;
        boolean adjustable = r != null && (r.kind == 'c' || r.kind == 's');
        if (confirmForget && !(ok && r != null && "forget".equals(r.id)) || confirmNight && !(ok && r != null && "night".equals(r.id))) {
            confirmForget = confirmNight = false;
            refresh();
            s = sections.get(sec);
            r = inRows ? s.rows.get(row) : null;
        }
        if (k == KeyEvent.KEYCODE_BACK) {
            if (inRows) { inRows = false; paint(); } else finish();
        } else if (k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN) {
            moveVertical(k == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1, s);
        } else if (k == KeyEvent.KEYCODE_DPAD_RIGHT) {
            if (!inRows) { inRows = true; paint(); }
            else if (adjustable) step(r, 1);
        } else if (k == KeyEvent.KEYCODE_DPAD_LEFT) {
            boolean atMinimum = r != null && r.kind == 's' && r.frac <= 0 && e.getRepeatCount() == 0; // a held key stops there
            if (adjustable && !atMinimum) step(r, -1);
            else if (inRows) { inRows = false; paint(); }
        } else if (inRows && e.getRepeatCount() == 0) {
            press(r);
        } else if (!inRows) {
            inRows = true;
            paint();
        }
        return true;
    }

    private void moveVertical(int d, Section s) {
        if (inRows) {
            row = Math.max(0, Math.min(s.rows.size() - 1, row + d));
            paint();
        } else {
            sec = Math.max(0, Math.min(sections.size() - 1, sec + d));
            row = 0;
            resetScroll = true;
            refresh();
        }
    }

    // ---- Drawing ----

    /** Recomputes everything from the current state and redraws both columns. */
    private void refresh() {
        skin = baseSkin().forMode(RayDayNight.isDay(this));
        view.applySkin(skin);
        collect();
        sec = Math.min(sec, sections.size() - 1);
        row = Math.min(row, sections.get(sec).rows.size() - 1);
        view.fillSections(sections);
        int keep = view.fillRows(sections.get(sec).rows, resetScroll);
        resetScroll = false;
        paint();
        view.scrollLater(keep, new Runnable() {
            @Override public void run() {
                reveal();
            }
        });
    }

    /** Selection look only (nothing is rebuilt) and the state for the debug channel. */
    private void paint() {
        view.paintSelection(sec, row, inRows);
        Section s = sections.get(sec);
        dbgSection = s.id;
        dbgFocus = inRows ? row : -1;
        String[] list = new String[s.rows.size()];
        for (int i = 0; i < list.length; i++) list[i] = s.rows.get(i).label + "=" + s.rows.get(i).value;
        dbgRows = list;
        reveal();
    }

    private void reveal() {
        view.reveal(row, inRows);
    }
}
