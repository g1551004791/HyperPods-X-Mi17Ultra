package com.hyper.podsrx.device

import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.text
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

object FrameworkBridge {
    @Volatile var service: XposedService? = null
        private set
    fun initialize() {
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(bound: XposedService) {
                service = bound
                DeviceRepository.update { it.copy(framework = text("${bound.frameworkName} · API ${bound.apiVersion}"), frameworkApi = bound.apiVersion) }
                publish()
                HostReloadCoordinator.onServiceBound(bound)
            }
            override fun onServiceDied(bound: XposedService) {
                if (service === bound) {
                    service = null
                    HostReloadCoordinator.onServiceDied()
                    DeviceRepository.update { it.copy(framework = text(R.string.module_service_disconnected), frameworkApi = 0) }
                }
            }
        })
    }
    /**
     * Writes configuration only. Live state belongs to the Bluetooth host's hub, which every other
     * host reads; preferences written here reach them late and outlive the app.
     */
    fun publish() {
        val s = DeviceRepository.state.value
        runCatching {
            service?.getRemotePreferences("device_state")?.edit()
                ?.putString("address", s.address)
                ?.putString("name", s.displayName)
                ?.putBoolean("popup_enabled", s.popupEnabled)
                ?.putBoolean("native_popup", s.nativePopup)
                ?.putBoolean("battery_alerts", s.batteryAlerts)
                ?.putBoolean("auto_connect", s.autoConnect)
                ?.putBoolean("app_foreground", DeviceRepository.pagesVisible.value > 0)
                ?.putLong("app_foreground_at", System.currentTimeMillis())
                // Known from an advertisement before the first session reports the model.
                ?.putInt("panel_product", s.product)
                // Hub-side head tracking: the motion engine in com.xiaomi.bluetooth reads
                // these to keep poses flowing after the app process dies. The persisted
                // user choice is authoritative — instantaneous nativeActive is false
                // whenever the app is between sessions and would starve the hub.
                ?.putBoolean("standalone_head_tracking",
                    DeviceRepository.app.getSharedPreferences("spatial_mode", 0)
                        .getBoolean("head_tracking", false))
                ?.putString("spatial_calibration_matrix", calibrationMatrix())
                ?.putBoolean("enabled", true)?.apply()
        }
    }

    /**
     * The bound earbuds' calibration matrix, or null when not calibrated. Model and firmware
     * are only cross-checked when the session has already reported them: the handshake can
     * run before the first AACP report arrives, and a matrix is tied to the earbuds' physical
     * fit, not to the moment the phone learned their model number.
     */
    fun calibrationMatrix(): String? {
        val prefs = DeviceRepository.app.getSharedPreferences("spatial_calibration", 0)
        val state = DeviceRepository.state.value
        if (prefs.getString("address", "") != state.address) return null
        val model = state.model
        val firmware = state.firmware
        if (model.isNotBlank() && prefs.getString("model", "") != model) return null
        if (firmware.isNotBlank() && prefs.getString("firmware", "") != firmware) return null
        return prefs.getString("matrix", null)
    }

    /** The user's persisted head-tracking choice; authoritative for the hub's takeover. */
    fun headTrackingWanted(): Boolean =
        DeviceRepository.app.getSharedPreferences("spatial_mode", 0).getBoolean("head_tracking", false)
    fun requestNativeScope() {
        val bound = service ?: return DeviceRepository.message(R.string.enable_module_first)
        bound.requestScope(HostReloadPolicy.hosts,object:XposedService.OnScopeEventListener{
            override fun onScopeRequestApproved(approved:MutableList<String>){
                DeviceRepository.message(R.string.scope_authorized_checking)
                HostReloadCoordinator.onScopeApproved(bound, approved)
            }
            override fun onScopeRequestFailed(message:String){DeviceRepository.message(message)}
        })
    }
}
