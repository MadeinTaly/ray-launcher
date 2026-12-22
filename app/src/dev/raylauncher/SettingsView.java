package dev.raylauncher;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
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
    private int text, muted, ring, fill, strong, page;
    private FrameLayout root;
    private LinearLayout left, rows;
    private ScrollView scroll;

    SettingsView(Context context, float unit) {
        this.context = context;
        this.unit = unit;
    }

    View build(int width) {
        root = new FrameLayout(context);
        LinearLayout columns = new LinearLayout(context);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        int px = Math.round(72 * unit), py = Math.round(48 * unit);
        columns.setPadding(px, py, px, py);
        left = new LinearLayout(context);
        left.setOrientation(LinearLayout.VERTICAL);
        columns.addView(left, new LinearLayout.LayoutParams(Math.round(width * .30f) - px, -1));
        scroll = new ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false);
        scroll.setVerticalFadingEdgeEnabled(true); // the only sign that the list goes on
        scroll.setFadingEdgeLength(Math.round(56 * unit));
        rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        rows.setPadding(0, 0, 0, Math.round(24 * unit));
        scroll.addView(rows, new FrameLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, -1, 1f);
        rightLp.leftMargin = Math.round(40 * unit);
        columns.addView(scroll, rightLp);
        root.addView(columns, new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    void applySkin(RaySkin skin) {
        this.skin = skin;
        text = skin.textColor;
        muted = skin.mutedColor;
        ring = skin.ring;
        // the cinema panels are glass made for a wallpaper: on a plain page they would not show
        fill = "cinema".equals(skin.layout) ? (text & 0x00ffffff) | 0x14000000 : skin.panelFill;
        strong = skin.panelStrong;
        page = page(skin);
        root.setBackgroundColor(page);
    }

    private static int page(RaySkin skin) {
        int surface = "cinema".equals(skin.layout) ? 0xff07101c : skin.surface | 0xff000000;
        return skin.light == dark(surface) ? (skin.light ? 0xfff5f1e9 : 0xff0a0a0c) : surface; // light text needs a dark page, and the other way round
    }

    /** The home's typeface for heads in this skin. */
    private Typeface head() {
        return skin.cubeA != 0 ? Fonts.chakra(context) : "cinema".equals(skin.layout) ? Fonts.display(context, 500) : Fonts.serif();
    }

    void fillSections(List<Section> sections) {
        left.removeAllViews();
        sectionViews.clear();
        TextView title = label(MainActivity.t("Settings", "Impostazioni"), 36, text);
        title.setTypeface(head());
        title.setPadding(Math.round(20 * unit), 0, 0, Math.round(20 * unit));
        left.addView(title);
        for (Section s : sections) {
            TextView v = label(s.name, 24, text);
            v.setTypeface(Fonts.regular(context));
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
            if (r.gap) lp.topMargin = Math.round(20 * unit);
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

    private static GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radius);
        return g;
    }

    private GradientDrawable box(int color, boolean outline) {
        GradientDrawable g = round(color, skin.cardRadius * unit);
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
            sub.setTag("sub");
            sub.setPadding(0, Math.round(4 * unit), 0, 0);
            column.addView(sub);
        }
        v.addView(column, new LinearLayout.LayoutParams(0, -2, 1f));
        v.setContentDescription(r.label + ", " + r.value);
        if (r.chips != null) for (RaySkin s : r.chips) addChip(v, s);
        if (r.frac >= 0) addSlider(v, r.frac, r.tint == 0 ? ring : r.tint);
        if (r.on != null) addSwitch(v, r.on);
        else {
            String shown = r.kind == 'c' ? "‹  " + r.value + "  ›" : r.kind == 'o' ? r.value + "   ›" : r.value;
            TextView value = label(shown.trim(), 22, muted);
            value.setTag("value");
            value.setGravity(Gravity.END);
            value.setPadding(Math.round(24 * unit), 0, 0, 0);
            // a fixed width keeps the bars of the sliders in line
            v.addView(value, new LinearLayout.LayoutParams(r.frac >= 0 ? Math.round(108 * unit) : -2, -2));
        }
        return v;
    }

    private void addSwitch(LinearLayout v, boolean on) {
        int w = Math.round(60 * unit), h = Math.round(32 * unit), knob = Math.round(24 * unit), edge = (h - knob) / 2;
        FrameLayout track = new FrameLayout(context);
        GradientDrawable g = round(on ? ring : 0, h / 2f);
        if (!on) g.setStroke(Math.round(2 * unit), muted);
        track.setBackground(g);
        View dot = new View(context);
        dot.setBackground(round(on ? skin.focusInk() : muted, knob / 2f));
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(knob, knob, Gravity.CENTER_VERTICAL | (on ? Gravity.RIGHT : Gravity.LEFT));
        at.leftMargin = at.rightMargin = edge;
        track.addView(dot, at);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.leftMargin = Math.round(24 * unit);
        v.addView(track, lp);
    }

    /** A skin in small: its page and its focus colour; the one in use has a frame. */
    private void addChip(LinearLayout v, RaySkin s) {
        int w = Math.round(52 * unit), h = Math.round(32 * unit), dot = Math.round(12 * unit);
        FrameLayout chip = new FrameLayout(context);
        boolean current = s.id.equals(skin.id);
        GradientDrawable g = round(page(s), Math.min(s.cardRadius, 10) * unit);
        g.setStroke(Math.round((current ? 3 : 1) * unit), current ? text : muted);
        chip.setBackground(g);
        View accent = new View(context);
        accent.setBackground(round(s.ring, dot / 2f));
        chip.addView(accent, new FrameLayout.LayoutParams(dot, dot, Gravity.CENTER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.leftMargin = Math.round(10 * unit);
        v.addView(chip, lp);
    }

    private void addSlider(LinearLayout v, float frac, int color) {
        int w = Math.round(240 * unit), h = Math.round(8 * unit), knob = Math.round(20 * unit), x = Math.round((w - knob) * frac);
        FrameLayout bar = new FrameLayout(context);
        View track = new View(context), done = new View(context), dot = new View(context);
        track.setBackground(round((muted & 0x00ffffff) | 0x66000000, h / 2f));
        done.setBackground(round(color, h / 2f));
        dot.setBackground(round(text, knob / 2f));
        bar.addView(track, new FrameLayout.LayoutParams(w, h, Gravity.CENTER_VERTICAL));
        bar.addView(done, new FrameLayout.LayoutParams(x + knob / 2, h, Gravity.CENTER_VERTICAL));
        FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(knob, knob);
        at.leftMargin = x;
        bar.addView(dot, at);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, knob);
        lp.leftMargin = Math.round(24 * unit);
        v.addView(bar, lp);
    }

    /** Selection look only (nothing is rebuilt): the focused row or section gets the ring. */
    void paintSelection(int sec, int row, boolean inRows) {
        for (int i = 0; i < sectionViews.size(); i++) {
            boolean on = i == sec;
            TextView v = sectionViews.get(i);
            v.setTextColor(on ? text : muted);
            v.setBackground(on ? box(inRows ? fill : strong, !inRows) : null);
            if (on && !inRows) v.announceForAccessibility(v.getText());
        }
        for (int i = 0; i < rowViews.size(); i++) {
            boolean on = inRows && i == row;
            View v = rowViews.get(i);
            v.setBackground(box(on ? strong : fill, on));
            TextView value = v.findViewWithTag("value"), sub = v.findViewWithTag("sub");
            if (value != null) value.setTextColor(on ? text : muted);
            if (sub != null) sub.setTextColor(on ? text : muted);
            if (on) v.announceForAccessibility(v.getContentDescription());
        }
    }

    /** Index of the row, or of the section, at a point of the screen; -1 for none. */
    int rowAt(int x, int y) { return at(rowViews, x, y); }

    int sectionAt(int x, int y) { return at(sectionViews, x, y); }

    private static int at(List<? extends View> views, int x, int y) {
        android.graphics.Rect r = new android.graphics.Rect();
        for (int i = 0; i < views.size(); i++) if (views.get(i).getGlobalVisibleRect(r) && r.contains(x, y)) return i;
        return -1;
    }

    /** Keeps the focused row in view with its neighbour, clear of the faded edge. */
    void reveal(int row, boolean inRows) {
        if (!inRows || row >= rowViews.size()) return;
        View v = rowViews.get(row);
        int margin = Math.round(72 * unit), y = scroll.getScrollY(), h = scroll.getHeight();
        if (v.getTop() - margin < y) scroll.scrollTo(0, Math.max(0, v.getTop() - margin));
        else if (h > 0 && v.getBottom() + margin > y + h) scroll.scrollTo(0, v.getBottom() + margin - h);
    }

    // ---- Dialogs ----

    /** A text field or button of a dialog form, in the look of the rows. */
    <T extends TextView> T field(T v) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * unit);
        v.setTextColor(text);
        v.setHintTextColor(muted);
        v.setAllCaps(false);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setMinHeight(Math.round(60 * unit));
        v.setBackground(focusable(fill));
        v.setPadding(Math.round(20 * unit), 0, Math.round(20 * unit), 0);
        return v;
    }

    TextView caption(String s) {
        TextView v = label(s, 18, muted);
        v.setPadding(0, Math.round(16 * unit), 0, Math.round(6 * unit));
        return v;
    }

    private StateListDrawable focusable(int idle) {
        StateListDrawable d = new StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, box(strong, true));
        d.addState(new int[0], box(idle, false));
        return d;
    }

    /** After show(): the platform dialog in the colours of the skin. */
    void styleDialog(AlertDialog d) {
        GradientDrawable panel = round(page, skin.cardRadius * unit);
        panel.setStroke(Math.max(1, Math.round(1.5f * unit)), (muted & 0x00ffffff) | 0x66000000);
        d.getWindow().setBackgroundDrawable(panel);
        View decor = d.getWindow().getDecorView();
        Fonts.apply(decor);
        TextView title = decor.findViewById(context.getResources().getIdentifier("alertTitle", "id", "android"));
        if (title != null) {
            title.setTypeface(head());
            title.setTextColor(text);
            title.setTextSize(TypedValue.COMPLEX_UNIT_PX, 28 * unit);
        }
        TextView message = decor.findViewById(android.R.id.message);
        if (message != null) {
            message.setTextColor(text);
            message.setTextSize(TypedValue.COMPLEX_UNIT_PX, 22 * unit);
        }
        for (int which : new int[]{AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = d.getButton(which);
            if (b == null) continue;
            field(b).setGravity(Gravity.CENTER);
            b.setBackground(focusable(0));
            b.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}}, new int[]{muted, text}));
        }
    }
}
