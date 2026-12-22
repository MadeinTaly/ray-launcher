package dev.raylauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The installed apps of the home: scanned off the UI thread, ordered, and published to the companion app list. */
final class AppCatalog {
    private static final int HOME_APPS = 12;
    private static final java.util.regex.Pattern MEDIA_APP = java.util.regex.Pattern.compile("(?i)netflix|primevideo|amazon\\.avod|amazon\\.firetv\\.youtube|youtube|smarttube|kodi|xbmc|cloudstream|plex|stremio|disney|vlc|dazn|pluto|raiplay|infinity");

    private static final java.util.regex.Pattern MUSIC_APP = java.util.regex.Pattern.compile("(?i)music|spotify|deezer|tidal|soundcloud|radio");

    static volatile List<AppEntry> cached = Collections.emptyList();

    final ArrayList<AppEntry> apps = new ArrayList<>();
    private final RayLauncherActivity activity;
    private final ExecutorService appLoader = Executors.newSingleThreadExecutor();
    private int appsGeneration;
    private boolean appsLoaded;
    /** Package scan and icon loading run off the UI thread; a newer call drops the older result. */
    private volatile List<String> recentlyUsed = Collections.emptyList();
    private volatile Set<String> searchable = Collections.emptySet();

    AppCatalog(RayLauncherActivity activity) { this.activity = activity; }

    boolean isSearchable(String packageName) { return searchable.contains(packageName); }

    /** A pending result is dropped. */
    void cancel() { appsGeneration++; }

    void shutdown() { appLoader.shutdownNow(); }

    AppEntry find(String packageName) {
        for (AppEntry app : apps) if (app.packageName.equals(packageName)) return app;
        return null;
    }

    /** Apps kept out of the home, the drawer and the phone; the drawer lists them in their own section. */
    static Set<String> hidden(Context context) {
        return new HashSet<>(context.getSharedPreferences(DimService.PREFS, Context.MODE_PRIVATE).getStringSet("ray_hidden", Collections.<String>emptySet()));
    }

    /** "all", then the kinds of app installed here (only when there are at least two), then "hidden" if any. */
    List<String> sections() {
        ArrayList<String> out = new ArrayList<>();
        for (String s : new String[]{"video", "games", "music", "other"}) for (AppEntry a : apps) if (inSection(a, s)) { out.add(s); break; }
        if (out.size() < 2) out.clear();
        out.add(0, "all");
        for (AppEntry a : apps) if (inSection(a, "hidden")) { out.add("hidden"); break; }
        return out;
    }

    boolean inSection(AppEntry app, String section) {
        boolean hidden = hidden(activity).contains(app.packageName);
        if (hidden || section.equals("hidden")) return hidden && section.equals("hidden");
        return section.equals("all") || section.equals(kind(app));
    }

    private static String kind(AppEntry a) {
        if (a.category == ApplicationInfo.CATEGORY_GAME || (a.flags & ApplicationInfo.FLAG_IS_GAME) != 0) return "games";
        if (a.category == ApplicationInfo.CATEGORY_AUDIO || MUSIC_APP.matcher(a.packageName).find()) return "music";
        return a.category == ApplicationInfo.CATEGORY_VIDEO || MEDIA_APP.matcher(a.packageName).find() ? "video" : "other";
    }

