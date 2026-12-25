package com.hyper.podsrx.hook;

/**
 * Slowly pulls a reference pose toward the current one.
 *
 * <p>Port of Android's {@code media/libheadtracking/PoseDriftCompensator} (Apache-2.0), the
 * mechanism the platform uses to keep spatial-audio head tracking centred over a long session.
 *
 * <p>The output is the accumulated pose relative to where the sensor started, with every
 * increment decayed by {@code exp(-dt / timeConstant)} before being applied. The practical
 * effect: recent movement is passed through faithfully, while an offset held for a long time
 * fades away, so "straight ahead" drifts back toward wherever the user is now facing. It is a
 * high-pass on the pose — which is exactly the right shape for a sensor with no absolute
 * reference (an earbud gyroscope has no magnetometer), whose error is a slowly growing bias.
 *
 * <p>Rotation-only here: the earbuds report orientation, not position.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class PoseDriftCompensator {
    /** Half life is about 0.69x the time constant; the platform uses 60s for rotation. */
    public static final double DEFAULT_ROTATIONAL_TIME_CONSTANT_MILLIS = 60_000;

    private final double timeConstantMillis;
    /** Accumulated, decayed rotation as quaternion components (x, y, z, w). */
    private double ox, oy, oz, ow = 1;
    private double px, py, pz, pw = 1;
    private boolean started;

    public PoseDriftCompensator(double timeConstantMillis) {
        this.timeConstantMillis = timeConstantMillis;
        reset();
    }

    public PoseDriftCompensator() {
        this(DEFAULT_ROTATIONAL_TIME_CONSTANT_MILLIS);
    }

    /** Forgets everything; the next input becomes the new origin. */
    public void reset() {
        started = false;
        ox = 0; oy = 0; oz = 0; ow = 1;
    }

    /** Feeds the current orientation (unit quaternion). */
    public void setInput(double timestamp, double x, double y, double z, double w) {
        if (started) {
            // Avoid computation upon first input (only sets the initial state).
            // delta = prevInput^-1 * input
            double dx, dy, dz, dw;
            {
                // prevInput^-1 is the conjugate for a unit quaternion.
                double ax = -px, ay = -py, az = -pz, aw = pw;
                double bx = x, by = y, bz = z, bw = w;
                dw = aw * bw - ax * bx - ay * by - az * bz;
                dx = aw * bx + ax * bw + ay * bz - az * by;
                dy = aw * by - ax * bz + ay * bw + az * bx;
                dz = aw * bz + ax * by - ay * bx + az * bw;
            }
            // out = scale(out, dt) * delta
            final double s = Math.exp(-(timestamp - lastTimestamp) / timeConstantMillis);
            scaleOutput(s);
            double nx = ow * dx + ox * dw + oy * dz - oz * dy;
            double ny = ow * dy - ox * dz + oy * dw + oz * dx;
            double nz = ow * dz + ox * dy - oy * dx + oz * dw;
            double nw = ow * dw - ox * dx - oy * dy - oz * dz;
            ox = nx; oy = ny; oz = nz; ow = nw;
        }
        px = x; py = y; pz = z; pw = w;
        lastTimestamp = timestamp;
        started = true;
    }

    private double lastTimestamp;

    /** Scales the rotation angle of the accumulated output by {@code s}, leaving its axis. */
    private void scaleOutput(double s) {
        // (x, y, z) = axis * sin(angle/2), w = cos(angle/2). Scale the angle.
        double vx = ox, vy = oy, vz = oz;
        double sinHalf = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (sinHalf < 1e-12) return; // identity: nothing to decay
        double angle = 2 * Math.atan2(sinHalf, ow);
        double scaled = angle * s;
        double k = Math.sin(scaled / 2) / sinHalf;
        ox = vx * k; oy = vy * k; oz = vz * k;
        ow = Math.cos(scaled / 2);
    }

    /** The compensated orientation as a fresh array (x, y, z, w). */
    public double[] getOutput() {
        return new double[] {ox, oy, oz, ow};
    }

    /** Rotation angle currently held in the accumulator, in radians (always in [0, pi]). */
    public double heldAngle() {
        double sinHalf = Math.sqrt(ox * ox + oy * oy + oz * oz);
        double w = ow < 0 ? -ow : ow;
        return 2 * Math.atan2(sinHalf, w);
    }
}
