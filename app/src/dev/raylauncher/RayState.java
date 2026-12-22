package dev.raylauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The JSON the phone gets about the home: apps, theme, media, weather, pointer. */
final class RayState {
    private RayState() { }

    static JSONObject build(Context context) {
        JSONObject result = new JSONObject();
        RayLauncherActivity activity = RayLauncherActivity.active;
        SharedPreferences prefs = context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE);
        JSONArray list = appList(context);
        try {
            result.put("device", Build.MODEL).put("manufacturer", Build.MANUFACTURER)
                    .put("active", activity != null).put("apps", list)
                    .put("focusedPackage", prefs.getString("ray_focused", ""))
                    .put("lastLaunchedPackage", prefs.getString("ray_launched", ""))
                    .put("foregroundKnown", true);
            String foreground = RayMedia.foreground(context);
            result.put("foregroundPackage", foreground).put("media", RayMedia.state(context, foreground));
            putTheme(result, context, prefs);
            result.put("vpn", RayVpn.state(context));
            result.put("music", RayAmbient.enabled(context)).put("musicPlaying", RayAmbient.isPlaying());
            // never the API key: only what the phone needs to show
            result.put("weather", RayWeather.cached(context)).put("weatherConsent", RayWeather.consent(context)).put("weatherCity", prefs.getString("ray_weather_city", ""))
                    .put("weatherProvider", prefs.getString("ray_weather_provider", "openmeteo"));
            putControl(result, context, activity);
        } catch (JSONException ignored) { }
        return result;
    }

    private static JSONArray appList(Context context) {
        JSONArray list = new JSONArray();
        java.util.Set<String> hidden = AppCatalog.hidden(context);
        for (AppEntry app : AppCatalog.cached) {
            if (hidden.contains(app.packageName)) continue;
            try { list.put(new JSONObject().put("package", app.packageName).put("name", app.name)); }
            catch (JSONException ignored) { }
        }
        return list;
    }

    private static void putTheme(JSONObject result, Context context, SharedPreferences prefs) throws JSONException {
        JSONObject theme = new JSONObject()
                .put("color", prefs.getString("ray_theme_color", "#24dcff"))
                .put("style", prefs.getString("ray_theme_style", "glass"))
                .put("skin", RayLauncherActivity.current(context))
                .put("remoteSkin", prefs.getString("ray_remote_skin", "match"))
                .put("daynight", RayDayNight.mode(context))
                .put("isDay", RayDayNight.isDay(context));
        result.put("theme", theme);
        theme.put("skins", skins(context));
    }

    private static JSONArray skins(Context context) throws JSONException {
        JSONArray skins = new JSONArray();
        for (RaySkin s : RaySkin.list(context))
            skins.put(new JSONObject().put("id", s.id).put("name", new JSONObject().put("it", s.title(true)).put("en", s.title(false)))
                    .put("accent", String.format("#%06x", s.forMode(RayDayNight.isDay(context)).accent & 0xffffff)).put("hasRemote", s.hasRemote).put("user", s.user));
        return skins;
    }

    private static void putControl(JSONObject result, Context context, RayLauncherActivity activity) throws JSONException {
        JSONObject control = RayGlobalControl.state(context);
        result.put("rootChecked", control.optBoolean("rootChecked"))
                .put("rootAvailable", control.optBoolean("rootAvailable"))
                .put("globalInput", control.optBoolean("globalInput"))
                .put("motionPointer", control.optBoolean("motionPointer"))
                .put("pointerActive", control.optBoolean("pointerActive")
                        || activity != null && activity.pointer != null
                        && activity.pointer.getVisibility() == View.VISIBLE);
    }
}
