package dev.raylauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.os.Handler;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.Arrays;

import static dev.raylauncher.MainActivity.t;

/** City, weather service and key, applied off the UI thread (it geocodes over the network). */
final class CityDialog {
    private final Activity activity;
    private final SharedPreferences prefs;
    private final float unit;
    private final Handler main;
    private final Runnable refreshIfShown;
    private final String[] names = {"Open-Meteo (" + t("no key", "senza chiave") + ")", "OpenWeatherMap"};
    private final int[] sel;
    private EditText city, key;

    CityDialog(Activity activity, SharedPreferences prefs, float unit, Handler main, Runnable refreshIfShown) {
        this.activity = activity;
        this.prefs = prefs;
        this.unit = unit;
        this.main = main;
        this.refreshIfShown = refreshIfShown;
        sel = new int[]{Math.max(0, Arrays.asList(RayWeather.PROVIDERS).indexOf(prefs.getString("ray_weather_provider", "openmeteo")))};
    }

    void show() {
        new AlertDialog.Builder(activity).setTitle(t("Weather", "Meteo")).setView(form())
                .setPositiveButton(t("Save", "Salva"), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        save();
                    }
                }).setNegativeButton(t("Cancel", "Annulla"), null).show();
    }

    private LinearLayout form() {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * unit);
        box.setPadding(pad, pad / 2, pad, 0);
        city = new EditText(activity);
        city.setSingleLine(true);
        city.setHint(t("City", "Città"));
        city.setText(prefs.getString("ray_weather_city", ""));
        final Button provider = new Button(activity);
        provider.setAllCaps(false);
        key = new EditText(activity);
        key.setSingleLine(true);
        key.setHint(t("API key (empty keeps the saved one)", "Chiave API (vuota = tieni quella salvata)"));
        key.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final Runnable sync = new Runnable() {
            @Override public void run() {
                provider.setText(names[sel[0]]);
                key.setVisibility(sel[0] == 0 ? View.GONE : View.VISIBLE);
            }
        };
        sync.run();
        provider.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                sel[0] = (sel[0] + 1) % names.length;
                sync.run();
            }
        });
        box.addView(city, new LinearLayout.LayoutParams(-1, -2));
        box.addView(provider, new LinearLayout.LayoutParams(-1, -2));
        box.addView(key, new LinearLayout.LayoutParams(-1, -2));
        return box;
    }

    private void save() {
        final String c = city.getText().toString(), k = key.getText().toString(), p = RayWeather.PROVIDERS[sel[0]];
        final android.content.Context app = activity.getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                final boolean ok = RayLauncherActivity.applyWeather(app, c, p, k);
                main.post(new Runnable() {
                    @Override public void run() {
                        if (!ok) Toast.makeText(app, t("Unknown city or invalid key", "Città sconosciuta o chiave non valida"), Toast.LENGTH_LONG).show();
                        refreshIfShown.run();
                    }
                });
            }
        }, "weather-set").start();
    }
}
