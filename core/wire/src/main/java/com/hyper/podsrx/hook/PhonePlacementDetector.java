package com.hyper.podsrx.hook;

/**
 * Detects the phone being moved and then put down: moved → quiet for {@link #DEFAULT_SETTLE_MILLIS}
 * → placed.
 *
 * <p>Fed linear-acceleration samples (gravity removed). Acceleration separates motion from rest
 * reliably but cannot give a direction, and there is no ranging radio between phone and earbuds,
 * so the output is only the moment the phone has come to rest. The caller then takes the head's
 * present facing as the new direction to the phone — the user has just put the phone down facing
 * it — the same assumption Apple's US20220103965A1 makes when it re-centers after mutual
 * quiescence.
 *
 * <ul>
 *   <li>At rest — no sustained motion. A burst shorter than {@code confirmMillis} is ignored, so
 *       bumps and taps do not trigger a re-anchor.</li>
 *   <li>Moving — entered once |a| stays at or above {@code moveThreshold} for
 *       {@code confirmMillis}. Any sample at or above {@code restThreshold} keeps the motion
 *       clock fresh, so carrying the phone (walking, passing it between hands) never counts as
 *       settled.</li>
 *   <li>Placed — reported once, on the first sample where Moving has been quiet for
 *       {@code settleMillis}. The detector returns to rest.</li>
 * </ul>
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class PhonePlacementDetector {
    /** Linear-acceleration magnitude that starts a move, m/s². */
    public static final double DEFAULT_MOVE_THRESHOLD = 0.8;
    /** Linear-acceleration magnitude beneath which the phone counts as quiet, m/s². */
    public static final double DEFAULT_REST_THRESHOLD = 0.2;
    /** How long |a| must stay above the move threshold before the phone is moving. */
    public static final long DEFAULT_CONFIRM_MILLIS = 100;
    /** How long the phone must stay quiet after moving before it counts as placed. */
    public static final long DEFAULT_SETTLE_MILLIS = 2000;

    private final double moveThreshold;
    private final double restThreshold;
    private final long confirmMillis;
    private final long settleMillis;
    private boolean moving;
    private boolean above;
    private double aboveSince;
    private double lastActivityAt;

    public PhonePlacementDetector() {
        this(DEFAULT_MOVE_THRESHOLD, DEFAULT_REST_THRESHOLD, DEFAULT_CONFIRM_MILLIS, DEFAULT_SETTLE_MILLIS);
    }

    public PhonePlacementDetector(double moveThreshold, double restThreshold, long confirmMillis, long settleMillis) {
        if (!(moveThreshold > restThreshold) || restThreshold < 0 || confirmMillis < 0 || settleMillis < 0) {
            throw new IllegalArgumentException("thresholds must satisfy move > rest >= 0 and durations >= 0");
        }
        this.moveThreshold = moveThreshold;
        this.restThreshold = restThreshold;
        this.confirmMillis = confirmMillis;
        this.settleMillis = settleMillis;
    }

    /** True while the phone is considered moving (or settling after a move). */
    public boolean moving() { return moving; }

    /** Quiet time accumulated since the last motion sample while moving; 0 at rest. */
    public long quietMillis(double timestampMillis) {
        return moving ? Math.max(0, Math.round(timestampMillis - lastActivityAt)) : 0;
    }

    /**
     * Feeds one linear-acceleration sample in m/s² (gravity already removed). Returns true on
     * the sample where the phone has been placed and stayed quiet for the settle window.
     */
    public boolean onAcceleration(double timestampMillis, double ax, double ay, double az) {
        double magnitude = Math.sqrt(ax * ax + ay * ay + az * az);
        if (!moving) {
            if (magnitude >= moveThreshold) {
                if (!above) { above = true; aboveSince = timestampMillis; }
                if (timestampMillis - aboveSince >= confirmMillis) {
                    moving = true;
                    above = false;
                    lastActivityAt = timestampMillis;
                }
            } else {
                above = false;
            }
            return false;
        }
        if (magnitude >= restThreshold) lastActivityAt = timestampMillis;
        if (timestampMillis - lastActivityAt >= settleMillis) {
            moving = false;
            above = false;
            return true;
        }
        return false;
    }

    /** Back to rest with no history; call when sampling (re)starts. */
    public void reset() {
        moving = false;
        above = false;
        aboveSince = 0;
        lastActivityAt = 0;
    }
}
