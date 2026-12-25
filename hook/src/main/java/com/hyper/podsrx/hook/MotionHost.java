package com.hyper.podsrx.hook;

import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Hub-side head-tracking engine. Lives in the persistent com.xiaomi.bluetooth process so the
 * calibrated pose stream keeps flowing to the Dolby renderer after the app is killed. Decodes
 * SensorDataWX motion reports (wire layout researched by FIocker/aap-head-tracker and
 * Untrosss/HeadTracker, rewritten here in Java), applies the app-authored calibration matrix
 * and submits the resulting axis-angle vector to the Dolby renderer via {@link SpatialLink}.
 *
 * Modes: when the app's pose session is live the hub stays idle (the app forwards poses via
 * SpatialWire.POSE as before); when the app is gone and the persisted preference asks for
 * head tracking, the hub owns the RTBuddy subscription itself.
 */
final class MotionHost {
    private static final byte[] AACP_HEADER = {4, 0, 4, 0};

    private final SpatialLink spatialLink;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    /**
     * The hub's own private preferences. LSPosed remote preferences are read-only in the host
     * process, so the inputs the app hands over are persisted here to survive a hub restart.
     */
    private final SharedPreferences config;
    private String address;

    private float[] matrix;
    /** The matrix as the app serialized it; null when absent or unparsable. */
    private String matrixRaw;
    /** True once the preference and a valid matrix are both present. */
    private boolean requested;
    private boolean forwarding;

    // "Aim at phone", drift compensation and the smooth re-anchor share their math with the
    // app through StageOrigin (an AOSP libheadtracking port plus Apple's bleed-to-zero), so
    // the stage does not jump when the hub takes over from the app.
    private final StageOrigin stage = new StageOrigin();
    /** True while "aim at phone" is on: the phone being put down re-pins the stage. */
    private boolean phoneAnchored;
    /** Watches the phone's linear acceleration while the hub owns the stage with aim-at-phone on. */
    private final PhonePlacementDetector placement = new PhonePlacementDetector();
    /** Holds a placed phone's re-anchor until the head has turned since and is still (a look at the phone). */
    private final PhoneReanchorGate gate = new PhoneReanchorGate();
    private SensorManager sensors;
    private Sensor placementSensor;
    private int placementSensorType;
    private final float[] placementGravity = new float[3];

    private final SensorEventListener placementListener = new SensorEventListener() {
        @Override public void onSensorChanged(SensorEvent event) {
            if (placementSensor == null || event.sensor.getType() != placementSensorType) return;
            float[] v = event.values;
            double ax = v[0], ay = v[1], az = v[2];
            if (placementSensorType == Sensor.TYPE_ACCELEROMETER) {
                // No linear-acceleration sensor: take gravity out with a low-pass.
                for (int i = 0; i < 3; i++) placementGravity[i] += 0.2f * (v[i] - placementGravity[i]);
                ax -= placementGravity[0]; ay -= placementGravity[1]; az -= placementGravity[2];
            }
            synchronized (MotionHost.this) {
                boolean placed = placement.onAcceleration(event.timestamp / 1_000_000.0, ax, ay, az);
                // The phone is down, but the head is usually still turning away from it: arm
                // the re-anchor and let the pose stream fire it once the head settles too.
                if (placed && forwarding && phoneAnchored) gate.phonePlaced();
            }
        }
        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { /* magnitude only */ }
    };

    // Decode state.
    private long lastPoseAt;
    private int poses;
    private long poseSequence = 100;

    MotionHost(Context context, SpatialLink spatialLink) {
        this.context = context;
        this.spatialLink = spatialLink;
        config = context.getSharedPreferences("hyperpods_motion", Context.MODE_PRIVATE);
    }

    /** Loads the persisted inputs after a hub restart (no app handshake yet). */
    synchronized void attach() {
        reload();
    }

