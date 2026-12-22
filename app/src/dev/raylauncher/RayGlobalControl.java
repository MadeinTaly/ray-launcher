package dev.raylauncher;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class RayGlobalControl {
    private static final Object LOCK = new Object();
    private static final Object SHELL_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static Context app;
    private static WindowManager wm;
    private static volatile PointerOverlay pointer;
    private static Context pointerOwner;
    private static boolean pointerFailed;
    private static boolean probeStarted;
    private static boolean rootChecked;
    private static boolean rootAvailable;
    private static boolean shellReady;
    private static int generation;
    private static String helper;
    private static Process shell;
    private static BufferedWriter shellInput;
    private static LinkedBlockingQueue<String> shellOutput;
    private static int commandId;
    private static volatile float x = .5f;
    private static volatile float y = .5f;

    /** Pixels a hidden pointer must travel to show again: any move, or a deliberate one while the arrow keys are in use. */
    static final int WAKE_PX = 2, WAKE_AFTER_KEY_PX = 96;
    static volatile int wakePx = WAKE_PX;

    private RayGlobalControl() { }

    static boolean move(Context context, double nx, double ny, boolean forceWake) {
        if (Double.isNaN(nx) || Double.isInfinite(nx) || Double.isNaN(ny) || Double.isInfinite(ny)
                || nx < 0 || nx > 1 || ny < 0 || ny > 1) return false;
        synchronized (LOCK) {
            initialize(context);
            x = (float) nx;
            y = (float) ny;
        }
        if (Looper.myLooper() != Looper.getMainLooper()) return false;
        return showPointer(forceWake);
    }

    /** Current pointer position, normalized 0..1 (the one move() last stored). */
    static float x() { return x; }
    static float y() { return y; }

    /** Render thread: store the position and draw it on the overlay. False when the overlay isn't ready (caller falls back to the UI thread). */
    static boolean glide(float nx, float ny) {
        x = nx;
        y = ny;
        PointerOverlay p = pointer;
        return p != null && p.draw(nx, ny, false);
    }

    static boolean injectKey(Context context, int keyCode) {
        int linuxCode = keyCode;
        if (!allowedKey(linuxCode)) return false;
        if (keyCode >= 85) { // media keys reach the active session through the audio service, no permission needed
            android.media.AudioManager am = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode));
                am.dispatchMediaKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode));
                return true;
            }
        }
        if (globalAction(keyCode)) return true;
        if (RayAdb.key(context, keyCode)) return true; // Full access: works over any app on any Android version
        initialize(context);
        return runRootCommand("keyevent " + linuxCode);
    }

    /**
     * Back and Home through RAY's accessibility service, and on Android 13+ the D-pad too (GLOBAL_ACTION_DPAD_*):
     * the remote then works over other apps without root.
     */
    static boolean globalAction(int keyCode) {
        DimAccessibilityService a11y = DimAccessibilityService.instance;
        if (a11y == null) return false;
        int action = keyCode == 4 ? 1 : keyCode == 3 ? 2 : 0; // GLOBAL_ACTION_BACK, GLOBAL_ACTION_HOME
        if (Build.VERSION.SDK_INT >= 33) {
            if (keyCode == 19) action = 16;      // GLOBAL_ACTION_DPAD_UP
            else if (keyCode == 20) action = 17; // DPAD_DOWN
            else if (keyCode == 21) action = 18; // DPAD_LEFT
            else if (keyCode == 22) action = 19; // DPAD_RIGHT
            else if (keyCode == 23) action = 20; // DPAD_CENTER
        }
        return action != 0 && a11y.performGlobalAction(action);
    }

    static boolean tap(Context context) {
        initialize(context);
        android.util.DisplayMetrics screen = new android.util.DisplayMetrics(); // the whole screen, as the arrow's window, bars included
        ((android.view.WindowManager) context.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(screen);
        int width = screen.widthPixels, height = screen.heightPixels, px, py;
        synchronized (LOCK) {
            px = Math.max(0, Math.min(width - 1, Math.round(x * width)));
            py = Math.max(0, Math.min(height - 1, Math.round(y * height)));
        }
        DimAccessibilityService a11y = DimAccessibilityService.instance;
        if (a11y != null && a11y.tap(px, py)) return true;
        if (RayAdb.tap(context, px, py)) return true;
        return runRootCommand("tap " + px + " " + py);
    }

    /** An arrow key takes the focus over: the hand that presses it must not bring the pointer, and its focus, back. */
    static void arrowKey() {
        wakePx = WAKE_AFTER_KEY_PX;
        hidePointer();
    }

    /** UI thread: the arrow is on screen, over the apps or inside the home. */
    static boolean pointerShown() {
        PointerOverlay p = pointer;
        RayLauncherActivity a = RayLauncherActivity.active;
        return p != null && p.shown || a != null && a.pointer != null && a.pointer.getVisibility() == android.view.View.VISIBLE;
    }

    static void hidePointer() {
        Runnable hide = new Runnable() {
            @Override public void run() {
                synchronized (LOCK) {
                    if (pointer != null) pointer.hide();
                }
                RayLauncherActivity a = RayLauncherActivity.active;
                if (a != null && a.pointer != null) a.pointer.hide();
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) hide.run(); else MAIN.post(hide);
    }

    static JSONObject state(Context context) {
        initialize(context);
        boolean overlayAllowed = DimAccessibilityService.instance != null
                || Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context);
        boolean active;
        boolean root, checked, ready, failed;
        synchronized (LOCK) {
            active = pointer != null && pointer.shown;
            root = rootAvailable;
            checked = rootChecked;
            ready = shellReady;
            failed = pointerFailed;
        }
        JSONObject result = new JSONObject();
        try {
            result.put("rootChecked", checked).put("rootAvailable", root)
                    .put("globalInput", ready).put("motionPointer", overlayAllowed && !failed)
                    .put("pointerActive", active);
        } catch (JSONException ignored) { }
        return result;
    }

    static int controlTier(Context context) {
        JSONObject state = state(context);
        return state.optBoolean("globalInput") && state.optBoolean("motionPointer") ? 2 : 0;
    }

    static void shutdown() {
        final int token;
        Process oldShell;
        synchronized (LOCK) {
            generation++;
            token = generation;
            probeStarted = false;
            rootChecked = false;
            rootAvailable = false;
            shellReady = false;
            oldShell = shell;
            shell = null;
            shellInput = null;
            shellOutput = null;
        }
        closeProcess(oldShell);
        Runnable remove = new Runnable() {
            @Override public void run() {
                synchronized (LOCK) {
                    if (token != generation || pointer == null) return;
                    try { wm.removeView(pointer); } catch (RuntimeException ignored) { }
                    pointer = null;
                    pointerOwner = null;
                    wm = null;
                    pointerFailed = false;
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) remove.run(); else MAIN.post(remove);
    }

    private static void initialize(Context context) {
        synchronized (LOCK) {
            if (app == null) app = context.getApplicationContext();
            if (!probeStarted) {
                probeStarted = true;
                final int token = generation;
                Thread probe = new Thread(new Runnable() {
                    @Override public void run() { probeRoot(token); }
                }, "ray-root-probe");
                probe.setDaemon(true);
                probe.start();
            }
        }
    }

    static void accessibilityChanged() {
        synchronized (LOCK) {
            if (pointer != null && pointerOwner != app && pointerOwner != DimAccessibilityService.instance) {
                pointer.hide();
                try { wm.removeView(pointer); } catch (RuntimeException ignored) { }
                pointer = null;
                pointerOwner = null;
                wm = null;
            }
            pointerFailed = false;
        }
        RaySocket.stateChanged();
    }

    private static long overlayAt;
    private static volatile boolean overlayOk;

    /** canDrawOverlays costs ~10 ms here: first answer is synchronous, later refreshes run off the UI thread. */
    private static boolean overlayAllowed() {
        long now = android.os.SystemClock.uptimeMillis();
        if (overlayAt == 0) {
            overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(app);
            overlayAt = now;
        } else if (now - overlayAt > 2000) {
            overlayAt = now;
            new Thread(new Runnable() {
                @Override public void run() { overlayOk = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(app); }
            }, "ray-overlay-check").start();
        }
        return overlayOk;
    }

    private static boolean showPointer(boolean forceWake) {
        synchronized (LOCK) {
            Context owner = DimAccessibilityService.instance;
            boolean accessibility = owner != null;
            if (!accessibility) {
                if (!overlayAllowed()) return false;
                owner = app;
            }
            if (pointer != null && pointerOwner != owner) {
                pointer.hide();
                try { wm.removeView(pointer); } catch (RuntimeException ignored) { }
                pointer = null;
            }
            if (pointer == null && !addPointer(owner, accessibility)) return false;
            pointer.draw(x, y, forceWake);
            return true;
        }
    }

    /** Caller holds LOCK. */
    private static boolean addPointer(Context owner, boolean accessibility) {
        PointerOverlay created = new PointerOverlay(owner);
        wm = (WindowManager) owner.getSystemService(Context.WINDOW_SERVICE);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                -1, -1, accessibility ? 2032 : Build.VERSION.SDK_INT >= 26 ? 2038 : 2003,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.alpha = Compat.maxObscuringOpacity(app);
        try {
            wm.addView(created, lp);
            pointer = created;
            pointerOwner = owner;
            pointerFailed = false;
            return true;
        } catch (RuntimeException e) {
            pointerFailed = true;
            return false;
        }
    }

    private static void probeRoot(final int token) {
        boolean available = false;
        String[] candidates = {"/system/xbin/su"};
        for (String candidate : candidates) {
            available = probeCandidate(candidate);
            if (available) {
                synchronized (LOCK) { if (token == generation) helper = candidate; }
                break;
            }
        }
        synchronized (LOCK) {
            if (token != generation) return;
            rootChecked = true;
            rootAvailable = available;
            if (!available) return;
        }
        startRootShell(token);
    }

    /** True when `candidate 0 sh -c "id -u"` answers 0 within 1.5 s. */
    private static boolean probeCandidate(String candidate) {
        boolean available = false;
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(candidate, "0", "sh", "-c", "id -u");
            process = builder.redirectErrorStream(true).start();
            final BufferedReader output = new BufferedReader(new InputStreamReader(process.getInputStream()));
            final String[] line = new String[1];
            Thread reader = new Thread(new Runnable() {
                @Override public void run() {
                    try { line[0] = output.readLine(); } catch (IOException ignored) { }
                }
            }, "ray-root-probe-output");
            reader.setDaemon(true);
            reader.start();
            long deadline = System.currentTimeMillis() + 1500;
            while (System.currentTimeMillis() < deadline) {
                try {
                    int exit = process.exitValue();
                    reader.join(250);
                    available = exit == 0 && "0".equals(line[0]);
                    break;
                } catch (IllegalThreadStateException e) {
                    Thread.sleep(20);
                }
            }
        } catch (Exception ignored) {
        } finally {
            closeProcess(process);
        }
        return available;
    }

    private static void startRootShell(int token) {
        Process process = null;
        try {
            String executable;
            synchronized (LOCK) { executable = helper; }
            if (executable == null) return;
            ProcessBuilder builder = new ProcessBuilder(executable, "0", "sh");
            process = builder.redirectErrorStream(true).start();
            final LinkedBlockingQueue<String> output = startOutputReader(process);
            BufferedWriter input = new BufferedWriter(new OutputStreamWriter(process.getOutputStream()));
            synchronized (LOCK) {
                if (token != generation) { closeProcess(process); return; }
                shell = process;
                shellInput = input;
                shellOutput = output;
            }
            if (execute("if [ \"$(id -u)\" = 0 ]; then echo __RAY_ROOT_READY__; fi", "__RAY_ROOT_READY__")) {
                synchronized (LOCK) { if (token == generation) shellReady = true; }
                RaySocket.stateChanged();
            } else {
                synchronized (LOCK) {
                    if (shell == process) { shell = null; shellInput = null; shellOutput = null; }
                }
                closeProcess(process);
            }
        } catch (Exception ignored) {
            closeProcess(process);
        }
    }

    private static LinkedBlockingQueue<String> startOutputReader(Process process) {
        final LinkedBlockingQueue<String> output = new LinkedBlockingQueue<String>();
        final BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
        Thread readThread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String line;
                    while ((line = reader.readLine()) != null) output.offer(line);
                } catch (IOException ignored) { }
            }
        }, "ray-root-shell-output");
        readThread.setDaemon(true);
        readThread.start();
        return output;
    }

    private static boolean runRootCommand(String command) {
        synchronized (LOCK) { if (!shellReady) return false; }
        int id;
        synchronized (LOCK) { id = ++commandId; }
        String marker = "__RAY_DONE_" + id + "__";
        return execute("input " + command + " >/dev/null 2>&1 && echo " + marker + " || echo " + marker + "_ERROR", marker);
    }

    private static boolean execute(String command, String marker) {
        synchronized (SHELL_LOCK) {
            BufferedWriter input;
            LinkedBlockingQueue<String> output;
            synchronized (LOCK) {
                input = shellInput;
                output = shellOutput;
            }
            if (input == null || output == null) return false;
            try {
                input.write(command);
                input.newLine();
                input.flush();
                long deadline = System.currentTimeMillis() + 2500;
                while (System.currentTimeMillis() < deadline) {
                    String line = output.poll(100, TimeUnit.MILLISECONDS);
                    if (marker.equals(line)) return true;
                    if ((marker + "_ERROR").equals(line)) return false;
                }
            } catch (Exception ignored) { }
            Process failed;
            synchronized (LOCK) {
                generation++;
                shellReady = false;
                rootAvailable = false;
                rootChecked = false;
                probeStarted = false;
                failed = shell;
                shell = null;
                shellInput = null;
                shellOutput = null;
            }
            closeProcess(failed);
            return false;
        }
    }

    private static boolean allowedKey(int code) {
        return code == 3 || code == 4 || code == 19 || code == 20 || code == 21 || code == 22
                || code == 23 || code == 82 || code == 85 || code == 86 || code == 87 || code == 88 || code == 89 || code == 90;
    }

    private static void closeProcess(Process process) {
        if (process == null) return;
        try { process.getOutputStream().close(); } catch (IOException ignored) { }
        process.destroy();
    }

    /**
     * Full-screen, touch-less container; the arrow is a small child moved with setTranslationX/Y, so a move is a
     * RenderNode property change: no layout, no display-list re-record, no redraw of the launcher under it.
     */
    static final class Pointer extends android.widget.FrameLayout {
        private final PointerArrow arrow;
        private float anchorX, anchorY;
        private boolean positioned;
        private final Runnable idle = new Runnable() {
            @Override public void run() {
                setVisibility(INVISIBLE);
                RaySocket.stateChanged();
            }
        };
        Pointer(Context context) {
            super(context);
            float d = getResources().getDisplayMetrics().density;
            arrow = new PointerArrow(context, d);
            addView(arrow, new LayoutParams(Math.round(48 * d), Math.round(48 * d)));
            setWillNotDraw(true);
            setVisibility(INVISIBLE);
        }
        void setPosition(float x, float y, boolean forceWake) {
            int width = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
            int height = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
            float dx = (x - anchorX) * width, dy = (y - anchorY) * height;
            int wake = getVisibility() == VISIBLE ? WAKE_PX : wakePx;
            if (!positioned || forceWake || dx * dx + dy * dy > wake * wake) {
                positioned = true;
                wakePx = WAKE_PX;
                anchorX = x;
                anchorY = y;
                setVisibility(VISIBLE);
                MAIN.removeCallbacks(idle);
                MAIN.postDelayed(idle, 2000);
            }
            arrow.setTranslationX(x * (width - 1) - arrow.hot);
            arrow.setTranslationY(y * (height - 1) - arrow.hot);
        }
        void hide() {
            MAIN.removeCallbacks(idle);
            setVisibility(INVISIBLE);
            anchorX = x();
            anchorY = y();
        }
        @Override protected void onDetachedFromWindow() {
            MAIN.removeCallbacks(idle);
            super.onDetachedFromWindow();
        }
    }
}
