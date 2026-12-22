package dev.raylauncher;

import java.security.MessageDigest;
import javax.crypto.Mac;

/**
 * Air-mouse math: angular velocity in, pointer delta out (reference pixels, 1920 px = screen width). The gain is
 * constant, so the same angle of the hand is always the same distance on the TV, however fast it was made.
 */
final class RayMotionMath {
    private RayMotionMath() { }

    static final int LEN = 18;

    /** Pixels per radian at sensitivity 100: 34 degrees sweep the 1920 px wide reference screen. */
    static final float BASE = 3200f;
    /** Rad/s: slower is noise; between the two the output fades in, so tremor and leftover bias shrink without a step. */
    static final float DEAD = .004f, FULL = .02f;
    /** One Euro filter: cutoff = MIN_HZ + BETA * speed(rad/s). Steady when slow, no lag when fast. */
    static final float MIN_HZ = 1.5f, BETA = 10f;
    /** A gyro this quiet (peak to peak, rad/s) for a second is lying still: its mean is bias, if it is plausibly small. */
    static final float STILL = .025f, MAX_BIAS = .05f;

    static final class Integrator {
        float dx, dy;                   // result of the last step, reference pixels (fractions kept by the caller)
        private float ux, uy, uz = 1;   // unit "up" in device coordinates: turned by the gyro, held by the accelerometer
        private int ups;                // accelerometer samples so far
        private long lastNs;
        private float lastYaw, lastPitch;
        private boolean haveAngles;
        private float owedX, owedY;     // radians turned by the hand and not yet by the pointer: the filter delays, it never loses
        private float speed;            // of the pointer, rad/s
        private final float[] bias = new float[3], min = new float[3], max = new float[3], sum = new float[3];
        private int quiet;
        private float quietTime;

        void reset() { lastNs = 0; haveAngles = false; dx = dy = owedX = owedY = speed = 0; }

        /** For the debug channel: where this integrator thinks "up" is, device axes. */
        float[] up() { return ups > 0 ? new float[]{ux, uy, uz} : null; }

        /** Accelerometer at rest reads +g along "up": a slow correction only, a swing of the arm must not tilt the axes. */
        void gravity(float ax, float ay, float az) {
            float n = (float) Math.sqrt(ax * ax + ay * ay + az * az);
            if (!(n > 1f) || ups > 0 && Math.abs(n - 9.81f) > 2f) return;
            float k = Math.max(.01f, 1f / ++ups);
            up(ux + (ax / n - ux) * k, uy + (ay / n - uy) * k, uz + (az / n - uz) * k);
        }

        private void up(float x, float y, float z) {
            float n = (float) Math.sqrt(x * x + y * y + z * z);
            if (n < .01f) return;
            ux = x / n; uy = y / n; uz = z / n;
        }

        /**
         * TYPE_GYROSCOPE event (rad/s, device axes: x right, y up the screen, z out of the screen). The phone points
         * along its top edge (y), or with the face turned to the TV when that edge is nearly vertical.
         * x is the change of azimuth of that direction, so twisting the hand around it moves nothing; y is the change
         * of its elevation. Turning left is +yaw and must move the pointer left, raising the nose is +pitch and must
         * move it up (screen y grows downward).
         */
        boolean gyro(float wx, float wy, float wz, long ns, int sensitivity) {
            dx = dy = 0;
            long prev = lastNs;
            lastNs = ns;
            if (prev == 0 || !finite(wx) || !finite(wy) || !finite(wz)) return false;
            float dt = (ns - prev) / 1e9f;
            if (dt <= 0 || dt > .05f) return false; // first event after a pause: no jump
            learnBias(wx, wy, wz, dt);
            wx -= bias[0]; wy -= bias[1]; wz -= bias[2];
            if (ups == 0) return emit(-wz, -wx, dt, sensitivity);
            up(ux + (uy * wz - uz * wy) * dt, uy + (uz * wx - ux * wz) * dt, uz + (ux * wy - uy * wx) * dt);
            // heading: the top edge, levelled; between 70 and 80 degrees of lift the face turned to the TV takes over
            float edge = (float) Math.sqrt(1 - Math.min(1, uy * uy)), face = (float) Math.sqrt(1 - Math.min(1, uz * uz));
            float a = Math.max(0, Math.min(1, (.985f - Math.abs(uy)) / .045f));
            float ky = a > 0 ? a / edge : 0, kz = a < 1 ? (uy < 0 ? 1 - a : a - 1) / face : 0, k = ky * uy + kz * uz;
            float hx = -k * ux, hy = ky - k * uy, hz = kz - k * uz, n = (float) Math.sqrt(hx * hx + hy * hy + hz * hz);
            if (n < .01f) return emit(-(wx * ux + wy * uy + wz * uz), -wx, dt, sensitivity);
            hx /= n; hy /= n; hz /= n;
            // a twist around the lifted edge also turns around "up": taken out, less and less from 45 to 70 degrees
            float twist = a > 0 ? Math.max(0, Math.min(1, (.94f - Math.abs(uy)) / .23f)) * uy / edge : 0;
            float azimuth = wx * (ux - twist * hx) + wy * (uy - twist * hy) + wz * (uz - twist * hz);
            float rx = hy * uz - hz * uy, ry = hz * ux - hx * uz, rz = hx * uy - hy * ux; // heading x up
            return emit(-azimuth, -(wx * rx + wy * ry + wz * rz), dt, sensitivity);
        }

