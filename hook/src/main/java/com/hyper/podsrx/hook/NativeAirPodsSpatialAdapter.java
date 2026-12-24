package com.hyper.podsrx.hook;

import android.content.Context;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;

/**
 * The native AirPods page in Settings toggles the system-wide spatial effect for its "Spatial
 * audio" switch. While the bound AirPods are the active media output, that effect is replaced by
 * the hub's renderer preference, so the native switch reads and writes the same fixed-spatial
 * mode the app and the hub use, with or without the app process.
 */
final class NativeAirPodsSpatialAdapter {
    private static final String TAG = "HyperPods-X";
    private static final String SPATIAL = "spatial";
    private static final Uri PROVIDER = Uri.parse(HubWire.PROVIDER_URI);
    private static final long PULL_INTERVAL_MS = 500;

    private final HubReader hub;
    private long pulledAt = Long.MIN_VALUE / 2;
    private volatile boolean closed;

    private NativeAirPodsSpatialAdapter(HubReader hub) {
        this.hub = hub;
    }

    static void install(XposedModule module, ClassLoader loader, HubReader hub) throws Exception {
        NativeAirPodsSpatialAdapter adapter = new NativeAirPodsSpatialAdapter(hub);
        ReloadLifecycle.add(adapter::close);
        Class<?> center;
        try {
            center = Class.forName("android.media.audiofx.AudioEffectCenter", false, loader);
        } catch (ClassNotFoundException missing) {
            center = Class.forName("android.media.audiofx.AudioEffectCenter");
        }
        Method isActive = center.getDeclaredMethod("isEffectActive", String.class);
        Method isAvailable = center.getDeclaredMethod("isEffectAvailable", String.class);
        Method setActive = center.getDeclaredMethod("setEffectActive", String.class, boolean.class);
        module.hook(isActive).intercept(chain -> {
            if (SPATIAL.equals(chain.getArg(0))) {
                HubBundles.Control control = adapter.managedControl();
                if (control != null) return control.spatialEnabled() && control.spatialAvailable;
            }
            return chain.proceed();
        });
        module.hook(isAvailable).intercept(chain -> {
            if (SPATIAL.equals(chain.getArg(0))) {
                HubBundles.Control control = adapter.managedControl();
                if (control != null) return control.spatialAvailable || control.spatialEnabled();
            }
            return chain.proceed();
        });
        module.hook(setActive).intercept(chain -> {
            if (!SPATIAL.equals(chain.getArg(0))) return chain.proceed();
            HubBundles.Control control = adapter.managedControl();
            if (control == null) {
                DiagnosticLog.i(TAG, "Native AirPods spatial bypassed: " + adapter.describe());
                return chain.proceed();
            }
            if (ReloadLifecycle.canStartOperation()) adapter.apply((boolean) chain.getArg(1));
            return null;
        });
    }

    /** The hub control while the bound AirPods are the sole media output; null otherwise. */
    private HubBundles.Control managedControl() {
        if (closed || !ReloadLifecycle.isActive()) return null;
        HubBundles.State state = hub.state();
        if (state.address.isEmpty()) return null;
        long now = SystemClock.elapsedRealtime();
        if (!state.control.connected && now - pulledAt >= PULL_INTERVAL_MS) {
            pulledAt = now;
            hub.pull();
            state = hub.state();
        }
        HubBundles.Control control = state.control;
        if (!control.connected || control.spatialMode == SpatialWire.MODE_UNKNOWN) return null;
        AudioManager audio = audioManager();
        if (audio == null || !SpatialOutputPreference.isBoundMediaOutput(audio, state.address)) return null;
        return control;
    }

    private String describe() {
        HubBundles.State state = hub.state();
        HubBundles.Control control = state.control;
        AudioManager audio = audioManager();
        boolean bound = audio != null && !state.address.isEmpty() && SpatialOutputPreference.isBoundMediaOutput(audio, state.address);
        return "closed=" + closed + " active=" + ReloadLifecycle.isActive() + " address=" + state.address
            + " connected=" + control.connected + " mode=" + control.spatialMode + " available=" + control.spatialAvailable
            + " route=" + control.audioRoute + " bound=" + bound;
    }

    private void apply(boolean enabled) {
        String address = hub.state().address;
        if (address.isEmpty()) return;
        Bundle request = new Bundle();
        request.putInt("mode", enabled ? SpatialWire.MODE_FIXED : SpatialWire.MODE_OFF);
        try {
            Context context = application();
            if (context == null) return;
            Bundle response = context.getContentResolver().call(PROVIDER, HubWire.SPATIAL_MODE_METHOD, address, request);
            boolean accepted = response != null && response.getBoolean("accepted");
            // Refresh the Settings snapshot before the page reads the switch back.
            hub.pull();
            DiagnosticLog.i(TAG, "Native AirPods spatial switch " + (enabled ? "on" : "off") + " accepted=" + accepted);
        } catch (RuntimeException error) {
            DiagnosticLog.w(TAG, "Native AirPods spatial switch unavailable", error);
        }
    }

    private static Context application() {
        try {
            Object app = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null);
            return app instanceof Context context ? context : null;
        } catch (ReflectiveOperationException | RuntimeException error) {
            return null;
        }
    }

    private static AudioManager audioManager() {
        Context context = application();
        return context == null ? null : context.getSystemService(AudioManager.class);
    }

    private synchronized void close() {
        closed = true;
    }
}
