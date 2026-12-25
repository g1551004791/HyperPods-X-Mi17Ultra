package com.hyper.podsrx.hook;

/**
 * "Aim at phone": pins the sound stage to the phone's horizontal heading instead of the head's.
 *
 * <p>Follows the pose model of Android's {@code media/libheadtracking} (Apache-2.0), the
 * reference implementation behind the platform's spatial-audio head tracking, which defines the
 * head-to-stage vector the renderer takes. Its modes map onto this class as:
 *
 * <ul>
 *   <li>{@code WORLD_RELATIVE} — the stage stays where the head was when tracking began. This is
 *       plain head tracking: {@link #anchored()} false.</li>
 *   <li>{@code SCREEN_RELATIVE} — the stage turns with the phone. This is "aim at phone":
 *       {@link #anchored()} true, and every change of the phone's heading is applied as a yaw
 *       correction to the head-to-stage vector.</li>
 * </ul>
 *
 * <p>Both pose producers (the app while it is alive, the hub afterwards) share this class so the
 * stage does not jump at hand-over.
 *
 * <h3>Only heading is followed</h3>
 * The phone is the sound source as an <em>object</em> in the horizontal plane: standing it up or
 * tilting it does not move it. The phone's orientation is taken as a full quaternion and its
 * heading read from where the top edge points in the world, so this stays correct when the
 * phone is not flat. Pitch and roll of the phone never enter the result.
 *
 * <h3>North does not matter</h3>
 * Only the <em>difference</em> from the anchored heading is used. A constant magnetic offset
 * (indoors, a magnetic mount) cancels in the subtraction, so the result depends on the compass
 * being stable rather than accurate.
 *
 * <h3>Turning follows, moving does not</h3>
 * Turning the phone about the vertical axis turns the stage with it, at once and without
 * needing the phone to come to rest first: the correction is the wrapped difference between
 * the current heading and the heading captured at {@link #anchor()}. (An earlier version borrowed
 * libheadtracking's stillness idea and released the stage while the phone was in motion, then
 * re-anchored once it rested; that dropped every practical turn and reset the correction to
 * zero, so the feature did nothing.) Translation cannot be measured from an orientation sensor,
 * so putting the phone down somewhere else is re-pinned with {@link #reAnchor()}.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class PhoneAnchor {
    private boolean anchored;
    /** Anchored heading in radians, read from the top edge's azimuth; NaN until known. */
    private double anchorHeading = Double.NaN;
    /** Current heading in radians; NaN until the first sample. */
    private double heading = Double.NaN;
    /** Yaw correction in radians: the phone's turn since the anchor. */
    private double delta;

    /** True while the stage is pinned to the phone. */
    public boolean anchored() { return anchored; }

    /** Yaw correction in radians: how far the phone has turned since the anchor. */
    public double delta() { return delta; }

    /** True once a compass sample has arrived and the heading is known. */
    public boolean hasHeading() { return !Double.isNaN(heading); }

    @Override public String toString() {
        return "anchored=" + anchored + " heading=" + heading + " anchor=" + anchorHeading
            + " delta=" + delta;
    }

    /** Starts pinning. Takes effect from the next compass sample. */
    public void anchor() {
        anchored = true;
        delta = 0;
        // Already have a reading: pin to it at once so the stage lands on the phone now.
        // Otherwise the first sample after this call becomes the reference heading.
        anchorHeading = heading;
    }

    /** Stops pinning; the stage follows the head again as in plain head tracking. */
    public void release() {
        anchored = false;
        anchorHeading = Double.NaN;
        delta = 0;
    }

    /** Re-pins to the phone's current heading ("aim again"). */
    public void reAnchor() {
        if (!anchored) return;
        if (!Double.isNaN(heading)) anchorHeading = heading;
        delta = 0;
    }

    /**
     * Feeds the phone's orientation from the rotation-vector sensor: a unit quaternion in the
     * world frame (East-North-Up).
     */
    public void onRotationVector(double x, double y, double z, double w, double timestampMillis) {
        double next = headingOf(x, y, z, w);
        if (Double.isNaN(next)) return;
        heading = next;
        if (!anchored) { delta = 0; return; }
        if (Double.isNaN(anchorHeading)) {
            anchorHeading = heading;
            delta = 0;
        } else {
            delta = wrap(heading - anchorHeading);
        }
    }

    /**
     * Applies the correction to calibrated HID components (pitch-up, roll-right, yaw-right).
     * Yaw is a plain angle here, which is why the correction lands on it rather than on the
     * composed axis-angle vector the renderer takes.
     */
    public void apply(double[] hid) {
        if (!anchored || delta == 0) return;
        hid[2] = wrap(hid[2] - delta);
    }

    /**
     * Heading of the phone's top edge, in radians in (-pi, pi]. The top edge is the device's
     * +Y axis; rotate it into the world frame and read its azimuth. A phone lying flat points
     * its top edge along the horizon; one held upright still does, so this holds for any tilt
     * short of pointing straight at the sky.
     */
    static double headingOf(double x, double y, double z, double w) {
        // v = q * (0,1,0) * q^-1 for a unit quaternion, i.e. the device's +Y axis in world
        // coordinates.
        double vx = 2 * (x * y - w * z);
        double vy = 1 - 2 * (x * x + z * z);
        // World: X = East, Y = North, Z = Up. Azimuth runs from North toward East.
        double east = vx, north = vy;
        if (north == 0 && east == 0) return Double.NaN; // top edge points straight up: no heading
        return Math.atan2(east, north);
    }

    private static double wrap(double angle) {
        double a = angle % (2 * Math.PI);
        if (a > Math.PI) a -= 2 * Math.PI;
        else if (a < -Math.PI) a += 2 * Math.PI;
        return a;
    }

    /** Wraps an angle to [-pi, pi]. */
    public static double wrapAngle(double angle) { return wrap(angle); }
}