        private void learnBias(float wx, float wy, float wz, float dt) {
            boolean moving = false;
            for (int i = 0; i < 3; i++) {
                float w = i == 0 ? wx : i == 1 ? wy : wz;
                if (quiet == 0) { min[i] = max[i] = w; sum[i] = 0; }
                min[i] = Math.min(min[i], w);
                max[i] = Math.max(max[i], w);
                sum[i] += w;
                moving |= max[i] - min[i] > STILL || Math.abs(w) > MAX_BIAS + STILL;
            }
            quiet++;
            quietTime += dt;
            if (!moving && quietTime < 1) return;
            for (int i = 0; i < 3 && !moving; i++) moving = Math.abs(sum[i] / quiet) > MAX_BIAS;
            for (int i = 0; i < 3 && !moving; i++) bias[i] = sum[i] / quiet;
            quiet = 0;
            quietTime = 0;
        }

        /** Fallback without gyroscope: successive GAME_ROTATION_VECTOR yaw/pitch (SensorManager.getOrientation). */
        boolean angles(float yaw, float pitch, long ns, int sensitivity) {
            dx = dy = 0;
            long prev = lastNs;
            lastNs = ns;
            if (!finite(yaw) || !finite(pitch)) return false;
            float py = lastYaw, pp = lastPitch;
            lastYaw = yaw; lastPitch = pitch;
            boolean had = haveAngles;
            haveAngles = true;
            float dt = (ns - prev) / 1e9f;
            if (!had || prev == 0 || dt <= 0 || dt > .1f) return false;
            // azimuth grows turning right, pitch grows tipping the top edge down: both already screen-oriented
            return emit(wrap(yaw - py) / dt, wrap(pitch - pp) / dt, dt, sensitivity);
        }

        private boolean emit(float x, float y, float dt, int sensitivity) {
            double fastest = Math.max(Math.hypot(x, y), speed); // of hand and pointer: no lag starting nor stopping
            float k = (float) (1 - Math.exp(-2 * Math.PI * (MIN_HZ + BETA * fastest) * dt));
            float ax = (owedX + x * dt) * k, ay = (owedY + y * dt) * k;
            owedX += x * dt - ax;
            owedY += y * dt - ay;
            speed = (float) Math.hypot(ax, ay) / dt;
            float g = fade(speed) * gain(sensitivity);
            dx = ax * g;
            dy = ay * g;
            return g > 0;
        }
    }

    static float fade(float speed) { return speed < DEAD ? 0 : Math.min(1, speed * speed / (FULL * FULL)); }

    static float gain(int sensitivity) { return BASE * Math.max(1, Math.min(400, sensitivity)) / 100f; }

    /** The finger that presses shakes the phone: nothing moves while it is down, nor until the phone has settled. */
    static final class Hold {
        static final long SETTLE_MS = 120;
        private volatile long until;
        void press() { until = Long.MAX_VALUE; }
        void release(long nowMs) { until = nowMs + SETTLE_MS; }
        void clear() { until = 0; }
        boolean on(long nowMs) { return nowMs < until; }
    }

    /** Next datagram number: the clock in ms, always growing. Kept as a long: half the time its low 32 bits are negative. */
    static long nextSeq(long clockMs, long last) { return Math.max(clockMs, last + 1); }

    static boolean finite(float v) { return !Float.isNaN(v) && !Float.isInfinite(v); }

    private static float wrap(float a) {
        while (a > Math.PI) a -= 2 * Math.PI;
        while (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    /** TV side: apply a reference-pixel delta to a normalized position. Clamps; the overshoot is dropped. */
    static float move(float pos, int ref, float scale) {
        float p = pos + ref * scale;
        return p < 0 ? 0 : p > 1 ? 1 : p;
    }

    /** Sender side: take the whole pixels out of an accumulator, return the remaining fraction. */
    static int whole(double acc) {
        long r = Math.round(acc);
        return (int) Math.max(-32767, Math.min(32767, r));
    }

    /** Fill b (LEN bytes) with a signed datagram. */
    static void pack(byte[] b, int type, int flags, int seq, int dx, int dy, Mac mac) {
        b[0] = (byte) type;
        b[1] = (byte) flags;
        b[2] = (byte) (seq >> 24); b[3] = (byte) (seq >> 16); b[4] = (byte) (seq >> 8); b[5] = (byte) seq;
        b[6] = (byte) (dx >> 8); b[7] = (byte) dx; b[8] = (byte) (dy >> 8); b[9] = (byte) dy;
        mac.update(b, 0, 10);
        System.arraycopy(mac.doFinal(), 0, b, 10, 8);
    }

    static int seqOf(byte[] b) { return ((b[2] & 255) << 24) | ((b[3] & 255) << 16) | ((b[4] & 255) << 8) | (b[5] & 255); }
    static int dxOf(byte[] b) { return (short) (((b[6] & 255) << 8) | (b[7] & 255)); }
    static int dyOf(byte[] b) { return (short) (((b[8] & 255) << 8) | (b[9] & 255)); }

    static boolean macOk(byte[] b, Mac mac) {
        mac.update(b, 0, 10);
        return MessageDigest.isEqual(java.util.Arrays.copyOf(mac.doFinal(), 8), java.util.Arrays.copyOfRange(b, 10, 18));
    }
}