    void refresh() {
        final int gen = ++appsGeneration;
        if (!appsLoaded && apps.isEmpty() && !cached.isEmpty()) apply(cached);
        try {
            appLoader.execute(new Runnable() {
                @Override public void run() {
                    final ArrayList<AppEntry> loaded;
                    try {
                        loaded = scan();
                    } catch (RuntimeException failed) {
                        return;
                    }
                    activity.main.post(new Runnable() {
                        @Override public void run() {
                            if (gen == appsGeneration && !activity.isFinishing() && !activity.isDestroyed()) {
                                appsLoaded = true;
                                apply(loaded);
                            }
                        }
                    });
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException destroyed) { }
    }

    private ArrayList<AppEntry> scan() {
        final ArrayList<AppEntry> loaded = new ArrayList<>();
        PackageManager pm = activity.getPackageManager();
        Set<String> seen = new HashSet<>();
        addApps(pm, new Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.LEANBACK_LAUNCHER"), seen, loaded);
        addApps(pm, new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), seen, loaded);
        if (RayDemo.on(activity)) {
            loaded.clear();
            for (int i = 0; i < RayDemo.APPS.length; i++) {
                Drawable art = RayDemo.app(i);
                loaded.add(new AppEntry("demo.app" + i, RayDemo.APPS[i], art, art, 0, -1));
            }
        } else Collections.sort(loaded);
        // binder calls, slow on a TV box: done here, the home only reads the results
        recentlyUsed = usedRecently();
        HashSet<String> canSearch = new HashSet<>();
        for (AppEntry a : loaded) if (RayDemo.on(activity) || RayMedia.canSearch(activity, a.packageName)) canSearch.add(a.packageName);
        searchable = canSearch;
        return loaded;
    }

    private void apply(List<AppEntry> sorted) {
        sorted = new ArrayList<>(sorted);
        activity.focusedApp = null;
        apps.clear();
        apps.addAll(sorted);
        String recent = activity.prefs.getString("ray_recent", "");
        if (!recent.isEmpty()) {
            ArrayList<AppEntry> ordered = new ArrayList<>();
            for (String name : recent.split("\\n")) for (AppEntry app : sorted) if (app.packageName.equals(name)) ordered.add(app);
            for (AppEntry app : sorted) if (!ordered.contains(app)) ordered.add(app);
            apps.clear();
            apps.addAll(ordered);
        }
        // published after the recent-first ordering: the companion app list reads this
        cached = Collections.unmodifiableList(new ArrayList<>(apps));
        activity.updateRows();
        activity.loadWatchHistory();
    }

    /** The app row: pinned, then by last use (usage access if granted, else launches from RAY); All apps last. */
    List<Object> homeApps() {
        java.util.LinkedHashSet<String> order = new java.util.LinkedHashSet<>();
        for (String p : activity.prefs.getString("ray_pinned", "").split("\\n")) if (!p.isEmpty()) order.add(p);
        order.addAll(recentlyUsed);
        for (String p : activity.prefs.getString("ray_recent", "").split("\\n")) if (!p.isEmpty()) order.add(p);
        Set<String> hidden = hidden(activity);
        ArrayList<Object> out = new ArrayList<>();
        for (String p : order) { AppEntry a = find(p); if (a != null && !hidden.contains(p) && out.size() < HOME_APPS) out.add(a); }
        // a new TV: never an empty home, and what people watch before the utilities
        ArrayList<AppEntry> ranked = new ArrayList<>(apps);
        Collections.sort(ranked, new java.util.Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) { return Integer.compare(firstRank(a), firstRank(b)); }
        });
        for (AppEntry a : ranked) if (out.size() < 8 && !out.contains(a) && !hidden.contains(a.packageName)) out.add(a);
        out.add("ph:apps");
        return out;
    }

    private static int firstRank(AppEntry a) {
        if (a.category == ApplicationInfo.CATEGORY_VIDEO || MEDIA_APP.matcher(a.packageName).find()) return 0;
        return a.banner != null ? 1 : 2;
    }

    /** Packages used in the last 30 days, most recent first; empty without usage access. */
    private List<String> usedRecently() {
        ArrayList<String> out = new ArrayList<>();
        try {
            android.app.usage.UsageStatsManager u = (android.app.usage.UsageStatsManager) activity.getSystemService(Context.USAGE_STATS_SERVICE);
            long now = System.currentTimeMillis();
            List<android.app.usage.UsageStats> stats = u.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_BEST, now - 30L * 86400000L, now);
            Collections.sort(stats, new java.util.Comparator<android.app.usage.UsageStats>() {
                @Override public int compare(android.app.usage.UsageStats a, android.app.usage.UsageStats b) { return Long.compare(b.getLastTimeUsed(), a.getLastTimeUsed()); }
            });
            for (android.app.usage.UsageStats st : stats)
                if (st.getTotalTimeInForeground() > 0 && !st.getPackageName().equals(activity.getPackageName()) && !out.contains(st.getPackageName())) out.add(st.getPackageName());
        } catch (RuntimeException unavailable) { }
        return out;
    }

    private void addApps(PackageManager pm, Intent query, Set<String> seen, List<AppEntry> out) {
        for (ResolveInfo item : pm.queryIntentActivities(query, 0)) {
            if (item.activityInfo == null) continue;
            String pkg = item.activityInfo.packageName;
            if (pkg == null || pkg.equals(activity.getPackageName()) || !seen.add(pkg)) continue;
            try {
                Drawable banner = null;
                try { banner = item.activityInfo.loadBanner(pm); } catch (RuntimeException ignored) { }
                if (banner == null) {
                    try { banner = pm.getApplicationBanner(item.activityInfo.applicationInfo); }
                    catch (RuntimeException ignored) { }
                }
                CharSequence label = item.loadLabel(pm);
                out.add(new AppEntry(pkg, label == null ? pkg : label.toString(),
                        shrink(item.loadIcon(pm), 256), shrink(banner, 640), item.activityInfo.applicationInfo.flags,
                        item.activityInfo.applicationInfo.category));
            } catch (RuntimeException | OutOfMemoryError broken) {
                seen.remove(pkg);
            }
        }
    }

    /** Oversized artwork is redrawn small: the scene layer repaints it up to 25 times a second. */
    private Drawable shrink(Drawable drawable, int max) {
        if (drawable == null) return null;
        int w = drawable.getIntrinsicWidth(), h = drawable.getIntrinsicHeight();
        if (w <= 0 || h <= 0 || w <= max && h <= max) return drawable;
        try {
            float scale = (float) max / Math.max(w, h);
            Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            drawable.setBounds(0, 0, bitmap.getWidth(), bitmap.getHeight());
            drawable.draw(canvas);
            return new android.graphics.drawable.BitmapDrawable(activity.getResources(), bitmap);
        } catch (RuntimeException | OutOfMemoryError tooBig) {
            return null;
        }
    }
}
