package com.hyper.podsrx.hook;

import static org.junit.Assert.*;
import org.junit.Test;

/**
 * {@link PhoneReanchorGate}: a placed phone re-anchors the stage only when the head has turned
 * since the phone went down and has then come to rest. The scenario that motivated the turn
 * requirement: with stillness alone, a head that never looked at the phone was re-anchored to
 * wherever it happened to be facing.
 */
public class PhoneReanchorGateTest {
    private static final double D = Math.PI / 180;

    private static double[] yaw(double deg) {
        double h = deg * D / 2, s = Math.sin(h);
        return new double[] {0, 0, s, Math.cos(h)};
    }

    /** Feeds the head at {@code deg} for {@code millis} in 50ms steps; true if the gate fired. */
    private static boolean feed(PhoneReanchorGate g, double[] t, double deg, long millis) {
        boolean fired = false;
        for (long m = 0; m < millis; m += 50) {
            double[] q = yaw(deg);
            if (g.onOrientation(t[0], q[0], q[1], q[2], q[3])) fired = true;
            t[0] += 50;
        }
        return fired;
    }

    /** Warms the stillness window at {@code deg}, then places the phone. */
    private static void place(PhoneReanchorGate g, double[] t, double deg) {
        assertFalse(feed(g, t, deg, 1000));
        g.phonePlaced();
        assertTrue(g.armed());
    }

    @Test public void nothingFiresWithoutAPlacedPhone() {
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        assertFalse(feed(g, t, 0, 1000));
        assertFalse(feed(g, t, 40, 1000));
        assertFalse(feed(g, t, 40, 1000));
        assertFalse(g.armed());
    }

    // ---- Rule 1: turned since the phone went down, then still -> re-anchor ----

    @Test public void headThatTurnsAwayAndSettlesReAnchors() {
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        place(g, t, 0);
        // The head turns away from the phone right after it is put down.
        assertFalse("no re-anchor while the head is turning", feed(g, t, 30, 400));
        assertTrue(g.armed());
        assertTrue("fires once the turned head has been still for the window", feed(g, t, 30, 900));
        assertFalse(g.armed());
        // Fires exactly once: the settled pose keeps arriving.
        assertFalse(feed(g, t, 30, 500));
    }

    @Test public void aTurnBackTowardThePhoneCountsTheSame() {
        // The user was looking elsewhere, put the phone down and looked over to it.
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        place(g, t, 35);
        assertFalse(feed(g, t, 35, 300));
        assertFalse(feed(g, t, 5, 300));
        assertTrue(feed(g, t, 5, 900));
    }

    @Test public void pitchTurnsCountAsTurning() {
        // Looking down at a phone laid flat is mostly a pitch, not a yaw.
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        double h = 20 * D / 2, s = Math.sin(h), c = Math.cos(h);
        for (int i = 0; i < 20; i++) { g.onOrientation(t[0], 0, 0, 0, 1); t[0] += 50; }
        g.phonePlaced();
        boolean fired = false;
        for (int i = 0; i < 30 && !fired; i++) { fired = g.onOrientation(t[0], s, 0, 0, c); t[0] += 50; }
        assertTrue("a nod of 20deg is a turn", fired);
    }

    // ---- Rule 2: never turned far enough -> nothing ----

    @Test public void aHeadThatNeverTurnedIsNotReAnchored() {
        // The phone is put down while the user keeps looking straight ahead.
        PhoneReanchorGate g = new PhoneReanchorGate(2 * D, 300, 10 * D, 1500);
        double[] t = {0};
        place(g, t, 0);
        assertFalse("a motionless head is not a look at the phone", feed(g, t, 0, 2200));
        assertFalse("gives up at the timeout", g.armed());
    }

    @Test public void aBobSmallerThanTheTurnThresholdIsNotALook() {
        // Putting a phone down nudges the head a few degrees; that must not count.
        PhoneReanchorGate g = new PhoneReanchorGate(2 * D, 300, 10 * D, 1500);
        double[] t = {0};
        place(g, t, 0);
        assertFalse(feed(g, t, 0, 200));
        assertFalse(feed(g, t, 6, 400));
        assertFalse(feed(g, t, 6, 1500));
        assertFalse(g.armed());
    }

    @Test public void turningAndReturningToTheOriginalFacingStillCountsAsTurned() {
        // The user glances over and back: the turn happened, and where the head ends up is the
        // facing to pin to. The gate must fire there rather than wait forever.
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        place(g, t, 0);
        assertFalse(feed(g, t, 20, 300));
        assertTrue(feed(g, t, 0, 900));
    }

    // ---- Rule 3: never settles -> nothing ----

    @Test public void aHeadThatNeverSettlesTimesOutWithoutFiring() {
        PhoneReanchorGate gate = new PhoneReanchorGate(2 * D, 300, 10 * D, 1500);
        double[] t = {0};
        double deg = 0;
        for (int i = 0; i < 20; i++) { deg += 1; feed(gate, t, deg, 50); }
        gate.phonePlaced();
        boolean fired = false;
        double armedAt = t[0];
        while (t[0] - armedAt < 2200) {
            deg += 3; // keeps turning: well past the threshold, never still
            double[] q = yaw(deg);
            if (gate.onOrientation(t[0], q[0], q[1], q[2], q[3])) fired = true;
            t[0] += 50;
        }
        assertFalse("never pin the stage to a head that will not settle", fired);
        assertFalse("gives up after the timeout", gate.armed());
    }

    @Test public void slowDriftIsNotStillness() {
        // 0.5deg per 50ms = 10deg/s: inside the per-sample tolerance but a real turn.
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        double deg = 0;
        for (int i = 0; i < 20; i++) { deg += 0.5; feed(g, t, deg, 50); }
        g.phonePlaced();
        boolean fired = false;
        for (int i = 0; i < 30; i++) {
            deg += 0.5;
            if (feed(g, t, deg, 50)) fired = true;
        }
        assertFalse("a slow turn must not be mistaken for stillness", fired);
        assertTrue(g.armed());
    }

    // ---- Lifecycle ----

    @Test public void rePlacingRestartsTheTurnMeasurement() {
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        place(g, t, 0);
        assertFalse(feed(g, t, 5, 300));
        g.phonePlaced(); // picked up and put down again: the turn is measured from here now
        assertTrue(g.armed());
        // The turn is now measured from 5deg; 20deg is 15deg away, enough.
        assertTrue(feed(g, t, 20, 900));
    }

    @Test public void resetClearsThePendingReAnchor() {
        PhoneReanchorGate g = new PhoneReanchorGate();
        double[] t = {0};
        place(g, t, 0);
        g.reset();
        assertFalse(g.armed());
        assertFalse("a reset gate never fires", feed(g, t, 30, 1500));
    }

    @Test public void constructorValidates() {
        try { new PhoneReanchorGate(0, 700, 10 * D, 15_000); fail(); } catch (IllegalArgumentException expected) { }
        try { new PhoneReanchorGate(2 * D, 0, 10 * D, 15_000); fail(); } catch (IllegalArgumentException expected) { }
        try { new PhoneReanchorGate(2 * D, 700, 0, 15_000); fail(); } catch (IllegalArgumentException expected) { }
        try { new PhoneReanchorGate(2 * D, 700, 10 * D, 0); fail(); } catch (IllegalArgumentException expected) { }
    }
}
