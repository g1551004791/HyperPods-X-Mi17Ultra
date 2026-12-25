package com.hyper.podsrx.hook;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * Detects whether a pose stream has stopped moving.
 *
 * <p>Port of Android's {@code media/libheadtracking/StillnessDetector} (Apache-2.0), the
 * stillness detector behind the platform's spatial-audio head tracking. It is fed poses, not
 * raw sensor readings: a fused orientation is already steady at rest, and judging "motion" from
 * accelerometer force is both noisier and blind to slow rotation.
 *
 * <p>A pose is "still" when every sample inside the time window is close to the newest one.
 * Once any sample is found to have moved, stillness is suppressed until that sample's timestamp
 * plus the window duration has passed, so a brief wobble is not instantly forgotten.
 *
 * <p>Not thread-safe; callers synchronize on their own engine.
 */
public final class StillnessDetector {
    public static final class Options {
        /** Look-back window in milliseconds. Zero disables the detector (always full). */
        public long windowDurationMillis;
        /** Largest translation, in meters, still counted as "the same place". */
        public double translationalThreshold = Double.POSITIVE_INFINITY;
        /** Largest rotation, in radians, still counted as "the same orientation". */
        public double rotationalThreshold = Double.POSITIVE_INFINITY;
        /** State reported before the window has filled once. */
        public boolean defaultValue = true;
    }

    private final Options options;
    private final double cosHalfRotationalThreshold;
    private final ArrayDeque<Sample> fifo = new ArrayDeque<>();
    private boolean windowFull;
    /** Timestamp at which motion-induced suppression expires; NaN when not suppressing. */
    private double suppressionDeadline = Double.NaN;
    private boolean currentState;
    private boolean previousState;

    private static final class Sample {
        final double timestamp;
        final StillnessDetector.Pose pose;
        Sample(double timestamp, StillnessDetector.Pose pose) { this.timestamp = timestamp; this.pose = pose; }
    }

    /** A rigid pose: unit quaternion (x, y, z, w) plus translation (x, y, z). */
    public static final class Pose {
        public final double qx, qy, qz, qw;
        public final double tx, ty, tz;

        public Pose(double qx, double qy, double qz, double qw, double tx, double ty, double tz) {
            this.qx = qx; this.qy = qy; this.qz = qz; this.qw = qw;
            this.tx = tx; this.ty = ty; this.tz = tz;
        }

        /** Rotation-only pose. */
        public static Pose rotation(double x, double y, double z, double w) {
            return new Pose(x, y, z, w, 0, 0, 0);
        }

        @Override public String toString() {
            return "q=(" + qx + "," + qy + "," + qz + "," + qw + ") t=(" + tx + "," + ty + "," + tz + ")";
        }
    }

    public StillnessDetector(Options options) {
        this.options = options;
        cosHalfRotationalThreshold = Math.cos(options.rotationalThreshold / 2);
        reset();
    }

    /** Forgets all history and returns to the default state. */
    public void reset() {
        fifo.clear();
        windowFull = false;
        suppressionDeadline = Double.NaN;
        // A "true" state indicates stillness is detected (default = true).
        currentState = options.defaultValue;
        previousState = options.defaultValue;
    }

    /** Adds a sample, in any order of arrival provided timestamps are monotonic. */
    public void setInput(double timestamp, Pose pose) {
        fifo.addLast(new Sample(timestamp, pose));
        discardOld(timestamp);
    }

    /** The state before the most recent {@link #calculate}; lets callers see transitions. */
    public boolean getPreviousState() { return previousState; }

    /** Recomputes stillness as of the given time and returns it. */
    public boolean calculate(double timestamp) {
        // Move the current stillness state to the previous state. This allows us to detect
        // transitions into and out of stillness.
        previousState = currentState;

        discardOld(timestamp);

        // Check whether all the poses in the queue are in the proximity of the new one. Go from
        // the end to find the most recent pose that violated stillness, and extend the
        // suppression deadline if the new one ends later than the current one.
        boolean moved = false;
        if (!fifo.isEmpty()) {
            final Pose newest = fifo.getLast().pose;
            // Walk backwards from the second-newest sample.
            Iterator<Sample> it = fifo.descendingIterator();
            it.next();
            while (it.hasNext()) {
                Sample event = it.next();
                if (!areNear(event.pose, newest)) {
                    // Enable suppression for the duration of the window.
                    double deadline = event.timestamp + options.windowDurationMillis;
                    if (Double.isNaN(suppressionDeadline) || suppressionDeadline < deadline) {
                        suppressionDeadline = deadline;
                    }
                    moved = true;
                    break;
                }
            }
        }

        // If the window has not been full, return the default value.
        if (!windowFull) {
            currentState = options.defaultValue;
        }
        // Force "in motion" while the suppression deadline is active.
        else if (!Double.isNaN(suppressionDeadline)) {
            currentState = false;
        } else {
            currentState = !moved;
        }
        return currentState;
    }

    private void discardOld(double timestamp) {
        // Handle the special case of the window duration being zero (always considered full).
        if (options.windowDurationMillis == 0) {
            fifo.clear();
            windowFull = true;
        }

        // Remove any events from the queue that are older than the window. If there were any
        // such events we consider the window full.
        final double windowStart = timestamp - options.windowDurationMillis;
        while (!fifo.isEmpty() && fifo.getFirst().timestamp <= windowStart) {
            windowFull = true;
            fifo.removeFirst();
        }

        // Expire the suppression deadline.
        if (!Double.isNaN(suppressionDeadline) && suppressionDeadline <= timestamp) {
            suppressionDeadline = Double.NaN;
        }
    }

    private boolean areNear(Pose a, Pose b) {
        // Translation: L1 norm, an upper bound on the true distance, so this errs toward
        // "not near" (i.e. toward reporting motion).
        if (Math.abs(a.tx - b.tx) + Math.abs(a.ty - b.ty) + Math.abs(a.tz - b.tz)
            > options.translationalThreshold) {
            return false;
        }
        // Orientation: the angle x between the quaternions exceeds the threshold iff
        // cos(x/2) < cos(threshold/2), and cos(x/2) is their dot product. q and -q are the
        // same rotation and sensors may flip the sign across a wrap (a heading crossing 180deg
        // does), so compare the magnitude of the dot product.
        if (Math.abs(dot(a, b)) < cosHalfRotationalThreshold) return false;
        return true;
    }

    private static double dot(Pose a, Pose b) {
        return a.qx * b.qx + a.qy * b.qy + a.qz * b.qz + a.qw * b.qw;
    }
}
