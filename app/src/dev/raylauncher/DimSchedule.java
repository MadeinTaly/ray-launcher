package dev.raylauncher;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** The daily/weekly schedule of DimService: stored form, JSON views and the values to show at a given moment. */
final class DimSchedule {
    private static final int MAX_SLOTS = 24;

    // Read by the server thread, so volatile.
    volatile boolean on;
    volatile String resolved = "[]"; // daily Slot[] or weekly {mon:[..],..}, normalised

    /** What the schedule wants shown now; {@code ramping} while a transition is under way (re-check sooner). */
    static final class Target {
        final int red, bright, temp;
        final boolean off, ramping;

        Target(int red, int bright, int temp, boolean off, boolean ramping) {
            this.red = red;
            this.bright = bright;
            this.temp = temp;
            this.off = off;
            this.ramping = ramping;
        }
    }

    void load(SharedPreferences prefs) {
        on = prefs.getBoolean("schedule_on", false);
        resolved = prefs.getString("schedule", "[]");
    }

    /**
     * Values of the active slot; in the last minutes of a slot (the transition, default 30 min, at most half the slot)
     * they glide towards the next slot's. Null when there is no slot or a manual change holds until the next one.
     */
    Target tick(Calendar now, SharedPreferences prefs) {
        try {
            List<JSONObject> list = new ArrayList<>();
            List<Integer> abs = new ArrayList<>();
            double[] w = locate(now, list, abs);
            if (w == null) return null;
            String key = String.valueOf(abs.get((int) w[0]));
            if (!key.equals(prefs.getString("schedule_last", null))) {
                prefs.edit().putString("schedule_last", key).remove("manual_key").apply();
            }
            if (key.equals(prefs.getString("manual_key", null))) return null;
            return blend(list.get((int) w[0]), list.get((int) w[1]), w[2], w[3], prefs.getInt("transition", 30));
        } catch (JSONException ignored) {
            return null;
        }
    }

