package com.hyper.podsrx.hook;

import static org.junit.Assert.*;
import org.junit.Test;

/** Plain JUnit: these classes are pure math with no Android dependency. */
public class PhoneAnchorTest {
    private static final double EPS = 1e-9;
    private static final double DEG = Math.PI / 180;
    private static final long WINDOW = PhoneAnchor.SCREEN_STILLNESS_WINDOW_MILLIS;

    /** Unit quaternion for a rotation of {@code deg} about the axis (x, y, z). */
    private static double[] axisAngle(double x, double y, double z, double deg) {
        double h = Math.toRadians(deg) / 2, s = Math.sin(h);
        return new double[] {x * s, y * s, z * s, Math.cos(h)};
    }

    private static double[] qmul(double[] a, double[] b) {
        return new double[] {
            a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
            a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
            a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
            a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]};
    }

    /**
     * The phone lying flat, turned {@code clockwiseDeg} as seen from above. Clockwise seen from
     * above is a negative rotation about world Up (+Z), because the world frame
     * (East, North, Up) is right-handed.
     */
    private static double[] flatTurned(double clockwiseDeg) {
        return axisAngle(0, 0, 1, -clockwiseDeg);
    }

    private static double degrees(double radians) { return Math.toDegrees(radians); }

    /** Radians of {@code deg}, for comparing against a value returned in radians. */
    private static double rad(double deg) { return Math.toRadians(deg); }

    /** Asserts an angle in radians equals {@code expectedDeg}, modulo a full turn. */
    private static void assertAngle(double expectedDeg, double actualRadians) {
        double diff = Math.IEEEremainder(degrees(actualRadians) - expectedDeg, 360.0);
        assertEquals("expected " + expectedDeg + "deg but got " + degrees(actualRadians) + "deg",
            0.0, diff, 1e-6);
    }

    // ---- heading ----

    @Test public void headingFollowsTheTopEdge() {
        double[] q = flatTurned(0);
        assertAngle(0, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
        q = flatTurned(90);
        assertAngle(90, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
        q = flatTurned(-90);
        assertAngle(-90, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
        q = flatTurned(180);
        assertAngle(180, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
    }

    @Test public void headingHoldsWhenThePhoneIsNotFlat() {
        // Standing upright, leaning back 10deg from vertical.
        double[] upright = axisAngle(1, 0, 0, 80);
        assertAngle(0, PhoneAnchor.headingOf(upright[0], upright[1], upright[2], upright[3]));
        // ...then turned 40deg clockwise.
        double[] q = qmul(flatTurned(40), upright);
        assertAngle(40, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
        // Flat, pitched 25deg, then turned 30deg clockwise.
        q = qmul(flatTurned(30), axisAngle(1, 0, 0, 25));
        assertAngle(30, PhoneAnchor.headingOf(q[0], q[1], q[2], q[3]));
    }

    // ---- PhoneAnchor ----

    /** Feeds {@code millis} worth of samples at 20ms, all at orientation {@code q}. */
    private static double hold(PhoneAnchor anchor, double[] q, double from, long millis) {
        double t = from;
        for (long m = 0; m < millis; m += 20) {
            t += 20;
            anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        }
        return t;
    }

    /** Rest long enough for the stillness window to have filled. */
    private static double rested(PhoneAnchor anchor, double[] q) {
        return hold(anchor, q, 0, 2 * WINDOW + 400);
    }

    @Test public void inertUntilAnchored() {
        PhoneAnchor anchor = new PhoneAnchor();
        double[] q = flatTurned(0);
        anchor.onRotationVector(q[0], q[1], q[2], q[3], 0);
        double[] hid = {0.1, 0.2, 0.3};
        anchor.apply(hid);
        assertEquals(0.3, hid[2], EPS);
        assertFalse(anchor.anchored());
    }

    @Test public void anchorWaitsForTheFirstSample() {
        PhoneAnchor anchor = new PhoneAnchor();
        anchor.anchor();
        assertTrue(anchor.anchored());
        assertFalse(anchor.hasHeading());
        double[] hid = {0, 0, 0.5};
        anchor.apply(hid);
        assertEquals(0.5, hid[2], EPS); // nothing to correct with yet

        double[] q = flatTurned(0);
        hold(anchor, q, 0, 400);
        assertTrue(anchor.hasHeading());
        assertEquals(0, anchor.delta(), EPS);
    }

    @Test public void turningThePhoneTurnsTheStageWithIt() {
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        assertFalse(anchor.phoneMoving());

        // Creeping along, a degree at a time, never more than 5deg from anything in the
        // window: the phone counts as still throughout and the stage follows it.
        double[] q = flatTurned(1);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        assertAngle(1, anchor.delta());   // delta() is in radians; assertAngle converts
        double[] hid = {0, 0, 0};
        anchor.apply(hid);
        assertAngle(-1, hid[2]); // the stage sits 1deg to the left relative to the head
    }

    @Test public void movingThePhoneReleasesTheStageUntilItRests() {
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();

        // Pick it up and swing it well past the threshold: the stage goes back to the head.
        double[] moved = flatTurned(60);
        t += 20;
        anchor.onRotationVector(moved[0], moved[1], moved[2], moved[3], (long) t);
        assertTrue(anchor.phoneMoving());
        assertEquals(0, anchor.delta(), EPS);
        double[] hid = {0, 0, 0.2};
        anchor.apply(hid);
        assertEquals(0.2, hid[2], EPS);

        // Put down at the new heading. Released until a full window passes with no movement.
        t = hold(anchor, moved, t, WINDOW - 2000);
        assertTrue("still inside the stillness window", anchor.phoneMoving());
        t = hold(anchor, moved, t, WINDOW);
        assertFalse("at rest for a full window", anchor.phoneMoving());
        assertEquals(0, anchor.delta(), 1e-9); // re-anchored: the stage sits on the phone again
    }

    @Test public void aSmallTurnRightAfterPuttingItDownIsIgnored() {
        // Once the phone rests somewhere new, that is where the stage should be — not wherever
        // it was pointing mid-air.
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] moved = flatTurned(60);
        t += 20;
        anchor.onRotationVector(moved[0], moved[1], moved[2], moved[3], (long) t);
        double[] resting = flatTurned(50);
        t = hold(anchor, resting, t, 2 * WINDOW + 400);
        assertFalse(anchor.phoneMoving());
        assertEquals(0, anchor.delta(), 1e-9);
    }

    @Test public void onlyYawIsTouched() {
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] q = flatTurned(3);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        double[] hid = {0.25, -0.5, 0.75};
        anchor.apply(hid);
        assertEquals(0.25, hid[0], EPS);
        assertEquals(-0.5, hid[1], EPS);
        assertAngle(degrees(0.75) - 3, hid[2]); // yaw in radians minus the phone's 3deg turn
    }

    @Test public void standingThePhoneUpDoesNotMoveTheStage() {
        // The phone is the sound source as an object: tilting it is not moving it... but it is
        // a large rotation, so the stillness gate releases the stage while it happens, and the
        // heading is unchanged once it rests again.
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] upright = qmul(flatTurned(0), axisAngle(1, 0, 0, 80));
        t += 20;
        anchor.onRotationVector(upright[0], upright[1], upright[2], upright[3], (long) t);
        assertTrue("a 80deg tilt is motion", anchor.phoneMoving());
        hold(anchor, upright, t, 2 * WINDOW + 400);
        assertFalse(anchor.phoneMoving());
        assertEquals(0, anchor.delta(), 1e-6);
    }

    @Test public void constantMagneticOffsetCancels() {
        // A pure heading question, so keep the turn inside the motion threshold: the point is
        // that both instances see the same 4deg difference and never the absolute 25deg.
        PhoneAnchor a = new PhoneAnchor();
        PhoneAnchor b = new PhoneAnchor();
        rested(a, flatTurned(0));
        rested(b, flatTurned(25)); // same physical spot, 25deg of magnetic offset
        a.anchor();
        b.anchor();
        double t = 20400;
        double[] a1 = flatTurned(4), b1 = flatTurned(29);
        t += 20;
        a.onRotationVector(a1[0], a1[1], a1[2], a1[3], (long) t);
        b.onRotationVector(b1[0], b1[1], b1[2], b1[3], (long) t);
        assertFalse(a.phoneMoving());
        assertEquals(a.delta(), b.delta(), 1e-9);
        assertAngle(4, a.delta());
    }

    @Test public void correctionWrapsAcrossNorth() {
        // Two degrees clockwise through north: a short way round, not 358deg the other way.
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(179));
        anchor.anchor();
        double[] q = flatTurned(-179);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        assertFalse(anchor.phoneMoving());
        assertAngle(2, anchor.delta());
        // And the same step the other way round the pole is minus two.
        anchor.reAnchor();
        t += 20;
        double[] back = flatTurned(179);
        anchor.onRotationVector(back[0], back[1], back[2], back[3], (long) t);
        assertAngle(-2, anchor.delta());
    }

    @Test public void aTurnPastTheThresholdReleasesThenReanchors() {
        // Turning the phone to a new heading is "moving it": the stage lets go while it turns
        // and lands on the new heading once it rests. It never shows the in-between angle.
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] q = flatTurned(10);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        assertTrue(anchor.phoneMoving());
        assertAngle(0, anchor.delta());
        hold(anchor, q, t, 2 * WINDOW + 400);
        assertFalse(anchor.phoneMoving());
        assertAngle(0, anchor.delta()); // now anchored at 10deg
        // From there, a small further turn is followed relative to the new anchor.
        double[] q2 = flatTurned(13);
        t += 2 * WINDOW + 400 + 20;
        anchor.onRotationVector(q2[0], q2[1], q2[2], q2[3], (long) t);
        assertFalse(anchor.phoneMoving());
        assertAngle(3, anchor.delta());
    }

    @Test public void releaseStopsCorrecting() {
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] q = flatTurned(3);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        anchor.release();
        assertFalse(anchor.anchored());
        double[] hid = {0, 0, 0.2};
        anchor.apply(hid);
        assertEquals(0.2, hid[2], EPS);
    }

    @Test public void reAnchorUsesTheCurrentHeading() {
        PhoneAnchor anchor = new PhoneAnchor();
        double t = rested(anchor, flatTurned(0));
        anchor.anchor();
        double[] q = flatTurned(3);
        t += 20;
        anchor.onRotationVector(q[0], q[1], q[2], q[3], (long) t);
        assertAngle(3, anchor.delta());
        anchor.reAnchor();
        assertEquals(0, anchor.delta(), EPS);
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

    @Test public void wrapping() {
        assertEquals(Math.PI, PhoneAnchor.wrapAngle(3 * Math.PI), 1e-9);
        assertEquals(-Math.PI, PhoneAnchor.wrapAngle(-3 * Math.PI), 1e-9);
        assertEquals(0.5, PhoneAnchor.wrapAngle(0.5), 0);
    }
}
