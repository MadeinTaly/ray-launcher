package dev.raylauncher;

import android.graphics.drawable.Drawable;

final class AppEntry implements Comparable<AppEntry> {
    final String packageName;
    final String name;
    final Drawable icon;
    final Drawable banner;
    final int flags;
    final int category;
    AppEntry(String packageName, String name, Drawable icon, Drawable banner, int flags, int category) {
        this.category = category;
        this.packageName = packageName;
        this.name = name;
        this.icon = icon;
        this.banner = banner;
        this.flags = flags;
    }
    @Override public int compareTo(AppEntry other) { return name.compareToIgnoreCase(other.name); }
}
