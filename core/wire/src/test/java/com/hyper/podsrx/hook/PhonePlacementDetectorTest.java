package com.hyper.podsrx.hook;

import static org.junit.Assert.*;
import org.junit.Test;

/**
 * The phone-placement state machine: a move must be sustained to count, then quiet for the
 * settle window before one "placed" event is reported. Plain JUnit, no Android.
 */
public class PhonePlacementDetectorTest {
    private static final double MOVE = 1.5; // m/s^2, comfortably over the move threshold
    private static final double QUIET = 0.05; // m/s^2, comfortably under the rest threshold

    private static boolean feed(PhonePlacementDetector d, double t, double ax, double ay, double az) {
        return d.onAcceleration(t, ax, ay, az);
    }

    private static boolean feedMag(PhonePlacementDetector d, double t, double magnitude) {
        return d.onAcceleration(t, magnitude, 0, 0);
    }

    @Test public void restNoiseNeverTriggers() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        for (int i = 0; i <= 500; i++) { // 10s at 50Hz of desk noise
            assertFalse(feed(d, i * 20, 0.08, 0.05, 0.1));
            assertFalse(d.moving());
        }
    }

    @Test public void aShortBumpDoesNotCountAsMoving() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        // 60ms bump at 2.0 m/s^2: under the 100ms confirmation.
        for (int i = 0; i < 4; i++) assertFalse(feedMag(d, i * 20, 2.0));
        assertFalse(d.moving());
        double t = 60;
        for (int i = 0; i < 300; i++) { t += 20; assertFalse(feedMag(d, t, QUIET)); }
    }

    @Test public void sustainedMotionThenQuietTriggersExactlyOnce() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        for (int i = 0; i < 15; i++) { feedMag(d, t, MOVE); t += 20; } // 300ms moving
        assertTrue("300ms of motion is moving", d.moving());
        // 2s of quiet: not yet (needs >= settleMillis after the last activity sample).
        int triggers = 0;
        double triggerAt = Double.NaN;
        for (int i = 0; i < 150; i++) {
            if (feedMag(d, t, QUIET)) { triggers++; triggerAt = t; }
            t += 20;
        }
        assertEquals("exactly one placed event", 1, triggers);
        assertFalse(d.moving());
        // last activity was at 280ms; quiet window ends at 2280ms.
        assertEquals(2280, triggerAt, 20);
        // And silence afterwards does not fire again.
        for (int i = 0; i < 200; i++) { t += 20; assertFalse(feedMag(d, t, QUIET)); }
    }

    @Test public void quietMustBeUninterrupted() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        for (int i = 0; i < 15; i++) { feedMag(d, t, MOVE); t += 20; }
        // 1.5s quiet, then a jolt, then quiet again: the countdown restarts at the jolt.
        for (int i = 0; i < 75; i++) { assertFalse(feedMag(d, t, QUIET)); t += 20; }
        assertFalse(feedMag(d, t, MOVE));
        double joltAt = t;
        t += 20;
        int triggers = 0;
        double triggerAt = Double.NaN;
        for (int i = 0; i < 130; i++) {
            if (feedMag(d, t, QUIET)) { triggers++; triggerAt = t; }
            t += 20;
        }
        assertEquals(1, triggers);
        assertTrue("trigger must wait a full settle window after the jolt", triggerAt - joltAt >= 2000);
    }

    @Test public void walkingSpikesNeverSettleUntilThePhoneIsPutDown() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        int triggers = 0;
        // 10s of walking: a 160ms step impulse every 400ms, quiet in between.
        for (int step = 0; step < 25; step++) {
            for (int i = 0; i < 8; i++) { if (feedMag(d, t, 1.8)) triggers++; t += 20; }
            for (int i = 0; i < 12; i++) { if (feedMag(d, t, QUIET)) triggers++; t += 20; }
            assertTrue("still moving while carried", d.moving());
        }
        assertEquals(0, triggers);
        // Put down: now it settles. The last spike was 12 quiet samples before the tail ends.
        double lastMove = t - 20 - 12 * 20;
        triggers = 0;
        double triggerAt = Double.NaN;
        for (int i = 0; i < 140; i++) {
            if (feedMag(d, t, QUIET)) { triggers++; triggerAt = t; }
            t += 20;
        }
        assertEquals(1, triggers);
        assertTrue(triggerAt >= lastMove + 2000 - 1);
    }

    @Test public void smallWobbleAboveRestKeepsTheClockFresh() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        for (int i = 0; i < 15; i++) { feedMag(d, t, MOVE); t += 20; }
        assertTrue(d.moving());
        // 0.25 m/s^2 every 400ms is above the 0.2 rest threshold: never settles.
        int triggers = 0;
        for (int i = 0; i < 500; i++) { // 10s
            double m = (i % 20 == 0) ? 0.25 : QUIET;
            if (feedMag(d, t, m)) triggers++;
            t += 20;
        }
        assertEquals(0, triggers);
        assertTrue(d.moving());
    }

    @Test public void carryingThePhoneIsMovingButAnUnmovedPhoneIsNot() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        // Lift: 0.9 m/s^2 (above 0.8) for 200ms.
        for (int i = 0; i < 10; i++) { feedMag(d, t, 0.9); t += 20; }
        assertTrue(d.moving());
        // Quiet tail is tracked in milliseconds.
        for (int i = 0; i < 30; i++) { feedMag(d, t, QUIET); t += 20; }
        assertEquals(600, d.quietMillis(t - 20), 20);
    }

    @Test public void quietMillisIsZeroAtRest() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        assertEquals(0, d.quietMillis(1000));
    }

    @Test public void resetForgetsAnOngoingMove() {
        PhonePlacementDetector d = new PhonePlacementDetector();
        double t = 0;
        for (int i = 0; i < 15; i++) { feedMag(d, t, MOVE); t += 20; }
        assertTrue(d.moving());
        d.reset();
        assertFalse(d.moving());
        int triggers = 0;
        for (int i = 0; i < 300; i++) { if (feedMag(d, t, QUIET)) triggers++; t += 20; }
        assertEquals("after reset the phone is at rest; nothing to report", 0, triggers);
    }

    @Test public void thresholdsMustBeOrdered() {
        try {
            new PhonePlacementDetector(0.2, 0.8, 100, 2000);
            fail("move <= rest should be rejected");
        } catch (IllegalArgumentException expected) { /* fine */ }
    }
}
