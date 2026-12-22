package dev.raylauncher;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** The commands a phone sends to the home ({"type": "theme.set", ...}); each group returns whether it was accepted. */
final class RayCommands {
    private RayCommands() { }

    static JSONObject run(Context context, JSONObject command) {
        RayLauncherActivity activity = RayLauncherActivity.active;
        if (command == null) return response(false);
        String type = command.optString("type", "");
        boolean ok;
        if ("theme.set".equals(type)) ok = themeSet(context, command);
        else if ("music.set".equals(type)) ok = musicSet(context, command);
        else if ("vpn.open".equals(type)) ok = RayVpn.open(context, command.optString("package", ""));
        else if ("weather.consent".equals(type)) ok = weatherConsent(context, command, activity);
        else if ("weather.set".equals(type)) ok = RayLauncherActivity.applyWeather(context, command.optString("city", ""), command.optString("provider", "openmeteo"), command.optString("key", ""));
        else if ("launcher.home".equals(type)) ok = launcherHome(context, activity);
        else if ("app.launch".equals(type)) ok = appLaunch(context, command);
        else if ("remote.key".equals(type)) ok = remoteKey(command, activity);
        else if ("remote.pointer".equals(type) || "remote.motion".equals(type)) ok = remotePointer(context, command, type, activity);
        else ok = false;
        return response(ok);
    }

    private static JSONObject response(boolean ok) {
        JSONObject result = new JSONObject();
        try { result.put("ok", ok); } catch (JSONException ignored) { }
        return result;
    }

    private static boolean themeSet(Context context, JSONObject command) {
        boolean hasColor = command.has("color"), hasStyle = command.has("style");
        if (command.has("daynight")) {
            String m = command.optString("daynight");
            if (!m.equals("auto") && !m.equals("day") && !m.equals("night")) return false;
            RayLauncherActivity.setDayNight(context, m);
            if (!command.has("skin") && !command.has("remoteSkin") && !hasColor && !hasStyle) return true;
        }
        if (command.has("remoteSkin")) {
            if (!RayLauncherActivity.setRemoteSkin(context, command.optString("remoteSkin"))) return false;
            if (!command.has("skin") && !hasColor && !hasStyle) return true;
        }
        if (command.has("skin")) {
            if (!RayLauncherActivity.setSkin(context, command.optString("skin"))) return false;
            if (!hasColor && !hasStyle) return true;
        }
        if (!hasColor && !hasStyle) return false;
        return saveLook(context, command, hasColor, hasStyle);
    }

    /** Validates then saves the accent colour and the style; nothing is saved if either is bad. */
    private static boolean saveLook(Context context, JSONObject command, boolean hasColor, boolean hasStyle) {
        String color = null, style = null;
        if (hasColor) {
            Object value = command.opt("color");
            if (!(value instanceof String)) return false;
            color = (String) value;
            if (!color.matches("#[0-9a-fA-F]{6}")) return false;
        }
        if (hasStyle) {
            Object value = command.opt("style");
            if (!(value instanceof String)) return false;
            style = (String) value;
            if (!(style.equals("glass") || style.equals("metal") || style.equals("glow") || style.equals("plain")
                    || style.equals("flood") || style.equals("horror"))) return false;
        }
        SharedPreferences prefs = context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        if (color != null) editor.putString("ray_theme_color", color);
        if (style != null) editor.putString("ray_theme_style", style);
        editor.apply();
        return true;
    }

    private static boolean musicSet(Context context, JSONObject command) {
        if (!(command.opt("on") instanceof Boolean)) return false;
        RayLauncherActivity.setMusic(context, command.optBoolean("on"));
        return true;
    }

    private static boolean weatherConsent(Context context, JSONObject command, RayLauncherActivity activity) {
        RayWeather.setConsent(context, command.optBoolean("accepted"));
        if (activity != null) activity.main.post(activity.weatherUpdate);
        RaySocket.stateChanged();
        return true;
    }

