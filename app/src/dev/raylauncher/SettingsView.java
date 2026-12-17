package dev.raylauncher;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import dev.raylauncher.MainActivity.Row;
import dev.raylauncher.MainActivity.Section;

import java.util.ArrayList;
import java.util.List;

/** The look of the TV settings screen: sections on the left, rows on the right, in the colours of the active skin. */
final class SettingsView {
    private final Context context;
    private final float unit;
    private final ArrayList<TextView> sectionViews = new ArrayList<>();
    private final ArrayList<View> rowViews = new ArrayList<>();
    private RaySkin skin;
    private int text, muted, ring, fill, strong;
    private FrameLayout root;
    private LinearLayout left, rows;
    private ScrollView scroll;

    SettingsView(Context context, float unit) {
        this.context = context;
        this.unit = unit;
    }

    View build(int width) {
        root = new FrameLayout(context);
        LinearLayout page = new LinearLayout(context);
        page.setOrientation(LinearLayout.HORIZONTAL);
        int px = Math.round(72 * unit), py = Math.round(48 * unit);
        page.setPadding(px, py, px, py);
        left = new LinearLayout(context);
        left.setOrientation(LinearLayout.VERTICAL);
        page.addView(left, new LinearLayout.LayoutParams(Math.round(width * .30f) - px, -1));
        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, 0, 0, Math.round(24 * unit));
        scroll.addView(rows, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, -1, 1f);
        rightLp.leftMargin = Math.round(40 * unit);
        page.addView(scroll, rightLp);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    void applySkin(RaySkin skin) {
        this.skin = skin;
        text = skin.textColor;
        muted = skin.mutedColor;
        ring = skin.ring;
        fill = skin.panelFill;
        strong = skin.panelStrong;
        int surface = skin.surface | 0xff000000; // a light text needs a dark page and the other way round
        int bg = skin.light == dark(surface) ? (skin.light ? 0xfff5f1e9 : 0xff0a0a0c) : surface;
        root.setBackgroundColor(bg);
    }

    void fillSections(List<Section> sections) {
        left.removeAllViews();
        sectionViews.clear();
        android.graphics.Typeface head = "cinema".equals(skin.layout) ? Fonts.display(context, 400) : Fonts.serif();
        for (Section s : sections) {
            TextView v = label(s.name, 24, text);
            v.setTypeface(head);
            v.setGravity(Gravity.CENTER_VERTICAL);
            v.setMinHeight(Math.round(64 * unit));
            v.setPadding(Math.round(20 * unit), 0, Math.round(12 * unit), 0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = Math.round(8 * unit);
            left.addView(v, lp);
            sectionViews.add(v);
        }
    }

    /** Returns the scroll position to restore after the layout. */
    int fillRows(List<Row> list, boolean resetScroll) {
        int keep = resetScroll ? 0 : scroll.getScrollY();
        rows.removeAllViews();
        rowViews.clear();
        for (Row r : list) {
            View v = rowView(r);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = Math.round(8 * unit);
            rows.addView(v, lp);
            rowViews.add(v);
        }
        Fonts.apply(rows);
        return keep;
    }

    void scrollLater(final int y, final Runnable then) {
        scroll.post(new Runnable() {
            @Override public void run() {
                scroll.scrollTo(0, y);
                then.run();
            }
        });
    }

    private GradientDrawable box(int color, boolean outline) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(skin.cardRadius * unit);
        if (outline) g.setStroke(Math.round(3 * unit), ring);
        return g;
    }

    private static boolean dark(int c) {
        return Color.red(c) + Color.green(c) + Color.blue(c) < 384;
    }

    private TextView label(String s, float size, int color) {
        TextView v = new TextView(context);
        v.setText(s);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, size * unit);
        v.setTextColor(color);
        return v;
    }

    private View rowView(Row r) {
        LinearLayout v = new LinearLayout(context);
        v.setOrientation(LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setMinimumHeight(Math.round(64 * unit));
        v.setPadding(Math.round(20 * unit), Math.round(10 * unit), Math.round(20 * unit), Math.round(10 * unit));
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.addView(label(r.label, 22, text));
        if (r.sub != null) {
            TextView sub = label(r.sub, 18, muted);
            sub.setPadding(0, Math.round(4 * unit), 0, 0);
            column.addView(sub);
        }
        v.addView(column, new LinearLayout.LayoutParams(0, -2, 1f));
        if (r.frac >= 0) addSlider(v, r.frac);
        if (!r.value.isEmpty()) {
            TextView value = label(r.value, 22, muted);
            value.setGravity(Gravity.END);
            value.setPadding(Math.round(24 * unit), 0, 0, 0);
            v.addView(value, new LinearLayout.LayoutParams(-2, -2));
        }
        return v;
    }

    private void addSlider(LinearLayout v, float frac) {
        int w = Math.round(240 * unit), h = Math.round(8 * unit);
        FrameLayout bar = new FrameLayout(context);
        GradientDrawable track = new GradientDrawable();
        track.setColor((muted & 0x00ffffff) | 0x66000000);
        track.setCornerRadius(h / 2f);
        bar.setBackground(track);
        View done = new View(context);
        GradientDrawable on = new GradientDrawable();
        on.setColor(ring);
        on.setCornerRadius(h / 2f);
        done.setBackground(on);
        bar.addView(done, new FrameLayout.LayoutParams(Math.max(h, Math.round(w * frac)), h));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.leftMargin = Math.round(24 * unit);
        v.addView(bar, lp);
    }

    /** Selection look only (nothing is rebuilt): the focused row or section gets the ring. */
    void paintSelection(int sec, int row, boolean inRows) {
        for (int i = 0; i < sectionViews.size(); i++) {
            boolean on = i == sec;
            TextView v = sectionViews.get(i);
            v.setTextColor(on ? text : muted);
            v.setBackground(on ? box(strong, !inRows) : null);
        }
        for (int i = 0; i < rowViews.size(); i++) {
            boolean on = inRows && i == row;
            rowViews.get(i).setBackground(box(on ? strong : fill, on));
        }
    }

    /** Keeps the focused row inside the visible part of the list. */
    void reveal(int row, boolean inRows) {
        if (!inRows || row >= rowViews.size()) return;
        View v = rowViews.get(row);
        int margin = Math.round(24 * unit), y = scroll.getScrollY(), h = scroll.getHeight();
        if (v.getTop() - margin < y) scroll.scrollTo(0, Math.max(0, v.getTop() - margin));
        else if (h > 0 && v.getBottom() + margin > y + h) scroll.scrollTo(0, v.getBottom() + margin - h);
    }
}
