package com.hyper.podsrx.hook;

import static org.junit.Assert.*;
import org.junit.Test;

/**
 * The shared stage math in front of the renderer: the AOSP ports ({@link PoseDriftCompensator},
 * {@link StillnessDetector}) and the Apple-style {@link BleedToZero} / {@link StageOrigin}.
 * Plain JUnit: these classes are pure math with no Android dependency.
 */
public class StageOriginTest {
    private static final double EPS = 1e-9;
    private static final double DEG = Math.PI / 180;

    /** Unit quaternion for a rotation of {@code deg} about the axis (x, y, z). */
    private static double[] axisAngle(double x, double y, double z, double deg) {
        double h = Math.toRadians(deg) / 2, s = Math.sin(h);
        return new double[] {x * s, y * s, z * s, Math.cos(h)};
    }

    private static double degrees(double radians) { return Math.toDegrees(radians); }

    /** Rotation angle of a quaternion, in radians. */
    private static double angleOf(double[] q) {
        double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2]);
        return 2 * Math.atan2(n, Math.abs(q[3]));
    }

    private static double angleDeg(double[] q) { return degrees(angleOf(q)); }

    /** Asserts two quaternions are the same rotation (q and -q included). */
    private static void assertSameRotation(double[] expected, double[] actual, double toleranceDeg) {
        double dot = Math.abs(expected[0] * actual[0] + expected[1] * actual[1]
            + expected[2] * actual[2] + expected[3] * actual[3]);
        double diff = 2 * Math.toDegrees(Math.acos(Math.min(1.0, dot)));
        assertEquals("rotation differs by " + diff + "deg", 0.0, diff, toleranceDeg);
    }

    // ---- StageOrigin: ordinary tracking through the drift compensator ----

    @Test public void recentTurnPassesThroughAtOnce() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(0, 0, 1, 40);
        double[] out = origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        // The fresh delta is applied whole; the 60s decay only eats an offset on later samples.
        assertEquals(40.0, angleDeg(out), 1e-6);
        assertTrue("yaw stays a pure rotation about Z", Math.abs(out[0]) < EPS && Math.abs(out[1]) < EPS);
    }

    @Test public void pitchPassesThroughToo() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(1, 0, 0, 25);
        double[] out = origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        assertEquals(25.0, angleDeg(out), 1e-6);
        assertEquals(q[0], out[0], 1e-6);
        assertEquals(0, out[1], EPS);
        assertEquals(0, out[2], EPS);
    }

    @Test public void recenterJumpsToThePresentFacing() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(0, 0, 1, 60);
        origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        origin.recenter();
        double[] out = origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        assertEquals(0, angleDeg(out), 1e-6);
        assertFalse(origin.bleeding());
        assertEquals(0, origin.pendingDegrees(), EPS);
    }

    // ---- StageOrigin: Apple-style smooth re-anchor ----

    @Test public void reanchorStartsWhereTheStageWasAndBleedsToTheNewFacing() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(0, 0, 1, 30);
        double[] before = origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        assertEquals(30, angleDeg(before), 1e-6);

        origin.reanchor(200);
        assertTrue("an offset of 30deg has something to bleed", origin.bleeding());
        // Continuity: the sample right after the trigger shows the same pose, no jump.
        double[] at = origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        assertSameRotation(before, at, 1e-6);

        double t = 200, previous = angleDeg(at);
        double atOneSecond = Double.NaN;
        for (int i = 1; i <= 25; i++) {
            t += 100;
            double[] out = origin.onOrientation(t, q[0], q[1], q[2], q[3]);
            double deg = angleDeg(out);
            assertTrue("bleed must not grow: " + previous + " -> " + deg, deg <= previous + 1e-6);
            previous = deg;
            if (i == 10) atOneSecond = deg; // 1s in: 30 * exp(-1) = 11.04deg exact; stepped 100ms
        }
        assertEquals("about 11deg left after one second", 11.04, atOneSecond, 0.8);
        assertEquals("a 30deg offset finishes in about 2.1s", 0, previous, 1e-3);
        assertFalse(origin.bleeding());
    }

    @Test public void headTurnsDuringABleedStillPassThrough() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q40 = axisAngle(0, 0, 1, 40);
        origin.onOrientation(200, q40[0], q40[1], q40[2], q40[3]);
        origin.reanchor(200);
        double t = 200;
        // Stay still until the bleed is over, then turn 10deg more.
        for (int i = 0; i < 30; i++) {
            t += 100;
            origin.onOrientation(t, q40[0], q40[1], q40[2], q40[3]);
        }
        assertFalse(origin.bleeding());
        double[] q50 = axisAngle(0, 0, 1, 50);
        double[] out = origin.onOrientation(t + 20, q50[0], q50[1], q50[2], q50[3]);
        assertEquals("from the pinned facing the head is now 10deg round", 10, angleDeg(out), 0.1);
    }

    /** Signed yaw of a quaternion about Z, in degrees, in (-180, 180]. */
    private static double signedYawDeg(double[] q) {
        if (q[3] < 0) q = new double[] {-q[0], -q[1], -q[2], -q[3]};
        return Math.toDegrees(2 * Math.atan2(q[2], q[3]));
    }

    /**
     * Regression for the "mirrored" report: after any number of re-anchors the sign of a head
     * turn must be the same as in plain tracking, so the stage never follows the head.
     */
    @Test public void turnDirectionIsIdenticalBeforeAndAfterReanchor() {
        double[] t = {0};
        StageOrigin plain = new StageOrigin(), pinned = new StageOrigin();
        plain.onOrientation(0, 0, 0, 0, 1);
        pinned.onOrientation(0, 0, 0, 0, 1);
        // Hold +40, then pin there and let the bleed finish.
        double[] q40 = axisAngle(0, 0, 1, 40);
        pinned.onOrientation(20, q40[0], q40[1], q40[2], q40[3]);
        pinned.reanchor(20);
        for (int i = 0; i < 40; i++) pinned.onOrientation(20 + i * 100, q40[0], q40[1], q40[2], q40[3]);
        assertFalse(pinned.bleeding());

        // Same relative head movement from each one's own origin: +10, +20, back to 0, -10, -20.
        double[] offsets = {10, 20, 0, -10, -20};
        for (double offset : offsets) {
            double[] q = axisAngle(0, 0, 1, offset);
            double[] qp = axisAngle(0, 0, 1, 40 + offset);
            double[] a = plain.onOrientation(t[0], q[0], q[1], q[2], q[3]);
            double[] b = pinned.onOrientation(t[0], qp[0], qp[1], qp[2], qp[3]);
            t[0] += 20;
            // The 60s drift decay shaves a few thousandths of a degree off each sample.
            assertEquals("plain tracking keeps the sign of the turn", offset, signedYawDeg(a), 0.05);
            assertEquals("pinned tracking must keep the same sign", signedYawDeg(a), signedYawDeg(b), 1e-6);
        }
    }

    /** During a bleed the output moves monotonically toward identity, never past it. */
    @Test public void bleedIsMonotonicAndLandsOnZero() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(0, 0, 1, -35);
        origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        origin.reanchor(200);
        double t = 200, previous = -35;
        for (int i = 0; i < 60; i++) {
            t += 50;
            double now = signedYawDeg(origin.onOrientation(t, q[0], q[1], q[2], q[3]));
            // The bleed clears itself at its epsilon, so the last step may land exactly on 0.
            assertTrue("must head toward zero without overshoot: " + previous + " -> " + now,
                Math.abs(now) <= Math.abs(previous) + 1e-6 && (now == 0 || Math.signum(now) == Math.signum(previous)));
            previous = now;
            if (previous == 0) break;
        }
        assertEquals(0, previous, 1e-6);
        assertFalse(origin.bleeding());
    }

    @Test public void recenterDuringABleedCancelsIt() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q = axisAngle(0, 0, 1, 60);
        origin.onOrientation(200, q[0], q[1], q[2], q[3]);
        origin.reanchor(200);
        origin.onOrientation(300, q[0], q[1], q[2], q[3]);
        assertTrue(origin.bleeding());
        origin.recenter();
        assertFalse(origin.bleeding());
        double[] out = origin.onOrientation(300, q[0], q[1], q[2], q[3]);
        assertEquals(0, angleDeg(out), 1e-6);
    }

    @Test public void reanchorWithNothingAccumulatedIsInstant() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        origin.reanchor(100);
        assertFalse(origin.bleeding());
        double[] out = origin.onOrientation(120, 0, 0, 0, 1);
        assertEquals(1.0, out[3], EPS);
    }

    @Test public void reanchorBeforeAnyPoseDoesNotBleed() {
        StageOrigin origin = new StageOrigin();
        origin.reanchor(100);
        assertFalse(origin.bleeding());
    }

    @Test public void aSecondReanchorMidBleedStartsFromWhatIsShownNow() {
        StageOrigin origin = new StageOrigin();
        origin.onOrientation(0, 0, 0, 0, 1);
        double[] q60 = axisAngle(0, 0, 1, 60);
        origin.onOrientation(200, q60[0], q60[1], q60[2], q60[3]);
        origin.reanchor(200);
        double t = 200;
        double[] shown = null;
        for (int i = 0; i < 5; i++) {
            t += 100;
            shown = origin.onOrientation(t, q60[0], q60[1], q60[2], q60[3]);
        }
        assertTrue(origin.bleeding());
        origin.reanchor(t);
        double[] cont = origin.onOrientation(t, q60[0], q60[1], q60[2], q60[3]);
        assertSameRotation(shown, cont, 1e-6);
        assertTrue(origin.bleeding());
        assertEquals(angleDeg(shown), origin.pendingDegrees(), 1e-6);
    }

    // ---- BleedToZero ----

    @Test public void bleedRateGrowsWithTheAngle() {
        assertEquals(BleedToZero.SLOW_RATE_DEG_PER_S, BleedToZero.rateDegPerSecond(5), EPS);
        assertEquals(BleedToZero.SLOW_RATE_DEG_PER_S, BleedToZero.rateDegPerSecond(10), EPS);
        assertEquals(35.0, BleedToZero.rateDegPerSecond(35), 1e-9); // linear between 10 and 60 deg: 10..60 deg/s
        assertEquals(BleedToZero.FAST_RATE_DEG_PER_S, BleedToZero.rateDegPerSecond(60), EPS);
        assertEquals(BleedToZero.FAST_RATE_DEG_PER_S, BleedToZero.rateDegPerSecond(120), EPS);
    }

    @Test public void smallAnglesBleedSlowerThanLargeOnes() {
        double smallDuration = timeToRetire(10);
        double largeDuration = timeToRetire(60);
        assertTrue("10deg should take about 1s, got " + smallDuration, smallDuration > 0.9 && smallDuration < 1.2);
        assertTrue("60deg should take about 2.8s, got " + largeDuration, largeDuration > 2.5 && largeDuration < 3.1);
        // A 60deg correction retires 6x the angle in well under 6x the time.
        assertTrue(largeDuration < 4 * smallDuration);
    }

    /** Feeds a pure yaw correction of {@code deg} in 10ms steps until it reaches identity. */
    private static double timeToRetire(double deg) {
        BleedToZero bleed = new BleedToZero();
        double[] q = axisAngle(0, 0, 1, deg);
        double t = 0;
        bleed.start(t, q[0], q[1], q[2], q[3]);
        double[] last = null;
        while (bleed.active() && t < 20_000) {
            t += 10;
            last = bleed.advance(t);
        }
        assertNotNull(last);
        assertFalse(bleed.active());
        return t / 1000.0;
    }

    @Test public void bleedKeepsItsAxisAndIsAUnitQuaternion() {
        BleedToZero bleed = new BleedToZero();
        double[] q = axisAngle(0.6, 0, 0.8, 40); // tilted axis: a 3D correction, not only yaw
        bleed.start(0, q[0], q[1], q[2], q[3]);
        double[] k = bleed.advance(500);
        double norm = Math.sqrt(k[0] * k[0] + k[1] * k[1] + k[2] * k[2] + k[3] * k[3]);
        assertEquals(1.0, norm, 1e-9);
        // Same axis direction and sin/cos relation: x:y:z stays 0.6:0:0.8.
        double v = Math.sqrt(k[0] * k[0] + k[1] * k[1] + k[2] * k[2]);
        assertEquals(0.6, k[0] / v, 1e-6);
        assertEquals(0, k[1] / v, 1e-6);
        assertEquals(0.8, k[2] / v, 1e-6);
        assertTrue(angleOf(k) < 40 * DEG);
    }

    @Test public void identityCorrectionClearsTheBleed() {
        BleedToZero bleed = new BleedToZero();
        bleed.start(0, 0, 0, 0, 1);
        assertFalse(bleed.active());
        double[] k = bleed.advance(100);
        assertEquals(1.0, k[3], EPS);
        assertEquals(0, bleed.remainingAngle(), EPS);
    }

    @Test public void negativeSignQuaternionIsTheSameZeroOffset() {
        BleedToZero bleed = new BleedToZero();
        // q and -q are the same rotation; (-q) is nothing to retire.
        bleed.start(0, 0, 0, 0, -1);
        assertFalse(bleed.active());
    }

    @Test public void aStalledClockFinishesTheBleedAndRepeatedTimestampsChangeNothing() {
        BleedToZero bleed = new BleedToZero();
        double[] q = axisAngle(0, 0, 1, 30);
        bleed.start(1000, q[0], q[1], q[2], q[3]);
        double[] a = bleed.advance(1000);
        assertEquals(30, degrees(angleOf(a)), 1e-6);
        double[] b = bleed.advance(900); // timestamp moved backwards: no change, clock resyncs
        assertEquals(30, degrees(angleOf(b)), 1e-6);
        double[] c = bleed.advance(5000); // long gap: retired
        assertEquals(1.0, c[3], EPS);
        assertFalse(bleed.active());
    }

    // ---- StillnessDetector (platform semantics) ----

    private static StillnessDetector detector(long windowMillis, double translationThreshold) {
        StillnessDetector.Options o = new StillnessDetector.Options();
        o.windowDurationMillis = windowMillis;
        o.rotationalThreshold = 5 * DEG;
        o.translationalThreshold = translationThreshold;
        return new StillnessDetector(o);
    }

    private static void feed(StillnessDetector d, double deg, double t) {
        double[] q = axisAngle(0, 0, 1, deg);
        d.setInput(t, StillnessDetector.Pose.rotation(q[0], q[1], q[2], q[3]));
    }

    @Test public void stillnessReportsTheDefaultBeforeTheWindowFills() {
        StillnessDetector d = detector(1000, Double.POSITIVE_INFINITY);
        feed(d, 60, 0); // far from identity, but the window has not filled yet
        assertTrue(d.calculate(0));
    }

    @Test public void stillnessDetectsMotionAndHoldsItForTheWindow() {
        StillnessDetector d = detector(1000, Double.POSITIVE_INFINITY);
        double t = 0;
        for (int i = 0; i < 100; i++) { t += 20; feed(d, 0, t); }
        assertTrue(d.calculate(t));

        feed(d, 30, t += 20);
        assertFalse("the instant it moves", d.calculate(t));
        for (int i = 0; i < 48; i++) { t += 20; feed(d, 30, t); }
        assertFalse("held still 960ms: still suppressed", d.calculate(t));
        for (int i = 0; i < 10; i++) { t += 20; feed(d, 30, t); }
        assertTrue("past the window: still again", d.calculate(t));
    }

    @Test public void aSmallRotationCountsAsStill() {
        StillnessDetector d = detector(1000, Double.POSITIVE_INFINITY);
        double t = 0;
        for (int i = 0; i < 100; i++) { t += 20; feed(d, 0, t); }
        for (int i = 0; i < 100; i++) { t += 20; feed(d, 3, t); }
        assertTrue(d.calculate(t));
    }

    @Test public void aSignFlipAcrossTheWrapIsNotMotion() {
        // Regression: q and -q are the same rotation, but an unsigned dot product calls them
        // 180deg apart. A heading crossing 180deg flips the sign, which used to read as the
        // phone being moved and released the stage for a whole window.
        StillnessDetector d = detector(1000, Double.POSITIVE_INFINITY);
        double[] q = axisAngle(0, 0, 1, 179);
        double t = 0;
        for (int i = 0; i < 100; i++) { t += 20; d.setInput(t, StillnessDetector.Pose.rotation(q[0], q[1], q[2], q[3])); }
        assertTrue(d.calculate(t));
        double[] same = {-q[0], -q[1], -q[2], -q[3]}; // identical rotation, opposite sign
        t += 20;
        d.setInput(t, StillnessDetector.Pose.rotation(same[0], same[1], same[2], same[3]));
        assertTrue("a sign flip is not motion", d.calculate(t));
    }

    @Test public void translationIsJudgedToo() {
        StillnessDetector d = detector(1000, 0.1);
        double t = 0;
        for (int i = 0; i < 100; i++) { t += 20; d.setInput(t, new StillnessDetector.Pose(0, 0, 0, 1, 0, 0, 0)); }
        assertTrue(d.calculate(t));
        t += 20;
        d.setInput(t, new StillnessDetector.Pose(0, 0, 0, 1, 0.05, 0.04, 0.04)); // L1 = 0.13 > 0.1
        assertFalse(d.calculate(t));
    }

    @Test public void resetForgetsHistory() {
        StillnessDetector d = detector(1000, Double.POSITIVE_INFINITY);
        double t = 0;
        for (int i = 0; i < 100; i++) { t += 20; feed(d, 0, t); }
        feed(d, 30, t += 20);
        assertFalse(d.calculate(t));
        d.reset();
        feed(d, 30, t += 20);
        assertTrue("back to the default until the window refills", d.calculate(t));
    }

    // ---- PoseDriftCompensator ----

    @Test public void recentMovementPassesThrough() {
        PoseDriftCompensator c = new PoseDriftCompensator();
        double[] right = axisAngle(0, 0, 1, 90);
        c.setInput(0, 0, 0, 0, 1);
        c.setInput(100, right[0], right[1], right[2], right[3]);
        assertEquals(90, degrees(c.heldAngle()), 1e-6);
    }

    @Test public void aHeldOffsetDecaysWithTheTimeConstant() {
        PoseDriftCompensator c = new PoseDriftCompensator(); // 60s constant
        double[] right = axisAngle(0, 0, 1, 90);
        c.setInput(0, 0, 0, 0, 1);
        double t = 100;
        c.setInput(t, right[0], right[1], right[2], right[3]);
        for (int i = 0; i < 600; i++) { t += 100; c.setInput(t, right[0], right[1], right[2], right[3]); }
        assertEquals(90 / Math.E, degrees(c.heldAngle()), 0.05);
        for (int i = 0; i < 6000; i++) { t += 100; c.setInput(t, right[0], right[1], right[2], right[3]); }
        assertEquals(0, degrees(c.heldAngle()), 0.05);
    }

    @Test public void aSlowTurnIsBarelyAttenuated() {
        // 10deg over 4s in 0.05deg steps. Each step is decayed for the remaining time, so the
        // exact result is 0.05 * sum(exp(-(T - t_i) / 60s)), about 3% below the full 10deg.
        PoseDriftCompensator c = new PoseDriftCompensator();
        c.setInput(0, 0, 0, 0, 1);
        double t = 0, deg = 0;
        for (int i = 0; i < 200; i++) {
            t += 20; deg += 0.05;
            double[] q = axisAngle(0, 0, 1, deg);
            c.setInput(t, q[0], q[1], q[2], q[3]);
        }
        double expectedDeg = 0;
        for (int i = 1; i <= 200; i++) expectedDeg += 0.05 * Math.exp(-(t - i * 20.0) / PoseDriftCompensator.DEFAULT_ROTATIONAL_TIME_CONSTANT_MILLIS);
        assertEquals(expectedDeg, degrees(c.heldAngle()), 1e-6);
        assertTrue("should pass most of the turn through: " + degrees(c.heldAngle()),
            degrees(c.heldAngle()) > 9.5 && degrees(c.heldAngle()) < 10.0);
    }

    @Test public void driftResetStartsOver() {
        PoseDriftCompensator c = new PoseDriftCompensator();
        double[] right = axisAngle(0, 0, 1, 90);
        c.setInput(0, 0, 0, 0, 1);
        c.setInput(100, right[0], right[1], right[2], right[3]);
        c.reset();
        assertEquals(0, degrees(c.heldAngle()), EPS);
        c.setInput(200, right[0], right[1], right[2], right[3]); // first input only seeds
        assertEquals(0, degrees(c.heldAngle()), EPS);
    }

    @Test public void outputStaysAUnitQuaternion() {
        PoseDriftCompensator c = new PoseDriftCompensator();
        c.setInput(0, 0, 0, 0, 1);
        double t = 0;
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < 2000; i++) {
            t += 50;
            double[] q = axisAngle(random.nextGaussian(), random.nextGaussian(), random.nextGaussian(), 40);
            double n = Math.sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]);
            c.setInput(t, q[0] / n, q[1] / n, q[2] / n, q[3] / n);
            double[] o = c.getOutput();
            double m = Math.sqrt(o[0] * o[0] + o[1] * o[1] + o[2] * o[2] + o[3] * o[3]);
            assertEquals(1.0, m, 1e-9);
        }
    }
}
