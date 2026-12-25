package com.hyper.podsrx.hook;

/**
 * Where "straight ahead" sits for the sound stage: AOSP libheadtracking's drift compensator
 * plus a bleed-to-zero re-anchor in the style of Apple's adaptive audio centering.
 *
 * <p>The device orientation stream is fed through {@link PoseDriftCompensator}; its output is
 * the head rotation relative to a session origin (the "stage forward") and is what the spatial
 * effect receives, after calibration. "Aim at phone" therefore needs no compass and no phone
 * attitude at all: the phone is a point, so the direction to it is simply the head direction
 * at the moment the stage is pinned. Turning or tilting the phone never enters the stage, and
 * looking about — yaw and pitch alike — passes straight through.
 *
 * <ul>
 *   <li>{@link #recenter()} — instant: the present facing becomes forward (tracking start,
 *       manual recenter).</li>
 *   <li>{@link #reanchor(double)} — smooth: the present facing becomes forward while the
 *       offset the stage currently shows is retired with {@link BleedToZero}, so an automatic
 *       re-pin after the phone was put down does not jump.</li>
 * </ul>
 *
 * <p>The bleed rotation is applied before calibration because it rotates the stage origin, in
 * the same frame as the drift compensator's output.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class StageOrigin {
    private final PoseDriftCompensator drift = new PoseDriftCompensator();
    private final BleedToZero bleed = new BleedToZero();

    /** True while a smooth re-anchor is still retiring its correction. */
    public boolean bleeding() { return bleed.active(); }

    /** Remaining correction angle of the smooth re-anchor, in degrees. */
    public double pendingDegrees() { return bleed.remainingDegrees(); }

    /**
     * Feeds the device's world-frame orientation (unit quaternion) and returns the head pose
     * relative to the stage origin as (x, y, z, w), ready for calibration.
     */
    public double[] onOrientation(double timestampMillis, double x, double y, double z, double w) {
        drift.setInput(timestampMillis, x, y, z, w);
        return compose(bleed.advance(timestampMillis), drift.getOutput());
    }

    /** Instant recenter: the present facing becomes the origin with no offset carried over. */
    public void recenter() {
        bleed.clear();
        drift.reset();
    }

    /**
     * Smooth re-anchor: the present facing becomes the new origin, and the offset the stage
     * currently shows is bled to zero over the next moments. With nothing accumulated this
     * degenerates to {@link #recenter()}.
     */
    public void reanchor(double timestampMillis) {
        double[] correction = compose(bleed.advance(timestampMillis), drift.getOutput());
        drift.reset();
        bleed.start(timestampMillis, correction[0], correction[1], correction[2], correction[3]);
    }

    /** a * b, Hamilton product, (x, y, z, w). */
    private static double[] compose(double[] a, double[] b) {
        return new double[] {
            a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
            a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
            a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
            a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]};
    }
}