    /** Fills the slots with their start (minutes in the period) and returns ScheduleMath.window() for now. */
    private double[] locate(Calendar now, List<JSONObject> list, List<Integer> abs) throws JSONException {
        double m = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE) + now.get(Calendar.SECOND) / 60.0;
        int period;
        double t;
        if (resolved.trim().startsWith("{")) {
            JSONObject week = new JSONObject(resolved);
            for (int d = 0; d < 7; d++) {
                JSONArray day = week.optJSONArray(ScheduleMath.WEEKDAYS[d]);
                for (int i = 0; day != null && i < day.length(); i++) {
                    list.add(day.getJSONObject(i));
                    abs.add(d * ScheduleMath.DAY + minutes(day.getJSONObject(i).optString("time")));
                }
            }
            period = ScheduleMath.WEEK;
            t = ScheduleMath.mondayIndex(now.get(Calendar.DAY_OF_WEEK)) * ScheduleMath.DAY + m;
        } else {
            JSONArray day = new JSONArray(resolved);
            for (int i = 0; i < day.length(); i++) {
                list.add(day.getJSONObject(i));
                abs.add(minutes(day.getJSONObject(i).optString("time")));
            }
            period = ScheduleMath.DAY;
            t = m;
        }
        int[] starts = new int[abs.size()];
        for (int i = 0; i < starts.length; i++) starts[i] = abs.get(i);
        return ScheduleMath.window(starts, period, t);
    }

    private static Target blend(JSONObject a, JSONObject b, double elapsed, double length, int transition) {
        double f = ScheduleMath.rampFraction(elapsed, length, transition);
        boolean aOn = a.optBoolean("on", true), bOn = b.optBoolean("on", true);
        // an "off" slot blends as a neutral picture (no filter, full brightness)
        int r = (int) Math.round(lerp(aOn ? a.optInt("red") : 0, bOn ? b.optInt("red") : 0, f));
        int br = (int) Math.round(lerp(aOn ? a.optInt("bright", 100) : 100, bOn ? b.optInt("bright", 100) : 100, f));
        int tp = (int) Math.round(lerp(a.optInt("temp", DimService.DEFAULT_TEMP), b.optInt("temp", DimService.DEFAULT_TEMP), f));
        boolean o = !(aOn || (bOn && f > 0));
        return new Target(r, br, tp, o, elapsed <= Math.min(transition, length / 2) + 1);
    }

    private static double lerp(double a, double b, double f) {
        return a + (b - a) * f;
    }

    /** A manual change while the schedule is on holds until the next slot starts. */
    static void holdManual(SharedPreferences prefs) {
        if (prefs.getBoolean("schedule_on", false)) prefs.edit().putString("manual_key", prefs.getString("schedule_last", "")).apply();
    }

    /**
     * Validates and stores the schedule, then applies the slot active now. Body: {"enabled", "resolved", "value"}
     * as sent by the schedule editor (resolved = daily Slot[] or weekly {mon:[..],..}); the older {"slots":[..]}
     * form is still accepted.
     */
    static void storeSchedule(SharedPreferences prefs, boolean enabled, JSONObject body) {
        Object resolved = body.opt("resolved");
        if (resolved == null) resolved = body.opt("slots");
        String normalised;
        boolean any;
        if (resolved instanceof JSONObject) {
            JSONObject week = new JSONObject();
            any = false;
            for (String d : ScheduleMath.WEEKDAYS) {
                JSONArray day = cleanSlots(((JSONObject) resolved).optJSONArray(d));
                any |= day.length() > 0;
                try {
                    week.put(d, day);
                } catch (JSONException ignored) {
                }
            }
            normalised = week.toString();
        } else {
            JSONArray day = cleanSlots(resolved instanceof JSONArray ? (JSONArray) resolved : new JSONArray());
            any = day.length() > 0;
            normalised = day.toString();
        }
        if (body.has("transition")) prefs.edit().putInt("transition", DimService.clamp(body.optInt("transition", 30), 0, 240)).apply();
        Object value = body.opt("value");
        String raw = value instanceof JSONArray || value instanceof JSONObject ? value.toString() : normalised;
        if (raw.length() > 65536) raw = normalised;
        prefs.edit().putBoolean("schedule_on", enabled && any).putString("schedule", normalised)
                .putString("schedule_value", raw).remove("schedule_last").apply();
    }

    /**
     * Keeps only well-formed slots, with values clamped to their ranges. Accepts both the flat form
     * {time,on,red,bright,temp} and the nested form {time,model,label,values:{on,red,bright,temp}}.
     */
    private static JSONArray cleanSlots(JSONArray slots) {
        JSONArray clean = new JSONArray();
        for (int i = 0; slots != null && i < slots.length() && clean.length() < MAX_SLOTS; i++) {
            JSONObject s = slots.optJSONObject(i);
            if (s == null || minutes(s.optString("time")) < 0) continue;
            JSONObject v = s.optJSONObject("values");
            if (v == null) v = s;
            String model = s.optString("model");
            boolean on = v.has("on") ? v.optBoolean("on", true) : s.optBoolean("on", !"off".equals(model));
            try {
                clean.put(new JSONObject()
                        .put("time", s.optString("time"))
                        .put("on", on)
                        .put("red", DimService.clamp(v.optInt("red", 0), 0, 100))
                        .put("bright", DimService.clamp(v.optInt("bright", 100), 5, 100))
                        .put("temp", DimService.clamp(v.optInt("temp", DimService.DEFAULT_TEMP), 1000, 6500))
                        .put("model", shortText(model, 24))
                        .put("label", shortText(s.optString("label"), 40)));
            } catch (JSONException ignored) {
            }
        }
        return clean;
    }

    /**
     * Today's slots for the TV timeline. Weekly: today's own slots, starting with the slot carried over from the
     * previous days when today does not start at 00:00 (marked "carry").
     */
    static String todaySlots(String resolved) {
        if (resolved == null || !resolved.trim().startsWith("{")) return resolved == null ? "[]" : resolved;
        try {
            JSONObject week = new JSONObject(resolved);
            int today = ScheduleMath.mondayIndex(Calendar.getInstance().get(Calendar.DAY_OF_WEEK));
            JSONArray own = week.optJSONArray(ScheduleMath.WEEKDAYS[today]);
            if (own == null) own = new JSONArray();
            int[][] starts = weekStarts(week);
            int[] carried = ScheduleMath.activeWeekly(starts, today, 0);
            JSONArray out = new JSONArray();
            boolean startsAtDayStart = false;
            for (int i = 0; i < own.length(); i++) {
                if (minutes(own.getJSONObject(i).optString("time")) == 0) startsAtDayStart = true;
            }
            if (carried != null && !startsAtDayStart && !(carried[0] == today)) {
                JSONObject c = new JSONObject(week.getJSONArray(ScheduleMath.WEEKDAYS[carried[0]])
                        .getJSONObject(carried[1]).toString());
                c.put("time", "00:00").put("carry", true);
                out.put(c);
            }
            for (int i = 0; i < own.length(); i++) out.put(own.getJSONObject(i));
            return out.toString();
        } catch (JSONException e) {
            return "[]";
        }
    }

    private static int[][] weekStarts(JSONObject week) throws JSONException {
        int[][] starts = new int[7][];
        for (int d = 0; d < 7; d++) {
            JSONArray day = week.optJSONArray(ScheduleMath.WEEKDAYS[d]);
            starts[d] = new int[day == null ? 0 : day.length()];
            for (int i = 0; i < starts[d].length; i++) starts[d][i] = minutes(day.getJSONObject(i).optString("time"));
        }
        return starts;
    }

    static String scheduleJson(SharedPreferences p) {
        try {
            String r = p.getString("schedule", "[]");
            JSONObject o = new JSONObject().put("enabled", p.getBoolean("schedule_on", false));
            String v = p.getString("schedule_value", r).trim();
            o.put("value", v.startsWith("{") ? new JSONObject(v) : new JSONArray(v));
            r = r.trim();
            o.put("resolved", r.startsWith("{") ? new JSONObject(r) : new JSONArray(r));
            o.put("slots", r.startsWith("{") ? new JSONArray() : new JSONArray(r)); // older clients
            o.put("transition", p.getInt("transition", 30));
            return o.toString();
        } catch (JSONException e) {
            return "{\"enabled\":false,\"value\":[],\"resolved\":[],\"slots\":[]}";
        }
    }

    private static String shortText(String s, int max) {
        s = s == null ? "" : s.replaceAll("[\\p{Cntrl}<>]", "");
        return s.length() > max ? s.substring(0, max) : s;
    }

    private static int minutes(String hhmm) {
        return ScheduleMath.minutes(hhmm);
    }
}
