package br.com.songplus.mobile.data

import android.content.Context

class MobilePrefs(context: Context) {

    private val sp = context.getSharedPreferences("song_plus_mobile_prefs", Context.MODE_PRIVATE)

    var connectionMode: ConnectionMode
        get() = ConnectionMode.fromName(sp.getString("connection_mode", ConnectionMode.DEMO.name))
        set(value) = sp.edit().putString("connection_mode", value.name).apply()

    var directCarUrl: String
        get() = sp.getString("direct_car_url", "") ?: ""
        set(value) = sp.edit().putString("direct_car_url", value.trim()).apply()

    var cloudRelayUrl: String
        get() = sp.getString("cloud_relay_url", "") ?: ""
        set(value) = sp.edit().putString("cloud_relay_url", value.trim()).apply()

    var apiToken: String
        get() = sp.getString("api_token", "") ?: ""
        set(value) = sp.edit().putString("api_token", value.trim()).apply()

    var vehicleNameOverride: String
        get() = sp.getString("vehicle_name_override", "") ?: ""
        set(value) = sp.edit().putString("vehicle_name_override", value.trim()).apply()

    /** 0 = Manual only; otherwise seconds between automatic refreshes (5, 10, 30, 60). */
    var autoRefreshIntervalSec: Int
        get() = sp.getInt("auto_refresh_interval_sec", 10)
        set(value) = sp.edit().putInt("auto_refresh_interval_sec", value.coerceIn(0, 300)).apply()

    var cameraAutoRefreshEnabled: Boolean
        get() = sp.getBoolean("camera_auto_refresh_enabled", false)
        set(value) = sp.edit().putBoolean("camera_auto_refresh_enabled", value).apply()

    var showKmPerLiter: Boolean
        get() = sp.getBoolean("show_km_per_liter", true)
        set(value) = sp.edit().putBoolean("show_km_per_liter", value).apply()

    var showTpmsBar: Boolean
        get() = sp.getBoolean("show_tpms_bar", true)
        set(value) = sp.edit().putBoolean("show_tpms_bar", value).apply()

    var alertLowBatteryEnabled: Boolean
        get() = sp.getBoolean("alert_low_battery_enabled", true)
        set(value) = sp.edit().putBoolean("alert_low_battery_enabled", value).apply()

    var alertLowBatteryThreshold: Int
        get() = sp.getInt("alert_low_battery_threshold", 20).coerceIn(5, 50)
        set(value) = sp.edit().putInt("alert_low_battery_threshold", value.coerceIn(5, 50)).apply()

    var alertSentryEnabled: Boolean
        get() = sp.getBoolean("alert_sentry_enabled", true)
        set(value) = sp.edit().putBoolean("alert_sentry_enabled", value).apply()

    var alertChargeCompleteEnabled: Boolean
        get() = sp.getBoolean("alert_charge_complete_enabled", true)
        set(value) = sp.edit().putBoolean("alert_charge_complete_enabled", value).apply()

    var lastSyncTimestampMs: Long
        get() = sp.getLong("last_sync_timestamp_ms", 0L)
        set(value) = sp.edit().putLong("last_sync_timestamp_ms", value).apply()

    fun applyPairing(config: PairingConfig) {
        val editor = sp.edit()
        editor.putString("connection_mode", config.mode.name)
        if (config.directUrl.isNotBlank()) editor.putString("direct_car_url", config.directUrl.trim())
        if (config.cloudUrl.isNotBlank()) editor.putString("cloud_relay_url", config.cloudUrl.trim())
        if (config.token.isNotBlank()) editor.putString("api_token", config.token.trim())
        if (config.vehicleName.isNotBlank()) editor.putString("vehicle_name_override", config.vehicleName.trim())
        editor.apply()
    }
}
