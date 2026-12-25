package com.hyper.podsrx.hook;

/**
 * Apple-style "bleed to zero" (BTZ): retires a re-anchor correction gradually instead of
 * snapping the sound stage to its new forward.
 *
 * <p>Apple's US20220103965A1 describes re-centering once the source device and the earbuds
 * have been mutually quiescent: the remaining correction angle is bled to zero at a rate
 * chosen by its size — small angles slowly, large angles quickly — so the stage never jumps
 * in the listener's ears. This is that mechanism rebuilt: below {@link #SMALL_ANGLE_DEG} the
 * angle shrinks at {@link #SLOW_RATE_DEG_PER_S}, above {@link #LARGE_ANGLE_DEG} at
 * {@link #FAST_RATE_DEG_PER_S}, linear in between. The patent does not publish its numbers;
 * these are chosen to stay under a few seconds for any angle.
 *
 * <p>The correction is a full rotation (axis-angle), so pitch and roll offsets retire as well
 * as yaw. Not thread-safe; callers synchronize on their own engine.
 */
public final class BleedToZero {
    /** Degrees per second at which small corrections are retired. */
    public static final double SLOW_RATE_DEG_PER_S = 10;
    /** Degrees per second at which large corrections are retired. */
    public static final double FAST_RATE_DEG_PER_S = 60;
    /** Corrections at or below this size take the slow rate. */
    public static final double SMALL_ANGLE_DEG = 10;
    /** Corrections at or above this size take the fast rate. */
    public static final double LARGE_ANGLE_DEG = 60;
    /** Remaining angle at or below this (radians) counts as gone. */
    private static final double EPSILON = 1e-6;

    private boolean active;
    private double axisX, axisY, axisZ;
    /** Remaining rotation about the axis, radians. */
    private double angle;
    private double lastTimestamp;

    public boolean active() { return active; }

    /** Remaining correction angle in radians; 0 when nothing is pending. */
    public double remainingAngle() { return active ? angle : 0; }

    /** Remaining correction angle in degrees; 0 when nothing is pending. */
    public double remainingDegrees() { return Math.toDegrees(remainingAngle()); }

    /** Forgets the pending correction; nothing is applied from now on. */
    public void clear() {
        active = false;
        angle = 0;
        axisX = axisY = axisZ = 0;
    }

    /**
     * Begins retiring the rotation (x, y, z, w). The caller should keep applying the returned
     * correction until it reaches identity, so the stage starts where it currently is. An
     * identity or negligible rotation clears the bleed (nothing to retire).
     */
    public void start(double timestampMillis, double x, double y, double z, double w) {
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        if (n < 1e-9) { clear(); return; }
        x /= n; y /= n; z /= n; w /= n;
        if (w < 0) { x = -x; y = -y; z = -z; w = -w; }
        double sinHalf = Math.sqrt(x * x + y * y + z * z);
        double next = 2 * Math.atan2(sinHalf, w);
        if (next <= EPSILON) { clear(); return; }
        axisX = x / sinHalf;
        axisY = y / sinHalf;
        axisZ = z / sinHalf;
        angle = next;
        lastTimestamp = timestampMillis;
        active = true;
    }

    /**
     * Advances the bleed to the timestamp and returns the correction still to apply as a unit
     * quaternion (x, y, z, w); identity once it has finished.
     */
    public double[] advance(double timestampMillis) {
        if (!active) return new double[] {0, 0, 0, 1};
        double dt = timestampMillis - lastTimestamp;
        lastTimestamp = timestampMillis;
        if (dt > 0) {
            double rate = Math.toRadians(rateDegPerSecond(Math.toDegrees(angle)));
            angle -= rate * dt / 1000.0;
            if (angle <= EPSILON) return clearAndIdentity();
        }
        double half = angle / 2, s = Math.sin(half);
        return new double[] {axisX * s, axisY * s, axisZ * s, Math.cos(half)};
    }

    private double[] clearAndIdentity() {
        clear();
        return new double[] {0, 0, 0, 1};
    }

    /** Degrees per second at which a remaining correction of {@code deg} is retired. */
    public static double rateDegPerSecond(double deg) {
        if (deg <= SMALL_ANGLE_DEG) return SLOW_RATE_DEG_PER_S;
        if (deg >= LARGE_ANGLE_DEG) return FAST_RATE_DEG_PER_S;
        return SLOW_RATE_DEG_PER_S
            + (deg - SMALL_ANGLE_DEG) / (LARGE_ANGLE_DEG - SMALL_ANGLE_DEG)
            * (FAST_RATE_DEG_PER_S - SLOW_RATE_DEG_PER_S);
    }
}
