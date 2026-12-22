package dev.raylauncher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;

/**
 * The window's only view: a transparent SurfaceView the arrow is drawn into by whichever thread moves it (the
 * air-mouse render thread), so a busy UI thread (focus changes, scene repaints) can no longer stall the pointer.
 */
final class PointerOverlay extends android.view.SurfaceView implements android.view.SurfaceHolder.Callback {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private final PointerArrow arrow;
    private int w, h;
    private boolean ready;
    private float anchorX = Float.NaN, anchorY, lastX, lastY;
    volatile boolean shown;
    private static final long IDLE_MS = 5000;
    private volatile long lastDraw;
    private final Runnable idle = new Runnable() {
        @Override public void run() {
            long left = lastDraw + IDLE_MS - android.os.SystemClock.uptimeMillis();
            if (left > 0) { MAIN.postDelayed(this, left); return; }
            hide();
            RaySocket.stateChanged();
        }
    };
    /** The window stays for good: only while the arrow shows may it keep the TV from sleeping. */
    private final Runnable awake = new Runnable() {
        @Override public void run() { setKeepScreenOn(shown); }
    };
    PointerOverlay(Context context) {
        super(context);
        arrow = new PointerArrow(context, getResources().getDisplayMetrics().density);
        setZOrderOnTop(true);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
    }
    /** Any thread. Draws the arrow at the normalized position; a sleeping pointer wakes on a move over wakePx or wake. */
    synchronized boolean draw(float x, float y, boolean wake) {
        if (!shown) {
            double moved = Math.hypot((x - anchorX) * w, (y - anchorY) * h);
            if (!wake && moved <= RayGlobalControl.wakePx) return ready; // NaN anchor: first time always shows
            RayGlobalControl.wakePx = RayGlobalControl.WAKE_PX;
            shown = true;
            MAIN.removeCallbacks(idle);
            MAIN.postDelayed(idle, IDLE_MS);
            MAIN.post(awake);
        }
        lastDraw = android.os.SystemClock.uptimeMillis();
        lastX = x;
        lastY = y;
        if (!ready) return false; // painted by surfaceChanged
        paint(x, y);
        return true;
    }
    synchronized void hide() {
        anchorX = RayGlobalControl.x(); // the distance that wakes it counts from where it fell asleep
        anchorY = RayGlobalControl.y();
        if (!shown) return;
        shown = false;
        MAIN.post(awake);
        if (ready) paint(-1, -1);
    }
    private void paint(float x, float y) { // caller holds the lock
        android.view.SurfaceHolder holder = getHolder();
        Canvas c;
        try { c = holder.getSurface().lockHardwareCanvas(); }
        catch (RuntimeException e) { c = holder.lockCanvas(); }
        if (c == null) return;
        c.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR); // note: whole surface; a hardware canvas has no dirty rect, GPU clear is cheap
        if (x >= 0) {
            c.save();
            c.translate(x * (w - 1) - arrow.hot, y * (h - 1) - arrow.hot);
            arrow.onDraw(c);
            c.restore();
        }
        holder.getSurface().unlockCanvasAndPost(c);
    }
    @Override public void surfaceCreated(android.view.SurfaceHolder holder) { }
    @Override public synchronized void surfaceChanged(android.view.SurfaceHolder holder, int format, int width, int height) {
        w = width;
        h = height;
        ready = true;
        paint(shown ? lastX : -1, lastY);
    }
    @Override public synchronized void surfaceDestroyed(android.view.SurfaceHolder holder) { ready = false; }
    @Override protected void onDetachedFromWindow() {
        MAIN.removeCallbacks(idle);
        super.onDetachedFromWindow();
    }
}
