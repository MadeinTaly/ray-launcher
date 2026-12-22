package dev.raylauncher;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Arrays;

import static dev.raylauncher.MainActivity.t;

/** City, weather service and key, applied off the UI thread (it geocodes over the network). */
final class CityDialog {
    private final MainActivity activity;
    private final SharedPreferences prefs;
    private final SettingsView look;
    private final Handler main;
    private final Runnable refreshIfShown;
    private final String[] names = {"Open-Meteo (" + t("no key", "senza chiave") + ")", "OpenWeatherMap"};
    private final int[] sel;
    private EditText city, key;
    private TextView status;
    private AlertDialog dialog;

    CityDialog(MainActivity activity, SharedPreferences prefs, SettingsView look, Handler main, Runnable refreshIfShown) {
        this.activity = activity;
        this.prefs = prefs;
        this.look = look;
        this.main = main;
        this.refreshIfShown = refreshIfShown;
        sel = new int[]{Math.max(0, Arrays.asList(RayWeather.PROVIDERS).indexOf(prefs.getString("ray_weather_provider", "openmeteo")))};
    }

    void show() {
        dialog = new AlertDialog.Builder(activity).setTitle(t("Weather", "Meteo")).setView(form())
                .setPositiveButton(t("Save", "Salva"), null).setNegativeButton(t("Cancel", "Annulla"), null).create();
        activity.show(dialog);
        // set here, not in the builder: that one would close the dialog before the city is checked
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { save(); }
        });
        city.requestFocus();
    }

    private LinearLayout form() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, 0, pad, pad / 2);
        city = new EditText(activity);
        city.setSingleLine(true);
        city.setImeOptions(EditorInfo.IME_ACTION_DONE);
        look.field(city); // after setSingleLine, which drops the minimum height
        city.setText(prefs.getString("ray_weather_city", ""));
        final Button provider = look.field(new Button(activity));
        key = new EditText(activity);
        key.setSingleLine(true);
        key.setImeOptions(EditorInfo.IME_ACTION_DONE);
        key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        look.field(key);
        final TextView keyCaption = look.caption(t("API key (empty keeps the saved one)", "Chiave API (vuota = tieni quella salvata)"));
        final TextView credit = look.caption(t("Weather data by Open-Meteo.com (CC BY 4.0)", "Dati meteo di Open-Meteo.com (CC BY 4.0)"));
        final Runnable sync = new Runnable() {
            @Override public void run() {
                provider.setText("‹  " + names[sel[0]] + "  ›");
                key.setVisibility(sel[0] == 0 ? View.GONE : View.VISIBLE);
                keyCaption.setVisibility(key.getVisibility());
                credit.setVisibility(sel[0] == 0 ? View.VISIBLE : View.GONE); // asked by the licence of its data
            }
        };
        sync.run();
        provider.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                sel[0] = (sel[0] + 1) % names.length;
                sync.run();
            }
        });
        provider.setOnKeyListener(new View.OnKeyListener() { // two services: left and right both switch
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
                if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) v.performClick();
                return true;
            }
        });
        status = look.caption("");
        status.setTextColor(city.getTextColors());
        status.setVisibility(View.GONE);
        TextView cityCaption = look.caption(t("City", "Città"));
        cityCaption.setLabelFor(id(city));
        keyCaption.setLabelFor(id(key));
        for (View v : new View[]{cityCaption, city, look.caption(t("Weather service", "Servizio meteo")), provider, credit, keyCaption, key, status})
            box.addView(v, new LinearLayout.LayoutParams(-1, -2));
        return box;
    }

    private static int id(View v) {
        v.setId(View.generateViewId());
        return v.getId();
    }

    /** Stays open until the service knows the city, so a typo can be corrected. */
    private void save() {
        final String c = city.getText().toString(), k = key.getText().toString(), p = RayWeather.PROVIDERS[sel[0]];
        final android.content.Context app = activity.getApplicationContext();
        final Button button = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        button.setEnabled(false);
        status.setText(t("One moment…", "Un momento…"));
        status.setVisibility(View.VISIBLE);
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = RayLauncherActivity.applyWeather(app, c, p, k);
                main.post(new Runnable() {
                    @Override public void run() {
                        refreshIfShown.run();
                        if (activity.isDestroyed() || !dialog.isShowing()) return;
                        if (ok) { dialog.dismiss(); return; }
                        button.setEnabled(true);
                        status.setText(sel[0] == 0 ? t("City not found, or no connection", "Città non trovata o connessione assente")
                                : t("City not found, wrong key or no connection", "Città non trovata, chiave errata o connessione assente"));
                        status.announceForAccessibility(status.getText());
                    }
                });
            }
        }, "weather-set").start();
    }
}