    private static boolean launcherHome(Context context, RayLauncherActivity activity) {
        if (activity != null) activity.requestHome();
        else context.startActivity(new Intent(context, RayLauncherActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        return true;
    }

    private static boolean appLaunch(Context context, JSONObject command) {
        String pkg = command.optString("package", "");
        boolean installed = false;
        for (AppEntry app : AppCatalog.cached) if (app.packageName.equals(pkg)) installed = true;
        return installed && RayLauncherActivity.launchPackage(context, pkg);
    }

    private static boolean remoteKey(JSONObject command, RayLauncherActivity activity) {
        if (activity == null) return false;
        int code = keyCode(command.optString("key", ""));
        if (code == 0) return false;
        // OK with the pointer on screen is a click: the focus follows the pointer with a delay, or is somewhere else
        boolean click = code == KeyEvent.KEYCODE_DPAD_CENTER && RayGlobalControl.pointerShown();
        if (click) activity.focusAt(RayGlobalControl.x(), RayGlobalControl.y());
        if (code == KeyEvent.KEYCODE_HOME) {
            activity.requestHome();
        } else if (code == KeyEvent.KEYCODE_MENU) {
            if (activity.showingDialog != null) activity.showingDialog.dismiss();
            activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        } else if (activity.showingDialog != null && activity.showingDialog.isShowing()) {
            AlertDialog dialog = activity.showingDialog;
            if (code == KeyEvent.KEYCODE_BACK) dialog.cancel();
            else if (click) tap(dialog.getWindow().getDecorView()); // outside it: a click on nothing
            else press(dialog, dialog.getWindow(), code);
        }
        else press(activity, activity.getWindow(), code);
        return true;
    }

    /** The system moves the focus only for keys from its own input queue: for these the arrows have to do it here. */
    private static void press(Window.Callback target, Window window, int code) {
        boolean used = target.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        target.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        int dir = code == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP : code == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                : code == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : code == KeyEvent.KEYCODE_DPAD_RIGHT ? View.FOCUS_RIGHT : 0;
        if (used || dir == 0) return;
        View from = window.getCurrentFocus(), to = from == null ? window.getDecorView() : from.focusSearch(dir);
        if (to != null) to.requestFocus(dir);
    }

    /** A touch where the pointer is: the rows of a dialog's list cannot be focused one by one. False outside the window. */
    static boolean tap(View window) {
        android.util.DisplayMetrics screen = window.getResources().getDisplayMetrics();
        int[] at = new int[2];
        window.getLocationOnScreen(at);
        float x = RayGlobalControl.x() * screen.widthPixels - at[0], y = RayGlobalControl.y() * screen.heightPixels - at[1];
        if (x < 0 || y < 0 || x >= window.getWidth() || y >= window.getHeight()) return false;
        long now = android.os.SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent touch = MotionEvent.obtain(now, now, action, x, y, 0);
            window.dispatchTouchEvent(touch);
            touch.recycle();
        }
        return true;
    }

    /** 0 for an unknown key. */
    private static int keyCode(String name) {
        String key = name.toUpperCase(Locale.ROOT);
        if (key.startsWith("DPAD_")) key = key.substring(5);
        return "UP".equals(key) ? KeyEvent.KEYCODE_DPAD_UP : "DOWN".equals(key) ? KeyEvent.KEYCODE_DPAD_DOWN
                : "LEFT".equals(key) ? KeyEvent.KEYCODE_DPAD_LEFT : "RIGHT".equals(key) ? KeyEvent.KEYCODE_DPAD_RIGHT
                : "BACK".equals(key) ? KeyEvent.KEYCODE_BACK : "HOME".equals(key) ? KeyEvent.KEYCODE_HOME
                : "OK".equals(key) || "ENTER".equals(key) ? KeyEvent.KEYCODE_DPAD_CENTER
                : "MENU".equals(key) ? KeyEvent.KEYCODE_MENU : 0;
    }

    private static boolean remotePointer(Context context, JSONObject command, String type, RayLauncherActivity activity) {
        if (command.has("visible") && !command.optBoolean("visible")) {
            RayGlobalControl.hidePointer();
            return true;
        }
        double x = command.optDouble("x", -1), y = command.optDouble("y", -1);
        if (!(x >= 0 && x <= 1 && y >= 0 && y <= 1)) return false;
        boolean forceWake = "remote.pointer".equals(type);
        boolean overlay = RayGlobalControl.move(context, x, y, forceWake);
        if (activity != null) {
            if (!command.optBoolean("nofocus")) activity.focusAt(x, y); // nothing to focus there: the pointer moves all the same
            if (overlay) activity.pointer.hide();
            else activity.pointer.setPosition((float) x, (float) y, forceWake);
        } else if (!overlay) return false;
        return true;
    }
}
