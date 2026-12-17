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
    private volatile long lastDraw;
    private final Runnable idle = new Runnable() {
        @Override public void run() {
            long left = lastDraw + 2000 - android.os.SystemClock.uptimeMillis();
            if (left > 0) { MAIN.postDelayed(this, left); return; }
            hide();
            RaySocket.stateChanged();
        }
    };
    PointerOverlay(Context context) {
        super(context);
        arrow = new PointerArrow(context, getResources().getDisplayMetrics().density);
        setZOrderOnTop(true);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        getHolder().addCallback(this);
    }
    /** Any thread. Draws the arrow at the normalized position; a sleeping pointer wakes on a move over 2 px or wake. */
    synchronized boolean draw(float x, float y, boolean wake) {
        if (!ready) return false;
        if (!shown) {
            float dx = (x - anchorX) * w, dy = (y - anchorY) * h;
            if (!wake && dx * dx + dy * dy <= 4) return true; // NaN anchor: first time always shows
            anchorX = x;
            anchorY = y;
            shown = true;
            MAIN.removeCallbacks(idle);
            MAIN.postDelayed(idle, 2000);
        }
        lastDraw = android.os.SystemClock.uptimeMillis();
        paint(x, y);
        return true;
    }
    synchronized void hide() {
        if (!shown) return;
        shown = false;
        if (ready) paint(-1, -1);
    }
    private void paint(float x, float y) { // caller holds the lock
        lastX = x;
        lastY = y;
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
