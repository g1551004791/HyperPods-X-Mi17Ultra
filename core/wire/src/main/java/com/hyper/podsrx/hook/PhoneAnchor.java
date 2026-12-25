package com.hyper.podsrx.hook;

/**
 * "Aim at phone": pins the sound stage to the phone's horizontal heading instead of the head's.
 *
 * <p>Follows the structure of Android's {@code media/libheadtracking} (Apache-2.0), the
 * reference implementation behind the platform's spatial-audio head tracking, which defines the
 * head-to-stage vector the renderer takes. Its modes map onto this class as:
 *
 * <ul>
 *   <li>{@code WORLD_RELATIVE} — the stage stays where the head was when tracking began. This is
 *       plain head tracking: {@link #anchored()} false.</li>
 *   <li>{@code SCREEN_RELATIVE} — the stage stays with the screen. This is "aim at phone":
 *       {@link #anchored()} true.</li>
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
 * <h3>While the phone moves, the stage is released</h3>
 * As in the platform implementation, which drops to its static mode and recenters whenever the
 * screen moves: the compass is unreliable in a moving hand, and a stage pinned to a stale
 * heading is worse than one that follows the head. Once the phone has been still for the
 * window, the anchor is taken again at its new heading. Moving the phone therefore needs no
 * button — put it down and the stage finds it.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class PhoneAnchor {
    /** Largest rotation inside the window still counted as "the phone has not moved". */
    public static final double SCREEN_ROTATION_THRESHOLD = Math.toRadians(5);
    /** How long the phone must be still before its heading is trusted. */
    public static final long SCREEN_STILLNESS_WINDOW_MILLIS = 10_000;

    private final StillnessDetector stillness = createStillness();
    private boolean anchored;
    /** Whether the phone is currently still enough for its heading to be followed. */
    private boolean following;
    /** Anchored heading in radians, read from the top edge's azimuth. */
    private double anchorHeading;
    /** Current heading in radians; NaN until the first sample. */
    private double heading = Double.NaN;
    /** Yaw correction actually applied: the phone's turn since the anchor. */
    private double delta;

    private static StillnessDetector createStillness() {
        StillnessDetector.Options o = new StillnessDetector.Options();
        o.windowDurationMillis = SCREEN_STILLNESS_WINDOW_MILLIS;
        o.rotationalThreshold = SCREEN_ROTATION_THRESHOLD;
        // Before the window has filled we cannot tell, so assume the phone is where it was left.
        o.defaultValue = true;
        return new StillnessDetector(o);
    }

    /** True while the stage is pinned to the phone. */
    public boolean anchored() { return anchored; }

    /**
     * Yaw correction in radians: how far the phone has turned since the anchor. Zero while the
     * phone is moving, when the stage is released to the head.
     */
    public double delta() { return delta; }

    /** True while the phone is being moved and its heading is not followed. */
    public boolean phoneMoving() { return anchored && !following; }

    /** True once a compass sample has arrived and the heading is known. */
    public boolean hasHeading() { return !Double.isNaN(heading); }

    @Override public String toString() {
        return "anchored=" + anchored + " following=" + following + " heading=" + heading
            + " anchor=" + anchorHeading + " delta=" + delta;
    }

    /** Starts pinning. Takes effect from the next compass sample. */
    public void anchor() {
        anchored = true;
        following = false;
        delta = 0;
        if (!Double.isNaN(heading)) {
            // Already have a reading: pin to it at once so the stage lands on the phone now.
            anchorHeading = heading;
            following = true;
        }
    }

    /** Stops pinning; the stage follows the head again as in plain head tracking. */
    public void release() {
        anchored = false;
        following = false;
        delta = 0;
    }

    /** Re-pins to the phone's current heading ("aim again"). */
    public void reAnchor() {
        if (!anchored || Double.isNaN(heading)) return;
        anchorHeading = heading;
        following = true;
        delta = 0;
        // As with the platform's recenter(), reset the stillness window too: the user has just
        // put the phone where they want it, and stale motion in the window would otherwise
        // release the stage again a moment later.
        stillness.reset();
    }

    /**
     * Feeds the phone's orientation from the rotation-vector sensor: a unit quaternion in the
     * world frame (East-North-Up).
     */
    public void onRotationVector(double x, double y, double z, double w, double timestampMillis) {
        heading = headingOf(x, y, z, w);
        stillness.setInput(timestampMillis, StillnessDetector.Pose.rotation(x, y, z, w));
        boolean still = stillness.calculate(timestampMillis);
        if (!anchored) return;
        if (still) {
            if (!following) {
                // The phone has come to rest: take its new heading as the anchor.
                anchorHeading = heading;
                following = true;
            }
            delta = wrap(heading - anchorHeading);
        } else {
            following = false;
            delta = 0;
        }
    }

    /**
     * Applies the correction to calibrated HID components (pitch-up, roll-right, yaw-right).
     * A no-op unless the phone is being followed. Yaw is a plain angle here, which is why the
     * correction lands on it rather than on the composed axis-angle vector the renderer takes.
     */
    public void apply(double[] hid) {
        if (!anchored || !following) return;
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
        double vz = 2 * (y * z + w * x);
        // World: X = East, Y = North, Z = Up. Azimuth runs from North toward East.
        double east = vx, north = vy;
        if (north == 0 && east == 0) return 0; // top edge points straight up: no heading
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