    /** Applies the head-tracking inputs the app sent in its HELLO handshake. */
    synchronized void configure(String matrixRaw, boolean headTracking) {
        this.matrixRaw = matrixRaw;
        matrix = matrixRaw == null ? null : parseMatrix(matrixRaw);
        requested = headTracking && matrix != null;
        // Persist into the hub's own preferences so a hub restart recovers without the app.
        if (config != null) {
            config.edit()
                .putBoolean("standalone_head_tracking", requested)
                .putString("spatial_calibration_matrix", matrixRaw)
                .apply();
        }
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "configure via hello: headTracking=" + headTracking
            + " matrix=" + (matrixRaw != null ? "present" : "absent") + " parsed=" + (matrix != null) + " owns=" + requested);
        if (!requested) stopForwardingNow();
    }

    /** Re-reads the persisted inputs; used after a hub restart when no handshake has arrived yet. */
    synchronized void reload() {
        if (config == null) return;
        String raw = config.getString("spatial_calibration_matrix", null);
        boolean wanted = config.getBoolean("standalone_head_tracking", false);
        matrixRaw = raw;
        matrix = raw == null ? null : parseMatrix(raw);
        requested = wanted && matrix != null;
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "reload from prefs: wanted=" + wanted
            + " matrix=" + (raw != null ? "present" : "absent") + " owns=" + requested);
        if (!requested) stopForwardingNow();
    }

    /**
     * Starts or stops pinning the sound stage to the phone. Turning it on pins the phone's
     * direction to where the head faces right now, at once; from then on a phone that is put
     * down re-pins it smoothly (bleed-to-zero) once the head is still. Turning it off leaves
     * the stage where it is and plain head tracking continues from there.
     */
    synchronized void anchorToPhone(boolean enabled) {
        phoneAnchored = enabled;
        // Turning it on is a deliberate act done while looking at the phone, so the present
        // facing becomes the phone's direction at once. Only an automatic re-pin after the
        // phone was put down bleeds, since nothing the user did asks for that move.
        if (enabled && forwarding) {
            stage.recenter();
            gate.reset();
        }
        syncPlacement();
        if (config != null) config.edit().putBoolean("phone_anchored", enabled).apply();
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "phone anchor " + (enabled ? "on" : "off"));
    }

    /** Restores "aim at phone" after a hub restart; the listener joins once the hub owns a session. */
    synchronized void restorePhoneAnchor() {
        phoneAnchored = config != null && config.getBoolean("phone_anchored", false);
        if (!phoneAnchored) return;
        syncPlacement();
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "phone anchor restored");
    }

    /**
     * Smooth re-anchor after the phone was put down: the facing the head settled on after
     * turning becomes the phone's new direction and the old offset bleeds away. Called only once
     * the head has turned since the phone went down and is still now (see
     * {@link PhoneReanchorGate}).
     */
    private void reanchorLocked(String reason) {
        if (!forwarding || !phoneAnchored) return;
        long now = SystemClock.elapsedRealtime();
        stage.reanchor(now);
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "re-anchor (" + reason + "), bleeding "
            + String.format(Locale.US, "%.1f", stage.pendingDegrees()) + " deg");
    }

    /** The phone listener only runs while the hub owns the stage and aim-at-phone is on. */
    private void syncPlacement() {
        if (forwarding && phoneAnchored) startPlacementSensor();
        else stopPlacementSensor();
    }

    private void startPlacementSensor() {
        if (placementSensor != null) return;
        if (sensors == null) sensors = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        if (sensors == null) return;
        Sensor linear = sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION);
        Sensor chosen = linear != null ? linear : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (chosen == null) return;
        placementSensorType = chosen.getType();
        placement.reset();
        gate.reset();
        Arrays.fill(placementGravity, 0f);
        if (sensors.registerListener(placementListener, chosen, SensorManager.SENSOR_DELAY_UI, main)) {
            placementSensor = chosen;
        }
    }

    private void stopPlacementSensor() {
        if (placementSensor == null) return;
        if (sensors != null) sensors.unregisterListener(placementListener);
        placementSensor = null;
        placement.reset();
    }

    /** Drops the phone listener and the session; used when the hub host is torn down. */
    synchronized void close() {
        stopForwardingNow();
        stopPlacementSensor();
    }

    /** True when the hub should own the pose stream right now. */
    synchronized boolean ownsTracking() {
        return requested && matrix != null;
    }

    /**
     * Feeds one raw AACP report from the earbuds' socket. Returns true when the packet was a
     * motion frame this host consumed. Called on the socket's read thread; decoding is cheap
     * (protobuf varints + a few multiplies).
     */
    synchronized boolean onAacpReport(byte[] packet) {
        if (!ownsTracking()) return false;
        double[] quaternion = decodeQuaternion(packet, 0);
        if (quaternion == null) return false;
        poses++;
        long now = SystemClock.elapsedRealtime();
        lastPoseAt = now;
        // As in AOSP libheadtracking, the stage origin uses the drift compensator's output
        // directly: recent turns pass through at once, an offset held for a long time decays
        // with a 60s constant. StageOrigin also retires a smooth re-anchor on top of it.
        double[] relative = stage.onOrientation(now, quaternion[0], quaternion[1], quaternion[2], quaternion[3]);
        // A placed phone re-anchors here, once the head has turned since and is still now.
        if (forwarding && phoneAnchored
                && gate.onOrientation(now, quaternion[0], quaternion[1], quaternion[2], quaternion[3])) {
            reanchorLocked("phone placed");
        }
        double[] raw = rotationVector(relative);
        double[] calibrated = applyMatrix(matrix, raw);
        double[] vector = toHeadToStage(calibrated);
        if (forwarding && address != null) {
            spatialLink.pose(address, vector, now, ++poseSequence);
        }
        return true;
    }

    /** Starts hub-owned forwarding: fixed spatial on, then the pose bridge session. */
    synchronized void startForwarding(String address) {
        if (!ownsTracking()) return;
        this.address = address;
        if (!forwarding) {
            forwarding = spatialLink.startTracking(address);
            // Anchor on the next pose, as the app does when it starts tracking. The app cannot
            // hand over its reference when it dies (it gets no chance to send anything), and
            // the hub starts from where the head is now; aim-at-phone takes the same facing.
            stage.recenter();
            gate.reset();
            syncPlacement();
            HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "session started=" + forwarding);
        }
    }

    /** Stops the hub session; a no-op when the hub was not the one forwarding. */
    synchronized void stopForwardingNow() {
        if (!forwarding) return;
        forwarding = false;
        syncPlacement();
        HyperPodsModule.frameworkLog(Log.INFO, "HyperPods-Motion", "session stopped");
        spatialLink.stopTracking(address);
    }

    synchronized int poses() {
        return poses;
    }

    /** Milliseconds since the last decoded pose; Long.MAX when none has arrived yet. */
    synchronized long sincePose() {
        return lastPoseAt == 0 ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - lastPoseAt;
    }

    /** The serialized matrix the app last sent, or null. */
    synchronized String matrixRaw() {
        return matrixRaw;
    }

    // ---- SensorDataWX wire decoding (Java port of MotionCodec) ----

    private static final class Field {
        final int id;
        final Long number;
        final byte[] bytes;
        Field(int id, Long number, byte[] bytes) {
            this.id = id;
            this.number = number;
            this.bytes = bytes;
        }
    }

    private static int u(byte[] p, int index) {
        return p[index] & 255;
    }

    /** Total frame length including header; null = not enough bytes, -1 = malformed. */
    private static Integer frameLength(byte[] p) {
        if (p.length < 12) return null;
        int descriptor = u(p, 6) | (u(p, 7) << 8) | (u(p, 8) << 16) | (u(p, 9) << 24);
        if (descriptor <= 0 || (descriptor & (descriptor - 1)) != 0) return -1;
        int length = u(p, 10) | (u(p, 11) << 8);
        return length >= 1 && length <= 4000 ? 12 + length : -1;
    }

    private static List<Field> fields(byte[] p) {
        if (p == null) return null;
        int pos = 0;
        List<Field> result = new ArrayList<>();
        while (pos < p.length) {
            if (result.size() >= 128) return null;
            int[] cursor = new int[]{pos};
            Long key = varint(p, cursor);
            if (key == null) return null;
            pos = cursor[0]; // varint() advanced the cursor
            if (key <= 0 || key > Integer.MAX_VALUE) return null;
            int id = (int) (key >>> 3);
            if (id == 0) return null;
            int wire = (int) (key & 7);
            if (wire == 0) {
                cursor = new int[]{pos};
                Long number = varint(p, cursor);
                if (number == null) return null;
                pos = cursor[0];
                result.add(new Field(id, number, null));
            } else if (wire == 2) {
                cursor = new int[]{pos};
                Long n = varint(p, cursor);
                if (n == null || n < 0 || n > p.length - pos) return null;
                pos = cursor[0];
                result.add(new Field(id, null, Arrays.copyOfRange(p, pos, pos + n.intValue())));
                pos += n.intValue();
            } else if (wire == 1 || wire == 5) {
                int n = wire == 1 ? 8 : 4;
                if (pos + n > p.length) return null;
                pos += n;
            } else return null;
        }
        return result;
    }

    private static Long varint(byte[] p, int[] posRef) {
        long result = 0;
        int pos = posRef[0];
        for (int i = 0; i <= 9; i++) {
            if (pos >= p.length) return null;
            int b = u(p, pos++);
            if (i == 9 && b > 1) return null;
            result |= ((long) (b & 127)) << (7 * i);
            if (b < 128) {
                posRef[0] = pos;
                return result;
            }
        }
        return null;
    }

    private static List<Field> wxFields(byte[] p) {
        if (p == null || p.length < 12) return null;
        for (int i = 0; i < 4; i++) if (u(p, i) != (AACP_HEADER[i] & 255)) return null;
        Integer length = frameLength(p);
        if (length == null || length != p.length) return null;
        if (u(p, 4) != 0x17 || u(p, 5) != 0 || u(p, 6) != 0 || u(p, 7) != 0
            || u(p, 8) != 16 || u(p, 9) != 0) return null;
        byte[] body = Arrays.copyOfRange(p, 12, p.length);
        List<Field> fields = fields(body);
        if (fields != null) return fields;
        // WX log types with bit 4 carry a two-byte trailer outside the protobuf.
        if (body.length < 3) return null;
        List<Field> trimmed = fields(Arrays.copyOfRange(body, 0, body.length - 2));
        if (trimmed == null) return null;
        long bits = 0;
        for (Field field : trimmed) if (field.id == 2 && field.number != null) bits = field.number;
        return (bits & 4L) != 0L ? trimmed : null;
    }

    /** Extracts the head quaternion from a SensorDataWX report, or null. */
    static double[] decodeQuaternion(byte[] packet, int expectedService) {
        List<Field> top = wxFields(packet);
        if (top == null) return null;
        for (Field f : top) {
            if ((f.id != 3 && f.id != 7) || f.bytes == null) continue;
            List<Field> nested = fields(f.bytes);
            if (nested == null) continue;
            int service = -1;
            if (f.id == 7) {
                Long number = null;
                for (Field n : nested) if (n.id == 1 && n.number != null) number = n.number;
                if (number == null) continue;
                service = number.intValue();
            }
            if (service != -1 && service != expectedService && expectedService != 0
                && service != 6 && service != 14 && service != 16) continue;
            for (Field n : nested) {
                if (n.id != 3 || n.bytes == null) continue;
                byte[] blob = n.bytes;
                if (blob.length < 58 || u(blob, 0) != 1 || u(blob, 9) != 3) continue;
                double x = signed(blob, 20), y = signed(blob, 22), z = signed(blob, 24);
                double norm2 = x * x + y * y + z * z;
                if (norm2 < 0.01 || norm2 > 1.01) continue;
                double w = Math.sqrt(Math.max(0.0, 1 - norm2));
                double mag = Math.sqrt(x * x + y * y + z * z + w * w);
                if (mag <= 1e-8) continue;
                return new double[]{x / mag, y / mag, z / mag, w / mag};
            }
        }
        return null;
    }

    private static double signed(byte[] blob, int i) {
        int low = u(blob, i) | (u(blob, i + 1) << 8);
        return (short) low / 32768.0;
    }

    // ---- Quaternion / calibration math (Java port of Motion.kt) ----

    private static double[] conjugate(double[] q) {
        return new double[]{-q[0], -q[1], -q[2], q[3]};
    }

    private static double[] multiply(double[] a, double[] b) {
        return new double[]{
            a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
            a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
            a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
            a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]};
    }

    private static double[] rotationVector(double[] q) {
        double x = q[0], y = q[1], z = q[2], w = q[3];
        if (w < 0) { x = -x; y = -y; z = -z; w = -w; }
        double n = Math.sqrt(x * x + y * y + z * z);
        if (n <= 1e-8) return new double[]{0, 0, 0};
        double scale = 2 * Math.atan2(n, w) / n;
        return new double[]{x * scale, y * scale, z * scale};
    }

    private static double[] applyMatrix(float[] m, double[] v) {
        return new double[]{
            m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
            m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
            m[6] * v[0] + m[7] * v[1] + m[8] * v[2]};
    }

    /** Converts calibrated HID components into Dolby's Rz(yaw) * Rx(pitch) vector. */
    static double[] toHeadToStage(double[] hid) {
        double yaw = -hid[2];
        double pitch = -hid[0];
        double cy = Math.cos(yaw / 2), sy = Math.sin(yaw / 2);
        double cp = Math.cos(pitch / 2), sp = Math.sin(pitch / 2);
        double qw = cy * cp, qx = cy * sp, qy = sy * sp, qz = sy * cp;
        double magnitude = Math.sqrt(qx * qx + qy * qy + qz * qz);
        double scale = magnitude > 1e-8 ? 2 * Math.atan2(magnitude, qw) / magnitude : 2.0;
        return new double[]{qx * scale, qy * scale, qz * scale};
    }

    private static float[] parseMatrix(String raw) {
        if (raw == null) return null;
        String[] parts = raw.split(",");
        if (parts.length != 9) return null;
        float[] m = new float[9];
        for (int i = 0; i < 9; i++) {
            try { m[i] = Float.parseFloat(parts[i].trim()); }
            catch (NumberFormatException error) { return null; }
            if (!Float.isFinite(m[i])) return null;
        }
        return m;
    }
}
