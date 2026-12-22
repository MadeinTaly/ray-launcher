package dev.raylauncher;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Plain JVM: javac -d out app/src/dev/raylauncher/RayMotionMath.java test/RayAirMouseTest.java && java -cp out dev.raylauncher.RayAirMouseTest */
public class RayAirMouseTest {
    static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    static RayMotionMath.Integrator still(float ax, float ay, float az) {
        RayMotionMath.Integrator g = new RayMotionMath.Integrator();
        for (int i = 0; i < 50; i++) g.gravity(ax, ay, az);
        g.gyro(0, 0, 0, 1_000_000, 100);
        return g;
    }

    // ---- feel: simulated hand (yaw left+, pitch up+, twist right+, radians) through a noisy 200 Hz gyro and 50 Hz accelerometer ----

    interface Hand { double[] at(double t); }

    static double[][] pose(double[] h) { // columns = device axes in the world: x right, y forward, z up when flat
        double cy = Math.cos(h[0]), sy = Math.sin(h[0]), cp = Math.cos(h[1]), sp = Math.sin(h[1]), cr = Math.cos(h[2]), sr = Math.sin(h[2]);
        double[][] a = {{cy, -sy, 0}, {sy, cy, 0}, {0, 0, 1}}, b = {{1, 0, 0}, {0, cp, -sp}, {0, sp, cp}}, c = {{cr, 0, sr}, {0, 1, 0}, {-sr, 0, cr}};
        return mul(mul(a, b), c);
    }

