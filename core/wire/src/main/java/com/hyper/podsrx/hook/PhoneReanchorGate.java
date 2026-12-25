package com.hyper.podsrx.hook;

/**
 * When a "phone placed" re-anchor may fire: only once the phone has come to rest, the head has
 * <em>turned since</em>, and the head has then come to rest too.
 *
 * <p>{@link PhonePlacementDetector} reports the phone's rest on its own, but that says nothing
 * about where the user is looking. The earbuds have no way to tell whether the head faces the
 * phone — there is no camera, no ranging radio — so the only evidence that the user has just
 * looked at the phone is that the head moved after the phone went down and then settled. Apple's
 * US20220103965A1 re-centres on mutual quiescence of source device and earbuds; this gate adds
 * the turn, because stillness alone also describes a head that never looked at all.
 *
 * <p>Three outcomes once the phone is placed:
 * <ul>
 *   <li>The head turns by at least {@link #DEFAULT_HEAD_TURN_RADIANS} and then holds still for
 *       {@link #DEFAULT_HEAD_WINDOW_MILLIS} — re-anchor, to the facing the head settled on.</li>
 *   <li>The head never turns that far — the user did not look over; nothing is re-anchored and
 *       the gate gives up at {@link #DEFAULT_ARMED_TIMEOUT_MILLIS}.</li>
 *   <li>The head keeps turning until the timeout — no facing to pin to; nothing is re-anchored.</li>
 * </ul>
 *
 * <p>Stillness is judged by {@link StillnessDetector} on the orientation stream the caller feeds
 * anyway, so slow drift counts as motion and a held pose does not.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class PhoneReanchorGate {
    /** How still the head must be (rotation, radians) within the window to count as not moving. */
    public static final double DEFAULT_HEAD_STILL_RADIANS = Math.toRadians(2);
    /** Window over which the head must have stayed still, milliseconds. */
    public static final long DEFAULT_HEAD_WINDOW_MILLIS = 700;
    /**
     * How far the head must have turned since the phone was placed, radians, for the rest that
     * follows to count as "looked at the phone". A glance back at a screen is well over this; a
     * slight bob while putting the phone down is not.
     */
    public static final double DEFAULT_HEAD_TURN_RADIANS = Math.toRadians(10);
    /** Give up waiting for the head if it never turns and settles within this long, milliseconds. */
    public static final long DEFAULT_ARMED_TIMEOUT_MILLIS = 15_000;

    private final StillnessDetector head;
    private final double turnCosHalf;
    private final long armedTimeoutMillis;
    private boolean armed;
    /** Newest orientation seen, armed or not: the head's facing at the moment the phone goes down. */
    private double lastX, lastY, lastZ, lastW;
    private boolean hasLast;
    /** Orientation the head had when the gate armed; the turn is measured away from this. */
    private double refX, refY, refZ, refW;
    private boolean hasRef;
    /** Largest turn away from the reference seen since arming, as |cos(angle/2)| (smaller = more). */
    private double widestCosHalf;
    private double armedAt = Double.NaN;

    public PhoneReanchorGate() {
        this(DEFAULT_HEAD_STILL_RADIANS, DEFAULT_HEAD_WINDOW_MILLIS, DEFAULT_HEAD_TURN_RADIANS, DEFAULT_ARMED_TIMEOUT_MILLIS);
    }

    public PhoneReanchorGate(double headStillRadians, long headWindowMillis, double turnRadians, long armedTimeoutMillis) {
        if (!(headStillRadians > 0) || headWindowMillis <= 0 || !(turnRadians > 0) || armedTimeoutMillis <= 0) {
            throw new IllegalArgumentException("thresholds > 0 and durations > 0 required");
        }
        StillnessDetector.Options o = new StillnessDetector.Options();
        o.windowDurationMillis = headWindowMillis;
        o.rotationalThreshold = headStillRadians;
        o.translationalThreshold = Double.POSITIVE_INFINITY;
        // Before the window has filled the head is not yet known to be still.
        o.defaultValue = false;
        head = new StillnessDetector(o);
        turnCosHalf = Math.cos(turnRadians / 2);
        this.armedTimeoutMillis = armedTimeoutMillis;
        armed = false;
        hasLast = false;
        hasRef = false;
        widestCosHalf = 1;
        armedAt = Double.NaN;
    }

    /** True while a placed phone is waiting for the head to turn and settle. */
    public boolean armed() { return armed; }

    /** True once the head has turned far enough since the phone was placed. */
    private boolean turned() { return widestCosHalf <= turnCosHalf; }

    /**
     * The phone has come to rest after being moved. The re-anchor now waits for the head to turn
     * away from where it faces at this moment, and then to settle. Takes no timestamp: the arm
     * time is taken from the next {@link #onOrientation}, so the gate runs on the pose stream's
     * clock alone and never mixes it with the accelerometer's.
     *
     * <p>The turn is measured from the last orientation seen before this call. If none has
     * arrived yet, the first pose after it becomes the reference.
     */
    public void phonePlaced() {
        armed = true;
        // The reference is the facing the head already has, so a head that turned between the
        // last pose and this call is measured from before that turn, not after it.
        hasRef = hasLast;
        if (hasLast) { refX = lastX; refY = lastY; refZ = lastZ; refW = lastW; }
        widestCosHalf = 1;
        armedAt = Double.NaN;
    }

    /**
     * Feeds the head's device orientation (unit quaternion). Returns true exactly once, when a
     * placed phone, a head that has turned since, and a head now still coincide.
     */
    public boolean onOrientation(double timestampMillis, double x, double y, double z, double w) {
        head.setInput(timestampMillis, StillnessDetector.Pose.rotation(x, y, z, w));
        boolean still = head.calculate(timestampMillis);
        lastX = x; lastY = y; lastZ = z; lastW = w;
        hasLast = true;
        if (!armed) return false;
        if (Double.isNaN(armedAt)) armedAt = timestampMillis;
        if (!hasRef) {
            refX = x; refY = y; refZ = z; refW = w;
            hasRef = true;
        } else {
            // |dot| = cos(turn/2) for unit quaternions; q and -q are the same rotation.
            double dot = Math.abs(x * refX + y * refY + z * refZ + w * refW);
            if (dot < widestCosHalf) widestCosHalf = dot;
        }
        if (turned() && still) {
            armed = false;
            return true;
        }
        // Never looked over, or never settled: either way there is no facing to pin to.
        if (timestampMillis - armedAt >= armedTimeoutMillis) armed = false;
        return false;
    }

    /** Clears any pending re-anchor and the head's stillness history. */
    public void reset() {
        armed = false;
        hasLast = false;
        hasRef = false;
        widestCosHalf = 1;
        armedAt = Double.NaN;
        head.reset();
    }
}
