package dev.raylauncher;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.view.View;
import android.view.WindowManager;

/** The full-screen, click-through window of the DimService filter: added, recoloured and removed on the main thread. */
final class DimOverlay {
    private static final int TYPE_ACCESSIBILITY_OVERLAY = 2032;
    private static final int TYPE_APPLICATION_OVERLAY = 2038; // API 26 constant, not in the API 23 stubs
    private static final float MAX_FILTER_ALPHA = 0.65f; // opacity of the filter at red=100

    private final Context context;
    private View view;
    private WindowManager viewWm;
    private boolean viewAccessibility;
    volatile boolean clamped;
    /** The overlay could not be added: the "Display over other apps" permission is missing. */
    volatile boolean blocked;

    DimOverlay(Context context) {
        this.context = context;
    }

    boolean visible() {
        return view != null;
    }

    /**
     * Warm filter layer with a black (dimming) layer drawn on top of it, merged into one ARGB colour.
     * Dimming on top also darkens the filter itself, so low brightness does not leave an orange haze.
     */
    static int overlayColor(int red, int bright, int temp) {
        int tint = colorFromTemperature(temp);
        float tintA = red / 100f * MAX_FILTER_ALPHA;
        float dimA = (100 - bright) / 100f;
        float a = 1f - (1f - dimA) * (1f - tintA);
        if (a <= 0f) return Color.TRANSPARENT;
        float k = tintA * (1f - dimA) / a; // share of the filter colour in the merged colour, the rest is black
        return Color.argb(Math.round(a * 255),
                Math.round(Color.red(tint) * k),
                Math.round(Color.green(tint) * k),
                Math.round(Color.blue(tint) * k));
    }

    /**
     * Black body colour for a temperature in kelvin, after Tanner Helland's well known curve fit
     * (https://tannerhelland.com/2012/09/18/convert-temperature-rgb-algorithm-code.html).
     */
    static int colorFromTemperature(int kelvin) {
        double t = kelvin / 100.0;
        double r = t <= 66 ? 255 : 329.698727446 * Math.pow(t - 60, -0.1332047592);
        double g = t <= 66 ? 99.4708025861 * Math.log(t) - 161.1195681661
                : 288.1221695283 * Math.pow(t - 60, -0.0755148492);
        double b = t >= 66 ? 255 : t <= 19 ? 0 : 138.5177312231 * Math.log(t - 10) - 305.0447927307;
        return Color.rgb(channel(r), channel(g), channel(b));
    }

    private static int channel(double v) {
        return (int) Math.round(Math.max(0, Math.min(255, v)));
    }

    void show(int color) {
        DimAccessibilityService svc = DimAccessibilityService.instance;
        boolean acc = svc != null;
        if (view != null && viewAccessibility != acc) remove();
        float maxAlpha = 1f;
        clamped = false;
        if (!acc && Build.VERSION.SDK_INT >= 31) {
            maxAlpha = Compat.maxObscuringOpacity(context);
            color = fitObscuringLimit(color, maxAlpha);
        }
        if (view == null) add(svc, acc, color, maxAlpha); else view.setBackgroundColor(color);
    }

    private int fitObscuringLimit(int color, float maxAlpha) {
        float desired = Color.alpha(color) / 255f;
        if (desired > maxAlpha) {
            clamped = true;
            color = Color.argb(Math.round(Math.min(1f, desired / maxAlpha) * 255),
                    Color.red(color), Color.green(color), Color.blue(color));
        } else if (maxAlpha > 0f) {
            color = Color.argb(Math.round(desired / maxAlpha * 255),
                    Color.red(color), Color.green(color), Color.blue(color));
        }
        return color;
    }

    private void add(DimAccessibilityService svc, boolean acc, int color, float maxAlpha) {
        view = new View(context);
        viewAccessibility = acc;
        viewWm = acc ? (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE)
                : context.getSystemService(WindowManager.class);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                acc ? TYPE_ACCESSIBILITY_OVERLAY : TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.alpha = maxAlpha;
        view.setBackgroundColor(color);
        try {
            viewWm.addView(view, lp);
            blocked = false;
        } catch (RuntimeException e) {
            // no "Display over other apps" permission (BadTokenException / SecurityException): do not crash,
            // report it in the state; the next change tries again
            view = null;
            blocked = true;
        }
    }

    void remove() {
        if (view != null) {
            try {
                viewWm.removeView(view);
            } catch (IllegalArgumentException e) {
                // the accessibility window is already gone with its service
            }
            view = null;
        }
    }
}
