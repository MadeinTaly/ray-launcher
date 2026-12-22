package dev.raylauncher;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.webkit.WebView;

import org.json.JSONException;
import org.json.JSONObject;

/** The phone's air mouse: gyroscope (or rotation vector) turned into pointer movement for the TV. */
final class PhoneAirMouse implements SensorEventListener {
    private final Activity activity;
    private final SharedPreferences prefs;
    private final Handler main;
    private final WebView web;
    private final float[] rotation = new float[9];
    private final float[] orientation = new float[3];
    private final SensorManager sensors;
    private final Sensor rotationSensor;
    private final Sensor gyroSensor;
    private final Sensor accelSensor;
    private boolean sensorRunning, failed;
    private volatile boolean calibrated;
    private volatile RayMotionMath.Integrator integrator = new RayMotionMath.Integrator(); // sensor thread only, once started
    private final RayMotionMath.Hold hold = new RayMotionMath.Hold();
    private RayPointerSender udp;
    private android.os.HandlerThread sensorThread;
    private Handler sensorHandler;
    private volatile double movedX, movedY;
    private volatile long sensorEvents;
    boolean enabled;
    volatile int sens = 100;

    PhoneAirMouse(Activity activity, SharedPreferences prefs, Handler main, WebView web) {
        this.activity = activity;
        this.prefs = prefs;
        this.main = main;
        this.web = web;
        sensors = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
        // air mouse: raw gyroscope; the game rotation vector (no magnetometer) only when there is no gyroscope
        rotationSensor = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR);
        gyroSensor = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        accelSensor = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
    }

    boolean available() {
        return !failed && (rotationSensor != null || gyroSensor != null);
    }

    boolean canStart() {
        return enabled && sensors != null && !sensorRunning;
    }

    /** The pointer is sent to the given TV (null: nowhere). */
    void start(JSONObject device) {
        stop();
        integrator = new RayMotionMath.Integrator(); // the phone may be held another way than last time
        hold.clear();
        sens = Math.max(1, Math.min(400, prefs.getInt("ray_motion_sensitivity", 100)));
        if (device != null) {
            udp = new RayPointerSender(device.optString("host"), device.optString("key"), new RayPointerSender.Fallback() {
                @Override public void send(final int dx, final int dy) {
                    main.post(new Runnable() { @Override public void run() {
                        web.evaluateJavascript("window.RayNativeDelta&&window.RayNativeDelta(" + dx + "," + dy + ")", null);
                    } });
                }
            });
            udp.start();
        }
        // own thread at the sensor's full rate: a busy UI thread (WebView) can no longer delay or batch the samples
        sensorThread = new android.os.HandlerThread("ray-sensor", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY);
        sensorThread.start();
        sensorHandler = new Handler(sensorThread.getLooper());
        final int fastest = SensorManager.SENSOR_DELAY_FASTEST;
        if (gyroSensor != null) {
            sensorRunning = sensors.registerListener(this, gyroSensor, fastest, sensorHandler);
            if (accelSensor != null) sensors.registerListener(this, accelSensor, SensorManager.SENSOR_DELAY_GAME, sensorHandler);
        } else if (rotationSensor != null) sensorRunning = sensors.registerListener(this, rotationSensor, fastest, sensorHandler);
        calibrated = false;
        if (!sensorRunning) { stop(); failed = true; return; }
        activity.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    void stop() {
        activity.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (sensors != null) sensors.unregisterListener(this);
        sensorRunning = failed = false;
        if (sensorThread != null) { sensorThread.quitSafely(); sensorThread = null; }
        if (udp != null) { udp.stop(); udp = null; }
    }

    boolean running() { return sensorRunning; }

    /** A finger or a volume key goes down or up: the pointer stands still around it, so the press lands where it was aimed. */
    void press(boolean down) {
        if (down) hold.press(); else hold.release(android.os.SystemClock.elapsedRealtime());
    }

    void recalibrate() {
        calibrated = false;
    }

    /** Adds the motion state to the debug channel: where "up" is and how far the pointer was sent. */
    void debug(JSONObject out) throws JSONException {
        float[] up = integrator.up();
        out.put("motion", enabled).put("sensor", sensorRunning).put("sensorEvents", sensorEvents)
                .put("up", up == null ? "unknown" : up[0] + "," + up[1] + "," + up[2]).put("sens", sens)
                .put("movedX", movedX).put("movedY", movedY).put("udpAlive", udp != null && udp.alive());
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        int type = event.sensor.getType();
        float[] v = event.values;
        if (type == Sensor.TYPE_ACCELEROMETER) { integrator.gravity(v[0], v[1], v[2]); return; }
        if (!calibrated) {
            calibrated = true;
            integrator.reset();
            RayPointerSender u = udp;
            if (u != null) u.reset();
        }
        boolean moved;
        if (type == Sensor.TYPE_GYROSCOPE) moved = integrator.gyro(v[0], v[1], v[2], event.timestamp, sens);
        else {
            SensorManager.getRotationMatrixFromVector(rotation, v);
            SensorManager.getOrientation(rotation, orientation);
            moved = integrator.angles(orientation[0], orientation[1], event.timestamp, sens);
        }
        RayPointerSender u = udp;
        moved &= !hold.on(android.os.SystemClock.elapsedRealtime());
        if (moved && u != null) u.add(integrator.dx, integrator.dy);
        if (RayDebug.open) { sensorEvents++; if (moved) { movedX += integrator.dx; movedY += integrator.dy; } }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
}
