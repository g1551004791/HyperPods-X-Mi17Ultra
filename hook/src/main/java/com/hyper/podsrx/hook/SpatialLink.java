package com.hyper.podsrx.hook;

import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The hub's own line to {@link SpatialHost} in the Bluetooth audio process. Fixed spatial is a
 * renderer preference owned by that process, so while the app is gone the hub still reads and
 * toggles it directly; the app's binder lease is only needed for the head-tracking motion bridge.
 */
final class SpatialLink {
    private static final String TAG = "HyperPods-X";
    private static final long BIND_TIMEOUT_MS = 1500;
    private final Context context;
    private final Handler main;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "hyperpods-spatial");
        thread.setDaemon(true);
        return thread;
    });
    private volatile IBinder host;
    /** The hub's own binder; identifies the hub-owned tracking session to SpatialHost. */
    private final IBinder hubToken = new Binder();

    SpatialLink(Context context, Handler main) {
        this.context = context;
        this.main = main;
    }

    /** Runs one read or write off the caller's thread. */
    void run(Runnable task) {
        try { worker.execute(task); } catch (RejectedExecutionException closed) { /* host retired */ }
    }

    void close() { worker.shutdownNow(); }

    /** One answered QUERY; [ok] is false when the audio host could not be reached. */
    static final class View {
        final boolean ok, route, available, fixed, nativeActive;

        View(boolean ok, boolean route, boolean available, boolean fixed, boolean nativeActive) {
            this.ok = ok; this.route = route; this.available = available;
            this.fixed = fixed; this.nativeActive = nativeActive;
        }

        static final View NONE = new View(false, false, false, false, false);

        boolean spatialAvailable() { return ok && route && available; }

        int spatialMode() {
            if (!ok) return SpatialWire.MODE_UNKNOWN;
            if (!fixed) return SpatialWire.MODE_OFF;
            return nativeActive ? SpatialWire.MODE_HEAD_TRACKING : SpatialWire.MODE_FIXED;
        }
    }

    /** Must not run on the main thread: resolving the host answers through the main handler. */
    View query(String address) {
        Bundle request = new Bundle();
        request.putString("address", address);
        Bundle answer = request(SpatialWire.QUERY, request);
        if (answer == null) return View.NONE;
        return new View(answer.getBoolean("ok"), answer.getBoolean("route"), answer.getBoolean("available"),
            answer.getBoolean("compatible"), answer.getBoolean("nativeActive"));
    }

    boolean setFixed(String address, boolean enabled) {
        Bundle request = new Bundle();
        request.putString("address", address);
        request.putBoolean("enabled", enabled);
        Bundle answer = request(SpatialWire.FIXED, request);
        return answer != null && answer.getBoolean("ok");
    }

    /** Starts a hub-owned tracking session: fixed on first, then the pose bridge. */
    boolean startTracking(String address) {
        Bundle fixed = new Bundle();
        fixed.putString("address", address);
        fixed.putBoolean("enabled", true);
        Bundle answer = request(SpatialWire.FIXED, fixed);
        if (answer == null || !answer.getBoolean("ok")) {
            HyperPodsModule.frameworkLog(Log.WARN, "HyperPods-Motion", "hub FIXED failed: " + (answer == null ? "no host" : answer.getString("status", "?")));
            return false;
        }
        Bundle start = new Bundle();
        start.putString("address", address);
        // SpatialHost requires a session owner binder; the hub itself is the owner.
        start.putBinder("client", hubToken);
        Bundle started = request(SpatialWire.START, start);
        boolean ok = started != null && started.getBoolean("ok");
        if (!ok) HyperPodsModule.frameworkLog(Log.WARN, "HyperPods-Motion", "hub START failed: " + (started == null ? "no host" : started.getString("status", "?")));
        return ok;
    }

    void stopTracking(String address) {
        Bundle request = new Bundle();
        request.putString("address", address);
        request.putBinder("client", hubToken);
        request(SpatialWire.STOP, request);
    }

    /** Submits one calibrated axis-angle vector from the hub motion engine.
     * Fire-and-forget on the worker: called at up to 50Hz from the socket thread. */
    void pose(String address, double[] vector, long captured, long sequence) {
        float[] floats = new float[vector.length];
        for (int i = 0; i < vector.length; i++) floats[i] = (float) vector[i];
        run(() -> {
            Bundle request = new Bundle();
            request.putString("address", address);
            request.putLong("captured", captured);
            request.putLong("sequence", sequence);
            request.putFloatArray("vector", floats);
            request.putBinder("client", hubToken);
            Bundle answer = request(SpatialWire.POSE, request);
            if (answer != null && !answer.getBoolean("ok")) host = null;
        });
    }

    private Bundle request(int operation, Bundle request) {
        IBinder target = host();
        if (target == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SpatialWire.DESCRIPTOR);
            data.writeBundle(request);
            if (!target.transact(operation, data, reply, 0)) { host = null; return null; }
            reply.readException();
            return reply.readBundle(SpatialWire.class.getClassLoader());
        } catch (RemoteException | RuntimeException error) {
            host = null;
            DiagnosticLog.w(TAG, "Hub spatial host request failed", error);
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private IBinder host() {
        IBinder current = host;
        if (current != null && current.isBinderAlive()) return current;
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<IBinder> found = new AtomicReference<>();
        try {
            BroadcastOptions options = BroadcastOptions.makeBasic();
            options.setShareIdentityEnabled(true);
            context.sendOrderedBroadcast(new Intent(SpatialWire.HOST_ACTION).setPackage(BluetoothAudioWire.HOST)
                    .putExtra("created", SystemClock.elapsedRealtime()).addFlags(Intent.FLAG_RECEIVER_FOREGROUND), null,
                options.toBundle(), new BroadcastReceiver() {
                    @Override public void onReceive(Context receiverContext, Intent intent) {
                        Bundle extras = getResultExtras(false);
                        found.set(getResultCode() == 1 && extras != null ? extras.getBinder("bridge") : null);
                        done.countDown();
                    }
                }, main, 0, null, null);
            done.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Hub spatial host bind failed", error);
        }
        IBinder resolved = found.get();
        if (resolved != null) host = resolved;
        DiagnosticLog.i(TAG, "Spatial host bridge resolved=" + (resolved != null));
        return resolved;
    }
}