    static double[][] mul(double[][] a, double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) for (int k = 0; k < 3; k++) r[i][j] += a[i][k] * b[k][j];
        return r;
    }

    /** Cursor path in pixels, one {x, y} per 5 ms. tremor: rad/s at 9 Hz on every axis. The first second is still. */
    static double[][] run(Hand hand, double seconds, double noise, double[] bias, double tremor) {
        java.util.Random rnd = new java.util.Random(7);
        RayMotionMath.Integrator g = new RayMotionMath.Integrator();
        int n = (int) (seconds * 200);
        double[][] path = new double[n][2];
        double x = 0, y = 0, d = 1e-4;
        for (int i = 0; i < n; i++) {
            double t = i / 200.0;
            double[][] r = pose(hand.at(t)), r2 = pose(hand.at(t + d)), r1 = pose(hand.at(t - d));
            double[] w = new double[3]; // body rates from R^T dR/dt
            for (int k = 0; k < 3; k++) {
                w[0] += r[k][2] * (r2[k][1] - r1[k][1]) / (2 * d);
                w[1] += r[k][0] * (r2[k][2] - r1[k][2]) / (2 * d);
                w[2] += r[k][1] * (r2[k][0] - r1[k][0]) / (2 * d);
            }
            double c = w[0] * w[0] + w[2] * w[2]; // held 0.3 m from the wrist or elbow: the swing pulls along -y
            if (i % 4 == 0) g.gravity((float) (9.81 * r[2][0] + .05 * rnd.nextGaussian()),
                    (float) (9.81 * r[2][1] - .3 * c + .05 * rnd.nextGaussian()), (float) (9.81 * r[2][2] + .05 * rnd.nextGaussian()));
            for (int k = 0; k < 3; k++) w[k] += bias[k] + noise * rnd.nextGaussian() + tremor * Math.sin(2 * Math.PI * 9 * t + k);
            if (g.gyro((float) w[0], (float) w[1], (float) w[2], 1 + i * 5_000_000L, 100)) { x += g.dx; y += g.dy; }
            path[i][0] = x;
            path[i][1] = y;
        }
        return path;
    }

    static double smooth(double t, double from, double len) { // minimum-jerk reach, 0..1
        double s = Math.max(0, Math.min(1, (t - from) / len));
        return s * s * s * (10 - 15 * s + 6 * s * s);
    }

    static double span(double[][] p, double from, int axis) {
        double lo = 1e9, hi = -1e9;
        for (int i = (int) (from * 200); i < p.length; i++) { lo = Math.min(lo, p[i][axis]); hi = Math.max(hi, p[i][axis]); }
        return hi - lo;
    }

    static void limit(String what, double value, double max) {
        System.out.printf(java.util.Locale.ROOT, "  %-58s %8.2f  (max %.1f)%n", what, value, max);
        if (!REPORT) check(Math.abs(value) <= max, what + " " + value);
    }

    static final boolean REPORT = Boolean.getBoolean("report"); // -Dreport=true: print only

    static void feel() {
        final double[] none = {0, 0, 0}, typical = {.008, -.006, .010}, poor = {.025, -.02, .03};
        final double deg = Math.PI / 180;
        Hand still = new Hand() { @Override public double[] at(double t) { return new double[]{0, .2, .1}; } };
        double[][] p = run(still, 62, .003, typical, 0);
        limit("on the table 60 s, usual gyro: drift px", Math.hypot(span(p, 2, 0), span(p, 2, 1)), 1);
        p = run(still, 62, .003, poor, 0);
        limit("on the table 60 s, poor gyro: drift px", Math.hypot(span(p, 2, 0), span(p, 2, 1)), 1);
        p = run(still, 12, .003, none, .03);
        limit("held, 0.03 rad/s tremor: jitter px", Math.max(span(p, 2, 0), span(p, 2, 1)), 1);

        // 30 degrees in 0.25 s
        Hand swipe = new Hand() { @Override public double[] at(double t) { return new double[]{-30 * deg * smooth(t, 1, .25), .2, .1}; } };
        p = run(swipe, 2.5, .003, none, 0);
        double end = p[p.length - 1][0], peak = 0, late = 0;
        for (int i = 0; i < p.length; i++) {
            peak = Math.max(peak, p[i][0]);
            if (late == 0 && p[i][0] >= end / 2) late = (i / 200.0 - (i == 0 ? 0 : (p[i][0] - end / 2) / (p[i][0] - p[i - 1][0]) / 200) - 1.125) * 1000;
        }
        limit("swipe: delay at half way ms", late, 30);
        limit("swipe: overshoot px", peak - end, 1);
        limit("swipe: vertical leak % of the travel", 100 * span(p, .9, 1) / end, 3);

        // out fast, back slowly: the same angle must be the same place
        Hand back = new Hand() { @Override public double[] at(double t) { return new double[]{-20 * deg * (smooth(t, 1, .2) - smooth(t, 1.5, 1.5)), .2, 0}; } };
        p = run(back, 4, .003, none, 0);
        limit("20 degrees out fast and back slowly: error px", Math.abs(p[p.length - 1][0]), 30);

        // a 60 px target 60 px away, in one second
        final double small = 60 / (double) RayMotionMath.BASE;
        Hand slow = new Hand() { @Override public double[] at(double t) { return new double[]{-small * smooth(t, 1, 1), 0, 0}; } };
        p = run(slow, 3, .003, none, .01);
        limit("slow 60 px move: error px", Math.abs(p[p.length - 1][0] - 60), 15);

        // same angle, same pixels on both axes
        Hand yaw = new Hand() { @Override public double[] at(double t) { return new double[]{-10 * deg * smooth(t, 1, .6), 0, 0}; } };
        Hand pitch = new Hand() { @Override public double[] at(double t) { return new double[]{0, -10 * deg * smooth(t, 1, .6), 0}; } };
        double px = run(yaw, 2.5, .003, none, 0)[499][0], py = run(pitch, 2.5, .003, none, 0)[499][1];
        limit("x against y, same angle: difference %", 100 * Math.abs(px - py) / px, 2);

        for (final int twist : new int[]{0, 30, 45, -45, 90}) for (final int lift : new int[]{0, 20, 40, 60, 80, -30, -60}) {
            if (lift == 80 && twist != 0) continue; // nearly vertical, twisting is turning
            Hand turned = new Hand() { @Override public double[] at(double t) { return new double[]{-20 * deg * smooth(t, 1, .5), lift * deg, twist * deg}; } };
            p = run(turned, 2.5, .003, none, 0);
            double dx = p[499][0], dy = span(p, .9, 1);
            check(REPORT || dx > 0 && dy / dx < .05, "turning with twist " + twist + " lift " + lift + ": " + dx + " / " + dy);
            if (twist == 45 && lift == 20) limit("hand twisted 45, nose 20 up, turning: vertical leak %", 100 * dy / dx, 5);
            if (twist == 45 && lift == 20) limit("  the same: travel against a flat hand, difference %", 100 * Math.abs(dx / (2 * px) - 1), 3);
            Hand nod = new Hand() { @Override public double[] at(double t) { return new double[]{0, (lift + 8 * smooth(t, 1, .5)) * deg, twist * deg}; } };
            p = run(nod, 2.5, .003, none, 0);
            check(REPORT || p[499][1] < -.9 * 8 * deg * RayMotionMath.BASE && span(p, .9, 0) < -.05 * p[499][1], "raising with twist " + twist + " lift " + lift + ": " + p[499][0] + " / " + p[499][1]);
        }
        // the twist itself is not pointing
        Hand twisting = new Hand() { @Override public double[] at(double t) { return new double[]{0, 20 * deg, 40 * deg * smooth(t, 1, .5)}; } };
        p = run(twisting, 2.5, .003, none, 0);
        limit("twisting the hand 40 degrees: cursor moves px", Math.hypot(span(p, .9, 0), span(p, .9, 1)), 25);
    }

    public static void main(String[] a) throws Exception {
        feel();
        // one 5 ms step from rest, for each way of holding the phone: {gravity, rate, sign of dx, sign of dy}
        float[][] steps = {
                {0, 0, 0, 0, 0, 1, -1, 0}, {0, 0, 0, 0, 0, -1, 1, 0}, {0, 0, 0, 1, 0, 0, 0, -1}, // gravity not known yet
                {0, 0, 9.8f, 0, 0, 1, -1, 0}, {0, 0, 9.8f, 1, 0, 0, 0, -1}, // flat
                {0, 9.8f, 0, 0, 1, 0, -1, 0}, {0, 9.8f, 0, 1, 0, 0, 0, -1}, // upright
                {0, -9.8f, 0, 0, -1, 0, -1, 0}, {0, -9.8f, 0, 1, 0, 0, 0, -1}, // upside down
                {9.8f, 0, 0, 1, 0, 0, -1, 0}, {9.8f, 0, 0, 0, 0, -1, 0, -1}, // on its side, volume keys up: right = -z
                {-9.8f, 0, 0, -1, 0, 0, -1, 0}, {-9.8f, 0, 0, 0, 0, 1, 0, -1}}; // other side
        for (float[] v : steps) {
            RayMotionMath.Integrator g = still(v[0], v[1], v[2]);
            check(g.gyro(v[3], v[4], v[5], 6_000_000, 100) && Math.signum(Math.round(g.dx * 100)) == v[6]
                    && Math.signum(Math.round(g.dy * 100)) == v[7], java.util.Arrays.toString(v) + ": " + g.dx + ", " + g.dy);
        }
        check(!still(0, 0, 0).gyro(.002f, .002f, .002f, 6_000_000, 100), "noise");
        // nothing from a pause, a repeated or an older timestamp
        for (long ns : new long[]{500_000_000L, 1_000_000L, 500_000L}) check(!still(0, 0, 9.8f).gyro(0, 0, 5f, ns, 100), "gap " + ns);
        check(RayMotionMath.gain(200) == 2 * RayMotionMath.gain(100), "sensitivity scales");
        // 1 s at 1 rad/s in 200 steps: the filter delays, it does not lose
        RayMotionMath.Integrator s = new RayMotionMath.Integrator();
        long t = 1; s.gyro(0, 0, 0, t, 100);
        double sum = 0;
        for (int i = 0; i < 200; i++) { t += 5_000_000; s.gyro(0, 0, -1f, t, 100); sum += s.dx; }
        for (int i = 0; i < 100; i++) { t += 5_000_000; s.gyro(0, 0, 0, t, 100); sum += s.dx; }
        check(Math.abs(sum - RayMotionMath.BASE) < RayMotionMath.BASE * .01, "integral " + sum);

        // the press: nothing from finger down until the phone has settled
        RayMotionMath.Hold hold = new RayMotionMath.Hold();
        check(!hold.on(1000), "free");
        hold.press();
        check(hold.on(1000) && hold.on(9000), "held while down");
        hold.release(9000);
        check(hold.on(9100) && !hold.on(9000 + RayMotionMath.Hold.SETTLE_MS), "released");

        // sender accumulator: fractions carried, i16 clamp
        double acc = 0; int sent = 0;
        for (int i = 0; i < 1000; i++) { acc += .3; int w = RayMotionMath.whole(acc); acc -= w; sent += w; }
        check(sent == 300 && Math.abs(acc) < .5, "carry " + sent);
        check(RayMotionMath.whole(1e9) == 32767 && RayMotionMath.whole(-1e9) == -32767, "i16 clamp");

        // TV: clamp without storing overshoot, reversing moves at once
        float x = .5f;
        x = RayMotionMath.move(x, 100000, 1f / 1920);
        check(x == 1f, "right edge");
        x = RayMotionMath.move(x, -192, 1f / 1920);
        check(Math.abs(x - .9f) < 1e-6, "no overshoot stored: " + x);
        x = RayMotionMath.move(x, -100000, 1f / 1920);
        check(x == 0f, "left edge");
        // many packets summed in one frame == the same moves one by one
        float one = .5f, sum2 = .5f; int total = 0;
        for (int i = 0; i < 17; i++) { one = RayMotionMath.move(one, 37, 1f / 1920); total += 37; }
        sum2 = RayMotionMath.move(sum2, total, 1f / 1920);
        check(Math.abs(one - sum2) < 1e-5, "sum == sequence");

        // packet roundtrip + HMAC
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("pairing-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] b = new byte[RayMotionMath.LEN];
        RayMotionMath.pack(b, 4, 0, 0x89ABCDEF, -1234, 32767, mac);
        check(b[0] == 4 && RayMotionMath.seqOf(b) == 0x89ABCDEF && RayMotionMath.dxOf(b) == -1234 && RayMotionMath.dyOf(b) == 32767, "roundtrip");
        check(RayMotionMath.macOk(b, mac), "mac ok");
        b[6] ^= 1;
        check(!RayMotionMath.macOk(b, mac), "tampered dx rejected");
        Mac other = Mac.getInstance("HmacSHA256");
        other.init(new SecretKeySpec("other".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        RayMotionMath.pack(b, 4, 0, 1, 5, 5, mac);
        check(!RayMotionMath.macOk(b, other), "wrong key rejected");
        // replay rule (as the TV applies it): seq - last <= 0 dropped, gaps fine, wraparound fine
        int last = 100;
        check(!(105 - last <= 0) && (100 - last <= 0) && (99 - last <= 0) && !(0x80000001 - 0x7FFFFFFF <= 0), "seq rule");
        // the pointer turned off and on again: the new sender must be newer than the old one. The low 32 bits of the
        // clock are negative from 2026-12-16 to 2027-01-10 (and half of the time after)
        for (long clock : new long[]{1797950176524L, 1800000000000L, 0x7FFFFFFFL * 419 }) {
            long seq = 0;
            for (int i = 0; i < 500; i++) seq = RayMotionMath.nextSeq(clock + i * 8, seq);
            long again = RayMotionMath.nextSeq(clock + 60_000, 0);
            check((int) again - (int) seq > 0, "second session accepted at " + clock);
        }
        check(RayMotionMath.nextSeq(500, 1000) == 1001, "clock set back");
        System.out.println("RayAirMouseTest OK");
    }
}
