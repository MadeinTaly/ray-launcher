package dev.raylauncher;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

import java.util.HashMap;

/** The look of an app card derived from its artwork: stage picture, dominant colour, "has no usable banner". */
final class AppArt {
    private final RaySkin skin;
    private final HashMap<String, Bitmap> blurCache = new HashMap<>();
    private final HashMap<String, Integer> tints = new HashMap<>();
    private final HashMap<String, Boolean> blanks = new HashMap<>();

    AppArt(RaySkin skin) { this.skin = skin; }

    static int mix(int a, int b, float t) {
        return Color.rgb(Math.round(Color.red(a) * (1 - t) + Color.red(b) * t),
                Math.round(Color.green(a) * (1 - t) + Color.green(b) * t), Math.round(Color.blue(a) * (1 - t) + Color.blue(b) * t));
    }

    /** The app's picture on the stage: its banner, or its icon on its colour. Cached per package. */
    Bitmap stageCard(AppEntry app) {
        Bitmap cached = blurCache.get(app.packageName);
        if (cached != null) return cached;
        int cw = 640, chh = 360;
        Bitmap card = Bitmap.createBitmap(cw, chh, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(card);
        c.drawColor(mix(tint(app), Color.BLACK, .35f));
        Drawable d = app.banner != null && !blank(app) ? app.banner : app.icon;
        if (d != null) drawCentered(c, d, d == app.banner, cw, chh);
        if (blurCache.size() > 6) blurCache.clear();
        blurCache.put(app.packageName, card);
        return card;
    }

    private static void drawCentered(Canvas c, Drawable d, boolean banner, int cw, int chh) {
        int dw = Math.max(1, d.getIntrinsicWidth()), dh = Math.max(1, d.getIntrinsicHeight());
        float k = banner ? Math.max((float) cw / dw, (float) chh / dh) : chh * .5f / Math.max(dw, dh);
        int bw = Math.round(dw * k), bh = Math.round(dh * k);
        Rect shared = d.copyBounds(); // the card on the row draws this same drawable
        d.setBounds((cw - bw) / 2, (chh - bh) / 2, (cw + bw) / 2, (chh + bh) / 2);
        d.draw(c);
        d.setBounds(shared);
    }

    /** A banner that is transparent or one flat colour carries no name: such an app gets the tinted card with its name. */
    boolean blank(AppEntry app) {
        Boolean cached = blanks.get(app.packageName);
        if (cached != null) return cached;
        boolean blank = false;
        try {
            Bitmap b = thumbnail(app.banner, 16, 9);
            double sum = 0, sq = 0, alpha = 0;
            for (int y = 0; y < 9; y++) for (int x = 0; x < 16; x++) {
                int p = b.getPixel(x, y);
                double l = .299 * Color.red(p) + .587 * Color.green(p) + .114 * Color.blue(p);
                sum += l; sq += l * l; alpha += Color.alpha(p);
            }
            b.recycle();
            double mean = sum / 144;
            blank = alpha / 144 < 90 || Math.sqrt(Math.max(0, sq / 144 - mean * mean)) < 10;
        } catch (RuntimeException | OutOfMemoryError ignored) { }
        blanks.put(app.packageName, blank);
        return blank;
    }

    /** Colour of an app card without banner: the icon's dominant colour, made dark (or light) enough for white text. */
    int tint(AppEntry app) {
        Integer cached = tints.get(app.packageName);
        if (cached != null) return cached;
        int out = 0xff3c4a63;
        Drawable d = app.icon != null ? app.icon : app.banner;
        if (d != null) try {
            double[] avg = weightedAverage(thumbnail(d, 16, 16));
            if (avg[3] > 0) {
                float[] hsv = new float[3];
                Color.colorToHSV(Color.rgb((int) (avg[0] / avg[3]), (int) (avg[1] / avg[3]), (int) (avg[2] / avg[3])), hsv);
                if (hsv[1] > .15f) {
                    hsv[1] = Math.max(hsv[1], .45f);
                    hsv[2] = skin.light ? Math.max(.62f, Math.min(.85f, hsv[2])) : Math.max(.42f, Math.min(.62f, hsv[2]));
                    out = Color.HSVToColor(hsv);
                }
            }
        } catch (RuntimeException | OutOfMemoryError ignored) { }
        tints.put(app.packageName, out);
        return out;
    }

    private static Bitmap thumbnail(Drawable d, int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Rect old = d.copyBounds();
        d.setBounds(0, 0, w, h);
        d.draw(new Canvas(b));
        d.setBounds(old);
        return b;
    }

    /** Saturation-weighted sum of r, g, b and the total weight; recycles the bitmap. */
    private static double[] weightedAverage(Bitmap b) {
        double r = 0, g = 0, bl = 0, wsum = 0;
        float[] hsv = new float[3];
        for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            int p = b.getPixel(x, y);
            if (Color.alpha(p) < 200) continue;
            Color.colorToHSV(p, hsv);
            double wt = hsv[1] * hsv[2] + .02;
            r += Color.red(p) * wt; g += Color.green(p) * wt; bl += Color.blue(p) * wt; wsum += wt;
        }
        b.recycle();
        return new double[]{r, g, bl, wsum};
    }
}
