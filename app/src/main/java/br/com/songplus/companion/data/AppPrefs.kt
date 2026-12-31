package br.com.songplus.companion.data

import android.content.Context
import br.com.songplus.companion.BuildConfig
import org.json.JSONObject
import java.security.MessageDigest

class AppPrefs(context: Context) {

    companion object {
        const val DEFAULT_OTA_REPO_SLUG = "luizvb/byd-app"
        const val LEGACY_OTA_REPO_SLUG = "song-plus-companion/song-plus-companion"
        const val DEFAULT_DEBUG_SHEET_URL = ""
    }

    private val prefs = context.getSharedPreferences("song_plus_companion_prefs", Context.MODE_PRIVATE)

    // --- ADB ---
    var adbHost: String
        get() = prefs.getString("adb_host", "127.0.0.1") ?: "127.0.0.1"
        set(value) = prefs.edit().putString("adb_host", value.trim()).apply()

    var adbPort: Int
        get() = prefs.getInt("adb_port", 5555)
        set(value) = prefs.edit().putInt("adb_port", value).apply()

    // --- Vehicle automation ---
    var autoApplyOnBoot: Boolean
        get() = prefs.getBoolean("auto_apply_on_boot", false)
        set(value) = prefs.edit().putBoolean("auto_apply_on_boot", value).apply()

    var applyOnlyInPark: Boolean
        get() = prefs.getBoolean("apply_only_in_park", true)
        set(value) = prefs.edit().putBoolean("apply_only_in_park", value).apply()

    var ecoModeEnabled: Boolean
        get() = prefs.getBoolean("eco_mode_enabled", true)
        set(value) = prefs.edit().putBoolean("eco_mode_enabled", value).apply()

    var highRegenEnabled: Boolean
        get() = prefs.getBoolean("high_regen_enabled", true)
        set(value) = prefs.edit().putBoolean("high_regen_enabled", value).apply()

    /** "Eco", "Normal", or "Sport" */
    var driveMode: String
        get() = prefs.getString("drive_mode", "Eco") ?: "Eco"
        set(value) = prefs.edit().putString("drive_mode", value).apply()

    /** "Comfort" or "Sport" */
    var steeringFeel: String
        get() = prefs.getString("steering_feel", "Comfort") ?: "Comfort"
        set(value) = prefs.edit().putString("steering_feel", value).apply()

    /** "Comfort" (Normal) or "Sport" */
    var brakeFeel: String
        get() = prefs.getString("brake_feel", "Comfort") ?: "Comfort"
        set(value) = prefs.edit().putString("brake_feel", value).apply()

    /** "EV" or "HEV" */
    var evHevMode: String
        get() = prefs.getString("ev_hev_mode", "EV") ?: "EV"
        set(value) = prefs.edit().putString("ev_hev_mode", value).apply()

    // --- Profiles & contextual layouts ---
    var activeProfileId: String
        get() = prefs.getString("active_profile_id", "driver_1") ?: "driver_1"
        set(value) = prefs.edit().putString("active_profile_id", value).apply()

    /** "PARKED", "DRIVING", or "CHARGING" */
    var activeLayoutContext: String
        get() = prefs.getString("active_layout_context", "PARKED") ?: "PARKED"
        set(value) = prefs.edit().putString("active_layout_context", value).apply()

    var autoSwitchContext: Boolean
        get() = prefs.getBoolean("auto_switch_context", true)
        set(value) = prefs.edit().putBoolean("auto_switch_context", value).apply()

    // --- Home button launcher interception & official Android Home ---
    var homeButtonInterceptEnabled: Boolean
        get() = prefs.getBoolean("home_button_intercept_enabled", false)
        set(value) = prefs.edit().putBoolean("home_button_intercept_enabled", value).apply()

    var pauseHomeInterceptUntilMs: Long
        get() = prefs.getLong("pause_home_intercept_until_ms", 0L)
        set(value) = prefs.edit().putLong("pause_home_intercept_until_ms", value).apply()

    var officialHomeEnabled: Boolean
        get() = prefs.getBoolean("official_home_enabled", false)
        set(value) = prefs.edit().putBoolean("official_home_enabled", value).apply()

    /**
     * Opens the Cockpit (LauncherActivity) automatically on multimedia boot, wake (STR / screen on),
     * and when Accessibility reconnects. When never explicitly set, inherits from active Home mode.
     */
    var autoOpenCockpitOnBoot: Boolean
        get() = if (prefs.contains("auto_open_cockpit_on_boot")) {
            prefs.getBoolean("auto_open_cockpit_on_boot", false)
        } else {
            officialHomeEnabled || homeButtonInterceptEnabled
        }
        set(value) = prefs.edit().putBoolean("auto_open_cockpit_on_boot", value).apply()

    /**
     * Stores `sourceDir@versionCode` for the last APK install where the user acknowledged or
     * opened BYD's `com.byd.appstartmanagement` screen (BYD re-blocks apps when sourceDir changes).
     */
    var autostartRemindedFor: String
        get() = prefs.getString("byd_autostart_reminded_for", "") ?: ""
        set(value) = prefs.edit().putString("byd_autostart_reminded_for", value).apply()

    // --- Custom Android bottom navigation bar replacement ---
    var customNavBarEnabled: Boolean
        get() = prefs.getBoolean("custom_nav_bar_enabled", false)
        set(value) = prefs.edit().putBoolean("custom_nav_bar_enabled", value).apply()

    var hideSystemNavBarViaAdb: Boolean
        get() = prefs.getBoolean("hide_system_nav_bar_via_adb", true)
        set(value) = prefs.edit().putBoolean("hide_system_nav_bar_via_adb", value).apply()

    /** "IMMERSIVE", "OVERSCAN", or "OVERLAY_ONLY" */
    var systemNavBarHideMode: String
        get() = prefs.getString("system_nav_bar_hide_mode", "IMMERSIVE") ?: "IMMERSIVE"
        set(value) {
            val normalized = when (value.trim().uppercase()) {
                "OVERSCAN" -> "OVERSCAN"
                "OVERLAY_ONLY" -> "OVERLAY_ONLY"
                else -> "IMMERSIVE"
            }
            prefs.edit().putString("system_nav_bar_hide_mode", normalized).apply()
        }

    var systemNavBarOverscanPx: Int
        get() = prefs.getInt("system_nav_bar_overscan_px", 90).coerceIn(40, 180)
        set(value) = prefs.edit().putInt("system_nav_bar_overscan_px", value.coerceIn(40, 180)).apply()

    var customNavBarHeightDp: Int
        get() = prefs.getInt("custom_nav_bar_height_dp", 56).coerceIn(44, 72)
        set(value) = prefs.edit().putInt("custom_nav_bar_height_dp", value.coerceIn(44, 72)).apply()

    var customNavBarShowLabels: Boolean
        get() = prefs.getBoolean("custom_nav_bar_show_labels", true)
        set(value) = prefs.edit().putBoolean("custom_nav_bar_show_labels", value).apply()

    // --- Launcher widgets: Lane, Sensors & Alerts ---
    var laneKeepEnabled: Boolean
        get() = prefs.getBoolean("lane_keep_enabled", false)
        set(value) {
            val editor = prefs.edit().putBoolean("lane_keep_enabled", value)
            val currentMode = prefs.getString("lane_assist_mode", null)
            if (!value) {
                editor.putString("lane_assist_mode", "Off")
            } else if (currentMode == null || currentMode.equals("Off", ignoreCase = true)) {
                editor.putString("lane_assist_mode", "Manutencao")
            }
            editor.apply()
        }

    /** "Off", "Avisos", "Manutencao", or "Ambos" */
    var laneAssistMode: String
        get() {
            val saved = prefs.getString("lane_assist_mode", null)
            if (!saved.isNullOrBlank()) return saved
            return if (prefs.getBoolean("lane_keep_enabled", false)) "Manutencao" else "Off"
        }
        set(value) {
            val normalized = when (value.trim().lowercase()) {
                "avisos", "aviso", "warning", "ldw" -> "Avisos"
                "manutencao", "manutenção", "keep", "lka", "lks" -> "Manutencao"
                "ambos", "both", "all", "ldw+lka", "lka+ldw" -> "Ambos"
                else -> "Off"
            }
            prefs.edit()
                .putString("lane_assist_mode", normalized)
                .putBoolean("lane_keep_enabled", normalized != "Off")
                .apply()
        }

    /** "Normal" or "Sport" */
    var laneAssistFeel: String
        get() = prefs.getString("lane_assist_feel", "Normal") ?: "Normal"
        set(value) {
            val normalized = if (value.equals("Sport", ignoreCase = true)) "Sport" else "Normal"
            prefs.edit().putString("lane_assist_feel", normalized).apply()
        }

    var blindSpotEnabled: Boolean
        get() = prefs.getBoolean("blind_spot_enabled", true)
        set(value) = prefs.edit().putBoolean("blind_spot_enabled", value).apply()

    var parkingSensorsEnabled: Boolean
        get() = prefs.getBoolean("parking_sensors_enabled", true)
        set(value) = prefs.edit().putBoolean("parking_sensors_enabled", value).apply()

    var speedLimitAlertOff: Boolean
        get() = prefs.getBoolean("speed_limit_alert_off", false)
        set(value) = prefs.edit().putBoolean("speed_limit_alert_off", value).apply()

    // --- Comfort, climate & Wi-Fi ---
    var keepWifiOn: Boolean
        get() = prefs.getBoolean("keep_wifi_on", true)
        set(value) = prefs.edit().putBoolean("keep_wifi_on", value).apply()

    var hotDayStartEnabled: Boolean
        get() = prefs.getBoolean("hot_day_start_enabled", false)
        set(value) = prefs.edit().putBoolean("hot_day_start_enabled", value).apply()

    var hotDayTempThresholdC: Int
        get() = prefs.getInt("hot_day_temp_threshold_c", 28).coerceIn(18, 42)
        set(value) = prefs.edit().putInt("hot_day_temp_threshold_c", value.coerceIn(18, 42)).apply()

    var seatAutoTempEnabled: Boolean
        get() = prefs.getBoolean("seat_auto_temp_enabled", false)
        set(value) = prefs.edit().putBoolean("seat_auto_temp_enabled", value).apply()

    /** "Off", "Always", or "WhenCool" */
    var sunshadeAutoMode: String
        get() = prefs.getString("sunshade_auto_mode", "Off") ?: "Off"
        set(value) = prefs.edit().putString("sunshade_auto_mode", value).apply()

    // --- Floating overlays ---
    var floatingQuickButtonEnabled: Boolean
        get() = prefs.getBoolean("floating_quick_button_enabled", false)
        set(value) = prefs.edit().putBoolean("floating_quick_button_enabled", value).apply()

    var floatingTelemetryEnabled: Boolean
        get() = prefs.getBoolean("floating_telemetry_enabled", false)
        set(value) = prefs.edit().putBoolean("floating_telemetry_enabled", value).apply()

    // --- Trips, charging cost & battery SOH (Song Plus DM-i 2024 = 18.3 kWh Blade) ---
    var batteryNominalKwh: Float
        get() = prefs.getFloat("battery_nominal_kwh", 18.3f).coerceIn(5f, 150f)
        set(value) = prefs.edit().putFloat("battery_nominal_kwh", value.coerceIn(5f, 150f)).apply()

    var fuelTankCapacityLiters: Float
        get() = prefs.getFloat("fuel_tank_capacity_liters", 60.0f).coerceIn(20f, 120f)
        set(value) = prefs.edit().putFloat("fuel_tank_capacity_liters", value.coerceIn(20f, 120f)).apply()

    var driverDisplayName: String
        get() = prefs.getString("driver_display_name", "Motorista") ?: "Motorista"
        set(value) = prefs.edit().putString("driver_display_name", value.trim().ifBlank { "Motorista" }).apply()

    var socTargetPercent: Int
        get() = prefs.getInt("soc_target_percent", 0)
        set(value) = prefs.edit().putInt("soc_target_percent", value).apply()

    var showKmPerLiter: Boolean
        get() = prefs.getBoolean("show_km_per_liter", true)
        set(value) = prefs.edit().putBoolean("show_km_per_liter", value).apply()

    var showTpmsBar: Boolean
        get() = prefs.getBoolean("show_tpms_bar", true)
        set(value) = prefs.edit().putBoolean("show_tpms_bar", value).apply()

    var acTariffBrl: Float
        get() = prefs.getFloat("ac_tariff_brl", 0.85f).coerceIn(0f, 10f)
        set(value) = prefs.edit().putFloat("ac_tariff_brl", value.coerceIn(0f, 10f)).apply()

    var gasPriceBrl: Float
        get() = prefs.getFloat("gas_price_brl", 6.10f).coerceIn(0f, 20f)
        set(value) = prefs.edit().putFloat("gas_price_brl", value.coerceIn(0f, 20f)).apply()

    var gasBaselineKmPerL: Float
        get() = prefs.getFloat("gas_baseline_km_per_l", 11.5f).coerceIn(3f, 35f)
        set(value) = prefs.edit().putFloat("gas_baseline_km_per_l", value.coerceIn(3f, 35f)).apply()

    // --- Automatic D -> P Trip Tracking ---
    var autoTripTrackingEnabled: Boolean
        get() = prefs.getBoolean("auto_trip_tracking_enabled", true)
        set(value) = prefs.edit().putBoolean("auto_trip_tracking_enabled", value).apply()

    var showTripSummaryOnPark: Boolean
        get() = prefs.getBoolean("show_trip_summary_on_park", true)
        set(value) = prefs.edit().putBoolean("show_trip_summary_on_park", value).apply()

    // --- Real-time GPS Route, Consumption & Slope Tracking ---
    var routeTrackingEnabled: Boolean
        get() = prefs.getBoolean("route_tracking_enabled", false)
        set(value) = prefs.edit().putBoolean("route_tracking_enabled", value).apply()

    var routeMinIntervalSec: Int
        get() = prefs.getInt("route_min_interval_sec", 3).coerceIn(1, 15)
        set(value) = prefs.edit().putInt("route_min_interval_sec", value.coerceIn(1, 15)).apply()

    var routeMinDistanceM: Int
        get() = prefs.getInt("route_min_distance_m", 15).coerceIn(5, 100)
        set(value) = prefs.edit().putInt("route_min_distance_m", value.coerceIn(5, 100)).apply()

    var routeFollowCar: Boolean
        get() = prefs.getBoolean("route_follow_car", true)
        set(value) = prefs.edit().putBoolean("route_follow_car", value).apply()

    var routeColorMetric: String
        get() = prefs.getString("route_color_metric", "CONSUMPTION") ?: "CONSUMPTION"
        set(value) = prefs.edit().putString("route_color_metric", value).apply()

    var routeDarkMapTiles: Boolean
        get() = prefs.getBoolean("route_dark_map_tiles", true)
        set(value) = prefs.edit().putBoolean("route_dark_map_tiles", value).apply()

    var routePitchZeroDeg: Float
        get() = prefs.getFloat("route_pitch_zero_deg", 0f)
        set(value) = prefs.edit().putFloat("route_pitch_zero_deg", value).apply()

    var routeRollZeroDeg: Float
        get() = prefs.getFloat("route_roll_zero_deg", 0f)
        set(value) = prefs.edit().putFloat("route_roll_zero_deg", value).apply()

    /** Master toggle for optional map overlay layers (default OFF = clean, full-size map). */
    var routeMapLayersEnabled: Boolean
        get() = prefs.getBoolean("route_map_layers_enabled", false)
        set(value) = prefs.edit().putBoolean("route_map_layers_enabled", value).apply()

    /** Route telemetry polyline + metric coloring layer (shown only when [routeMapLayersEnabled] is true). */
    var routeLayerTelemetry: Boolean
        get() = prefs.getBoolean("route_layer_telemetry", true)
        set(value) = prefs.edit().putBoolean("route_layer_telemetry", value).apply()

    /** Route point inspector, summary sidebar & elevation profile chart (shown only when [routeMapLayersEnabled] is true). */
    var routeLayerInspector: Boolean
        get() = prefs.getBoolean("route_layer_inspector", true)
        set(value) = prefs.edit().putBoolean("route_layer_inspector", value).apply()

    /** Live inclinometer badge on the map (shown only when [routeMapLayersEnabled] is true). */
    var routeLayerInclinometer: Boolean
        get() = prefs.getBoolean("route_layer_inclinometer", false)
        set(value) = prefs.edit().putBoolean("route_layer_inclinometer", value).apply()

    /** Last parked spot ("Onde Parei") pin on the map (shown only when [routeMapLayersEnabled] is true). */
    var routeLayerParking: Boolean
        get() = prefs.getBoolean("route_layer_parking", false)
        set(value) = prefs.edit().putBoolean("route_layer_parking", value).apply()

    // --- Dashcam & Sentry Mode ---
    var dashcamEnabled: Boolean
        get() = prefs.getBoolean("dashcam_enabled", false)
        set(value) = prefs.edit().putBoolean("dashcam_enabled", value).apply()

    var sentryEnabled: Boolean
        get() = prefs.getBoolean("sentry_enabled", false)
        set(value) = prefs.edit().putBoolean("sentry_enabled", value).apply()

    var dashcamSegmentMinutes: Int
        get() = prefs.getInt("dashcam_segment_minutes", 3).coerceIn(1, 15)
        set(value) = prefs.edit().putInt("dashcam_segment_minutes", value.coerceIn(1, 15)).apply()

    var dashcamMaxStorageMb: Int
        get() = prefs.getInt("dashcam_max_storage_mb", 2048).coerceIn(128, 32768)
        set(value) = prefs.edit().putInt("dashcam_max_storage_mb", value.coerceIn(128, 32768)).apply()

    var sentryMinBatteryPercent: Int
        get() = prefs.getInt("sentry_min_battery_percent", 20).coerceIn(5, 50)
        set(value) = prefs.edit().putInt("sentry_min_battery_percent", value.coerceIn(5, 50)).apply()

    var sentryMotionThresholdPercent: Float
        get() = prefs.getFloat("sentry_motion_threshold_percent", 3.5f).coerceIn(0.5f, 50f)
        set(value) = prefs.edit().putFloat("sentry_motion_threshold_percent", value.coerceIn(0.5f, 50f)).apply()

    /** Empty = auto-pick best available Camera2 ID (external -> back -> front). */
    var dashcamCameraId: String
        get() = prefs.getString("dashcam_camera_id", "") ?: ""
        set(value) = prefs.edit().putString("dashcam_camera_id", value.trim()).apply()

    /** AVM lens projection preset: "ORIGINAL" (raw), "NORMAL" (gentle dewarp, default), or "LINEAR" (rectilinear). */
    var avmLensMode: String
        get() = prefs.getString("avm_lens_mode", "NORMAL") ?: "NORMAL"
        set(value) = prefs.edit().putString("avm_lens_mode", value.trim().uppercase()).apply()

    var dashcamRecordAudio: Boolean
        get() = prefs.getBoolean("dashcam_record_audio", false)
        set(value) = prefs.edit().putBoolean("dashcam_record_audio", value).apply()

    var protectedClipSeconds: Int
        get() {
            val raw = if (prefs.contains("protected_clip_seconds")) {
                prefs.getInt("protected_clip_seconds", 30)
            } else {
                prefs.getInt("sentry_clip_seconds", 30)
            }
            return raw.coerceIn(10, 180)
        }
        set(value) {
            val clamped = value.coerceIn(10, 180)
            prefs.edit()
                .putInt("protected_clip_seconds", clamped)
                .putInt("sentry_clip_seconds", clamped)
                .apply()
        }

    @Deprecated("Use protectedClipSeconds", ReplaceWith("protectedClipSeconds"))
    var sentryClipSeconds: Int
        get() = protectedClipSeconds
        set(value) {
            protectedClipSeconds = value
        }

    // --- Connected car: Web Dashboard, Telegram, MQTT/HA, Proximity, LAN Backup, OTA ---
    var webServerEnabled: Boolean
        get() = prefs.getBoolean("web_server_enabled", false)
        set(value) = prefs.edit().putBoolean("web_server_enabled", value).apply()

    var webServerPort: Int
        get() = prefs.getInt("web_server_port", 8787).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt("web_server_port", value.coerceIn(1024, 65535)).apply()

    var webTunnelUrl: String
        get() = prefs.getString("web_tunnel_url", "") ?: ""
        set(value) = prefs.edit().putString("web_tunnel_url", value.trim()).apply()

    /** Comma- or newline-separated CORS origins allowed to access WebDashboardServer (e.g. https://byd-app.vercel.app). */
    var webAllowedOrigins: String
        get() = prefs.getString("web_allowed_origins", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("web_allowed_origins", value.trim()).apply()

    fun parsedWebAllowedOrigins(): Set<String> = webAllowedOrigins
        .split(',', '\n', ';', ' ')
        .map { it.trim().trimEnd('/') }
        .filter { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
        .toSet()

    // --- Mobile companion internet sync & remote authentication ---
    var cloudSyncEnabled: Boolean
        get() = prefs.getBoolean("cloud_sync_enabled", false)
        set(value) = prefs.edit().putBoolean("cloud_sync_enabled", value).apply()

    var cloudSyncUrl: String
        get() = prefs.getString("cloud_sync_url", "") ?: ""
        set(value) = prefs.edit().putString("cloud_sync_url", value.trim()).apply()

    var remoteApiToken: String
        get() = prefs.getString("remote_api_token", "") ?: ""
        set(value) = prefs.edit().putString("remote_api_token", value.trim()).apply()

    var cloudSyncIntervalSec: Int
        get() = prefs.getInt("cloud_sync_interval_sec", 15).coerceIn(5, 300)
        set(value) = prefs.edit().putInt("cloud_sync_interval_sec", value.coerceIn(5, 300)).apply()

    var cloudSyncIncludeSnapshot: Boolean
        get() = prefs.getBoolean("cloud_sync_include_snapshot", true)
        set(value) = prefs.edit().putBoolean("cloud_sync_include_snapshot", value).apply()

    var vehicleDisplayName: String
        get() = prefs.getString("vehicle_display_name", "BYD Song Plus DM-i 2024") ?: "BYD Song Plus DM-i 2024"
        set(value) = prefs.edit().putString("vehicle_display_name", value.trim().ifBlank { "BYD Song Plus DM-i 2024" }).apply()

    var telegramBotToken: String
        get() = prefs.getString("telegram_bot_token", "") ?: ""
        set(value) = prefs.edit().putString("telegram_bot_token", value.trim()).apply()

    var telegramChatId: String
        get() = prefs.getString("telegram_chat_id", "") ?: ""
        set(value) = prefs.edit().putString("telegram_chat_id", value.trim()).apply()

    var telegramAlertsEnabled: Boolean
        get() = prefs.getBoolean("telegram_alerts_enabled", false)
        set(value) = prefs.edit().putBoolean("telegram_alerts_enabled", value).apply()

    var mqttEnabled: Boolean
        get() = prefs.getBoolean("mqtt_enabled", false)
        set(value) = prefs.edit().putBoolean("mqtt_enabled", value).apply()

    var mqttHost: String
        get() = prefs.getString("mqtt_host", "") ?: ""
        set(value) = prefs.edit().putString("mqtt_host", value.trim()).apply()

    var mqttPort: Int
        get() = prefs.getInt("mqtt_port", 1883).coerceIn(1, 65535)
        set(value) = prefs.edit().putInt("mqtt_port", value.coerceIn(1, 65535)).apply()

    var mqttUser: String
        get() = prefs.getString("mqtt_user", "") ?: ""
        set(value) = prefs.edit().putString("mqtt_user", value.trim()).apply()

    var mqttPassword: String
        get() = prefs.getString("mqtt_password", "") ?: ""
        set(value) = prefs.edit().putString("mqtt_password", value).apply()

    var mqttTopicPrefix: String
        get() = prefs.getString("mqtt_topic_prefix", "songplus") ?: "songplus"
        set(value) = prefs.edit().putString("mqtt_topic_prefix", value.trim().ifBlank { "songplus" }).apply()

    var proximityEnabled: Boolean
        get() = prefs.getBoolean("proximity_enabled", false)
        set(value) = prefs.edit().putBoolean("proximity_enabled", value).apply()

    /** Comma-separated Bluetooth MAC addresses */
    var proximityTrustedMacs: String
        get() = prefs.getString("proximity_trusted_macs", "") ?: ""
        set(value) = prefs.edit().putString("proximity_trusted_macs", value.trim()).apply()

    var proximityUnlockRssi: Int
        get() = prefs.getInt("proximity_unlock_rssi", -68)
        set(value) = prefs.edit().putInt("proximity_unlock_rssi", value).apply()

    var proximityLockRssi: Int
        get() = prefs.getInt("proximity_lock_rssi", -85)
        set(value) = prefs.edit().putInt("proximity_lock_rssi", value).apply()

    var homeWifiSsid: String
        get() = prefs.getString("home_wifi_ssid", "") ?: ""
        set(value) = prefs.edit().putString("home_wifi_ssid", value.trim()).apply()

    var lanBackupUrl: String
        get() = prefs.getString("lan_backup_url", "") ?: ""
        set(value) = prefs.edit().putString("lan_backup_url", value.trim()).apply()

    var otaRepoSlug: String
        get() {
            val raw = prefs.getString("ota_repo_slug", DEFAULT_OTA_REPO_SLUG)?.trim().orEmpty()
            return if (raw.isBlank() || raw == LEGACY_OTA_REPO_SLUG) DEFAULT_OTA_REPO_SLUG else raw
        }
        set(value) = prefs.edit().putString("ota_repo_slug", value.trim().ifBlank { DEFAULT_OTA_REPO_SLUG }).apply()

    var lastInstalledVersionCode: Int
        get() = prefs.getInt("last_installed_version_code", -1)
        set(value) = prefs.edit().putInt("last_installed_version_code", value).apply()

    // --- Editable shell commands (legacy + full JSON map for all VehicleActions) ---
    var parkCheckCmd: String
        get() = prefs.getString("park_check_cmd", "") ?: ""
        set(value) = prefs.edit().putString("park_check_cmd", value.trim()).apply()

    var ecoModeCmd: String
        get() = prefs.getString("eco_mode_cmd", "") ?: ""
        set(value) = prefs.edit().putString("eco_mode_cmd", value.trim()).apply()

    var highRegenCmd: String
        get() = prefs.getString("high_regen_cmd", "") ?: ""
        set(value) = prefs.edit().putString("high_regen_cmd", value.trim()).apply()

    fun getCommand(key: String): String {
        val map = getAllCommands()
        val found = map[key].orEmpty()
        if (found.isNotBlank()) return found
        return when (key) {
            "PARK_CHECK" -> parkCheckCmd
            "DRIVE_MODE_ECO" -> ecoModeCmd
            "REGEN_HIGH" -> highRegenCmd
            else -> ""
        }
    }

    fun setCommand(key: String, cmd: String) {
        val trimmed = cmd.trim()
        val map = getAllCommands().toMutableMap()
        if (trimmed.isBlank()) {
            map.remove(key)
        } else {
            map[key] = trimmed
        }
        putAllCommands(map)
        when (key) {
            "PARK_CHECK" -> parkCheckCmd = trimmed
            "DRIVE_MODE_ECO" -> ecoModeCmd = trimmed
            "REGEN_HIGH" -> highRegenCmd = trimmed
        }
    }

    fun getAllCommands(): Map<String, String> {
        val raw = prefs.getString("custom_commands_json", null) ?: return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = mutableMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (v.isNotBlank()) result[k] = v
            }
            result
        }.getOrDefault(emptyMap())
    }

    fun putAllCommands(map: Map<String, String>) {
        val obj = JSONObject()
        map.forEach { (k, v) ->
            if (v.isNotBlank()) obj.put(k, v.trim())
        }
        prefs.edit().putString("custom_commands_json", obj.toString()).apply()
    }

    // --- Split-screen (NATIVE / OVERLAY / FREEFORM) ---
    /** "NATIVE" (Android/BYD split-screen), "OVERLAY" (floating TYPE_APPLICATION_OVERLAY), or "FREEFORM" (ADB mode 5). */
    var splitMode: String
        get() {
            val raw = prefs.getString("split_mode", "NATIVE") ?: "NATIVE"
            return when (raw.trim().uppercase()) {
                "OVERLAY" -> "OVERLAY"
                "FREEFORM" -> "FREEFORM"
                else -> "NATIVE"
            }
        }
        set(value) {
            val norm = when (value.trim().uppercase()) {
                "OVERLAY" -> "OVERLAY"
                "FREEFORM" -> "FREEFORM"
                else -> "NATIVE"
            }
            prefs.edit().putString("split_mode", norm).apply()
        }

    var app1Package: String
        get() = prefs.getString("split_app1_pkg", "com.waze") ?: "com.waze"
        set(value) = prefs.edit().putString("split_app1_pkg", value.trim()).apply()

    var app2Package: String
        get() = prefs.getString("split_app2_pkg", "com.google.android.youtube") ?: "com.google.android.youtube"
        set(value) = prefs.edit().putString("split_app2_pkg", value.trim()).apply()

    /** Percentage of primary dimension allocated to App 1 (range: 15..85). */
    var splitRatioPercent: Int
        get() = prefs.getInt("split_ratio_percent", 65).coerceIn(15, 85)
        set(value) = prefs.edit().putInt("split_ratio_percent", value.coerceIn(15, 85)).apply()

    /** "HORIZONTAL" (side-by-side) or "VERTICAL" (top/bottom). */
    var splitOrientation: String
        get() = prefs.getString("split_orientation", "HORIZONTAL") ?: "HORIZONTAL"
        set(value) {
            val norm = if (value.equals("VERTICAL", ignoreCase = true)) "VERTICAL" else "HORIZONTAL"
            prefs.edit().putString("split_orientation", norm).apply()
        }

    var autoLaunchSplitOnBoot: Boolean
        get() = prefs.getBoolean("auto_launch_split_on_boot", false)
        set(value) = prefs.edit().putBoolean("auto_launch_split_on_boot", value).apply()

    var splitDividerGapPx: Int
        get() = prefs.getInt("split_divider_gap_px", 8).coerceIn(0, 48)
        set(value) = prefs.edit().putInt("split_divider_gap_px", value.coerceIn(0, 48)).apply()

    /** Top margin in px. -1 = auto BYD safe area (80px on screens >= 1000px tall). */
    var splitTopMarginPx: Int
        get() = prefs.getInt("split_top_margin_px", -1).coerceIn(-1, 400)
        set(value) = prefs.edit().putInt("split_top_margin_px", value.coerceIn(-1, 400)).apply()

    /** Bottom margin in px. -1 = auto BYD safe area (90px on screens >= 1000px tall). */
    var splitBottomMarginPx: Int
        get() = prefs.getInt("split_bottom_margin_px", -1).coerceIn(-1, 400)
        set(value) = prefs.edit().putInt("split_bottom_margin_px", value.coerceIn(-1, 400)).apply()

    /** Show live draggable divider & resize toolbar overlay when split is active. */
    var splitResizeHandleEnabled: Boolean
        get() = prefs.getBoolean("split_resize_handle_enabled", true)
        set(value) = prefs.edit().putBoolean("split_resize_handle_enabled", value).apply()

    /** Hide the top Android status bar via `wm overscan` while split-screen is in the foreground. */
    var splitHideStatusBar: Boolean
        get() = prefs.getBoolean("split_hide_status_bar", false)
        set(value) = prefs.edit().putBoolean("split_hide_status_bar", value).apply()

    /** Automatically exit split so the reverse/360° camera opens 100% fullscreen, then restore split. */
    var splitAutoFullscreenOnReverse: Boolean
        get() = prefs.getBoolean("split_auto_fullscreen_on_reverse", true)
        set(value) = prefs.edit().putBoolean("split_auto_fullscreen_on_reverse", value).apply()

    /** When true, use independent custom bounds ("l,t,r,b") for App 1 and App 2. */
    var splitFreeformManualEnabled: Boolean
        get() = prefs.getBoolean("split_freeform_manual_enabled", false)
        set(value) = prefs.edit().putBoolean("split_freeform_manual_enabled", value).apply()

    /** Custom bounds for App 1 in freeform manual mode: "left,top,right,bottom". */
    var splitApp1CustomBounds: String
        get() = prefs.getString("split_app1_custom_bounds", "") ?: ""
        set(value) = prefs.edit().putString("split_app1_custom_bounds", value.trim()).apply()

    /** Custom bounds for App 2 in freeform manual mode: "left,top,right,bottom". */
    var splitApp2CustomBounds: String
        get() = prefs.getString("split_app2_custom_bounds", "") ?: ""
        set(value) = prefs.edit().putString("split_app2_custom_bounds", value.trim()).apply()

    // --- Audio: Bass Booster & Equalizer ---
    var eqEnabled: Boolean
        get() = prefs.getBoolean("eq_enabled", false)
        set(value) = prefs.edit().putBoolean("eq_enabled", value).apply()

    /** BassBoost strength: 0..1000 */
    var bassBoostStrength: Int
        get() = prefs.getInt("bass_boost_strength", 400).coerceIn(0, 1000)
        set(value) = prefs.edit().putInt("bass_boost_strength", value.coerceIn(0, 1000)).apply()

    /** LoudnessEnhancer gain in millibels: 0..1000 */
    var loudnessGainMb: Int
        get() = prefs.getInt("loudness_gain_mb", 0).coerceIn(0, 1000)
        set(value) = prefs.edit().putInt("loudness_gain_mb", value.coerceIn(0, 1000)).apply()

    var eqPreset: String
        get() = prefs.getString("eq_preset", "Bass") ?: "Bass"
        set(value) = prefs.edit().putString("eq_preset", value).apply()

    fun getBandLevel(band: Int, defaultMb: Short = 0): Short {
        return prefs.getInt("eq_band_$band", defaultMb.toInt()).toShort()
    }

    fun setBandLevel(band: Int, levelMb: Short) {
        prefs.edit().putInt("eq_band_$band", levelMb.toInt()).apply()
    }

    // --- Voice Feedback: Gemini Text-to-Speech (PT-BR) ---
    var ttsEnabled: Boolean
        get() = prefs.getBoolean("tts_enabled", false)
        set(value) = prefs.edit().putBoolean("tts_enabled", value).apply()

    var geminiApiKey: String
        get() {
            val saved = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
            return saved.ifEmpty { BuildConfig.GEMINI_API_KEY.trim() }
        }
        set(value) {
            val clean = value.trim()
            val editor = prefs.edit()
            if (clean.isEmpty()) {
                editor.remove("gemini_api_key")
            } else {
                editor.putString("gemini_api_key", clean)
            }
            editor.putBoolean("gemini_key_from_embedded", false).apply()
        }

    fun hasSavedGeminiApiKey(): Boolean =
        prefs.getString("gemini_api_key", "")?.trim().orEmpty().isNotEmpty()

    fun clearGeminiApiKey() {
        prefs.edit()
            .remove("gemini_api_key")
            .putBoolean("gemini_key_from_embedded", false)
            .apply()
    }

    /** Returns a non-sensitive masked summary suitable for UI / LAN status (never exposes full secret). */
    fun geminiApiKeyMasked(): String {
        val key = geminiApiKey
        if (key.isBlank()) return "Não configurada"
        return when {
            key.length <= 8 -> "•••• (${key.length} chars)"
            else -> "${key.take(4)}••••${key.takeLast(4)}"
        }
    }

    /**
     * If a local/custom build embeds a new [BuildConfig.GEMINI_API_KEY], rotates any previously
     * embedded key without clobbering a newer key explicitly configured by the user.
     */
    fun syncEmbeddedGeminiKeyIfRotated(embeddedKey: String = BuildConfig.GEMINI_API_KEY.trim()): Boolean {
        if (embeddedKey.isEmpty()) return false
        val newHash = sha256Hex(embeddedKey)
        val prevHash = prefs.getString("embedded_gemini_key_hash", "")?.trim().orEmpty()
        if (newHash == prevHash) return false

        val saved = prefs.getString("gemini_api_key", "")?.trim().orEmpty()
        val fromEmbedded = prefs.getBoolean("gemini_key_from_embedded", false)
        val savedMatchesPrevEmbedded = saved.isNotEmpty() && prevHash.isNotEmpty() && sha256Hex(saved) == prevHash

        val editor = prefs.edit().putString("embedded_gemini_key_hash", newHash)
        var rotated = false
        if (saved.isEmpty() || fromEmbedded || savedMatchesPrevEmbedded) {
            editor.putString("gemini_api_key", embeddedKey)
                .putBoolean("gemini_key_from_embedded", true)
            rotated = true
        }
        editor.apply()
        return rotated
    }

    private fun sha256Hex(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    var geminiTtsModel: String
        get() = prefs.getString("gemini_tts_model", "gemini-3.8-flash-lite-tts")?.trim()
            .takeUnless { it.isNullOrBlank() } ?: "gemini-3.8-flash-lite-tts"
        set(value) = prefs.edit()
            .putString("gemini_tts_model", value.trim().ifBlank { "gemini-3.8-flash-lite-tts" })
            .apply()

    var geminiTtsVoice: String
        get() = prefs.getString("gemini_tts_voice", "Kore")?.trim()
            .takeUnless { it.isNullOrBlank() } ?: "Kore"
        set(value) = prefs.edit()
            .putString("gemini_tts_voice", value.trim().ifBlank { "Kore" })
            .apply()

    var geminiTtsStyle: String
        get() = prefs.getString(
            "gemini_tts_style",
            "Voz natural de assistente automotivo em português brasileiro, clara, curta e amigável"
        ) ?: "Voz natural de assistente automotivo em português brasileiro, clara, curta e amigável"
        set(value) = prefs.edit().putString("gemini_tts_style", value.trim()).apply()

    var ttsCacheEnabled: Boolean
        get() = prefs.getBoolean("tts_cache_enabled", true)
        set(value) = prefs.edit().putBoolean("tts_cache_enabled", value).apply()

    var ttsFallbackAndroid: Boolean
        get() = prefs.getBoolean("tts_fallback_android", true)
        set(value) = prefs.edit().putBoolean("tts_fallback_android", value).apply()

    var ttsSpeakOnlyOnSuccess: Boolean
        get() = prefs.getBoolean("tts_speak_only_on_success", false)
        set(value) = prefs.edit().putBoolean("tts_speak_only_on_success", value).apply()

    // --- Gemini Live (Conversational Voice) & MCP Server ---
    var geminiLiveEnabled: Boolean
        get() = prefs.getBoolean("gemini_live_enabled", false)
        set(value) = prefs.edit().putBoolean("gemini_live_enabled", value).apply()

    var geminiLiveModel: String
        get() = prefs.getString("gemini_live_model", "models/gemini-live-1")?.trim()
            .takeUnless { it.isNullOrBlank() } ?: "models/gemini-live-1"
        set(value) = prefs.edit()
            .putString("gemini_live_model", value.trim().ifBlank { "models/gemini-live-1" })
            .apply()

    var geminiLiveVoice: String
        get() = prefs.getString("gemini_live_voice", "Aoede")?.trim()
            .takeUnless { it.isNullOrBlank() } ?: "Aoede"
        set(value) = prefs.edit()
            .putString("gemini_live_voice", value.trim().ifBlank { "Aoede" })
            .apply()

    /** Silence auto-close timeout in seconds. 0 = stay open continuously until user closes. */
    var geminiLiveIdleTimeoutSec: Int
        get() = prefs.getInt("gemini_live_idle_timeout_sec", 90).coerceIn(0, 600)
        set(value) = prefs.edit().putInt("gemini_live_idle_timeout_sec", value.coerceIn(0, 600)).apply()

    var geminiLiveFallbackOffline: Boolean
        get() = prefs.getBoolean("gemini_live_fallback_offline", true)
        set(value) = prefs.edit().putBoolean("gemini_live_fallback_offline", value).apply()

    /** Enables native Google Search grounding inside Gemini Live sessions (default: true). */
    var geminiLiveGoogleSearchEnabled: Boolean
        get() = prefs.getBoolean("gemini_live_google_search_enabled", true)
        set(value) = prefs.edit().putBoolean("gemini_live_google_search_enabled", value).apply()

    /** Auto-open Gemini Live greeting HUD when the car boots (requires geminiLiveEnabled + API key). */
    var geminiLiveBootGreetingEnabled: Boolean
        get() = prefs.getBoolean("gemini_live_boot_greeting_enabled", true)
        set(value) = prefs.edit().putBoolean("gemini_live_boot_greeting_enabled", value).apply()

    /** Post-greeting silence auto-close timeout in seconds (default: 3s). */
    var geminiLiveBootSilenceSec: Int
        get() = prefs.getInt("gemini_live_boot_silence_sec", 3).coerceIn(2, 30)
        set(value) = prefs.edit().putInt("gemini_live_boot_silence_sec", value.coerceIn(2, 30)).apply()

    /** Morning office destination for Tue/Wed/Thu 06:00–07:00 auto-navigation. */
    var geminiLiveWorkDestination: String
        get() = prefs.getString("gemini_live_work_destination", "Google Office Vila Olímpia, São Paulo")
            ?.trim().takeUnless { it.isNullOrBlank() } ?: "Google Office Vila Olímpia, São Paulo"
        set(value) = prefs.edit()
            .putString("gemini_live_work_destination", value.trim().ifBlank { "Google Office Vila Olímpia, São Paulo" })
            .apply()

    /** Home address used for afternoon return from Vila Olímpia (optional). */
    var geminiLiveHomeDestination: String
        get() = prefs.getString("gemini_live_home_destination", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("gemini_live_home_destination", value.trim()).apply()

    /** Auto-activate proactive trip mode (Waze + active autonomy + ETA) when Gemini Live starts. */
    var geminiLiveProactiveAutoStart: Boolean
        get() = prefs.getBoolean("gemini_live_proactive_auto_start", false)
        set(value) = prefs.edit().putBoolean("gemini_live_proactive_auto_start", value).apply()

    /** Interval (seconds) between periodic proactive spoken updates while driving on a Waze route. */
    var geminiLiveProactiveIntervalSec: Int
        get() = prefs.getInt("gemini_live_proactive_interval_sec", 300).coerceIn(60, 1_800)
        set(value) = prefs.edit().putInt("gemini_live_proactive_interval_sec", value.coerceIn(60, 1_800)).apply()

    var mcpHttpEnabled: Boolean
        get() = prefs.getBoolean("mcp_http_enabled", false)
        set(value) = prefs.edit().putBoolean("mcp_http_enabled", value).apply()

    var mcpRequireSensitiveConfirmation: Boolean
        get() = prefs.getBoolean("mcp_require_confirmation", true)
        set(value) = prefs.edit().putBoolean("mcp_require_confirmation", value).apply()

    // --- UI Theme ---
    /** "OCEAN_SPATIAL" (padrão) ou "OBSIDIAN_DETAILED" (detalhado/secundário) */
    var cockpitTheme: String
        get() = CockpitTheme.fromKey(prefs.getString("cockpit_theme", CockpitTheme.OCEAN_SPATIAL.key)).key
        set(value) = prefs.edit().putString("cockpit_theme", CockpitTheme.fromKey(value).key).apply()

    val activeCockpitTheme: CockpitTheme
        get() = CockpitTheme.fromKey(cockpitTheme)

    /** Toggle visibility of the Waze fast-access widget on the Ocean home screen. */
    var oceanShowWazeWidget: Boolean
        get() = prefs.getBoolean("ocean_show_waze_widget", true)
        set(value) = prefs.edit().putBoolean("ocean_show_waze_widget", value).apply()

    /** Toggle visibility of the YouTube mini-player widget on the Ocean home screen. */
    var oceanShowYouTubeWidget: Boolean
        get() = prefs.getBoolean("ocean_show_youtube_widget", true)
        set(value) = prefs.edit().putBoolean("ocean_show_youtube_widget", value).apply()

    // --- Remote write diagnostics (Google Apps Script / Sheets) ---
    var debugWriteLogEnabled: Boolean
        get() = prefs.getBoolean("debug_write_log_enabled", false)
        set(value) = prefs.edit().putBoolean("debug_write_log_enabled", value).apply()

    var debugSheetUrl: String
        get() = prefs.getString("debug_sheet_url", DEFAULT_DEBUG_SHEET_URL)?.trim().orEmpty()
        set(value) = prefs.edit().putString("debug_sheet_url", value.trim()).apply()

    var debugSheetToken: String
        get() = prefs.getString("debug_sheet_token", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("debug_sheet_token", value.trim()).apply()

    // --- Energy calibration, HMI, audio, security & Wave 1/2 features ---
    var fuelEnergyKwhPerL: Float
        get() = prefs.getFloat("fuel_energy_kwh_per_l", 8.08f).coerceIn(4f, 15f)
        set(value) = prefs.edit().putFloat("fuel_energy_kwh_per_l", value.coerceIn(4f, 15f)).apply()

    var etaObc: Float
        get() = prefs.getFloat("eta_obc", 0.90f).coerceIn(0.5f, 1.0f)
        set(value) = prefs.edit().putFloat("eta_obc", value.coerceIn(0.5f, 1.0f)).apply()

    var highContrastDayMode: Boolean
        get() = prefs.getBoolean("high_contrast_day_mode", false)
        set(value) = prefs.edit().putBoolean("high_contrast_day_mode", value).apply()

    var svcEnabled: Boolean
        get() = prefs.getBoolean("svc_enabled", false)
        set(value) = prefs.edit().putBoolean("svc_enabled", value).apply()

    var useVoiceCommAudio: Boolean
        get() = prefs.getBoolean("use_voice_comm_audio", false)
        set(value) = prefs.edit().putBoolean("use_voice_comm_audio", value).apply()

    var garageReminderEnabled: Boolean
        get() = prefs.getBoolean("garage_reminder_enabled", true)
        set(value) = prefs.edit().putBoolean("garage_reminder_enabled", value).apply()

    var garageReminderSocThreshold: Int
        get() = prefs.getInt("garage_reminder_soc_threshold", 40).coerceIn(10, 95)
        set(value) = prefs.edit().putInt("garage_reminder_soc_threshold", value.coerceIn(10, 95)).apply()

    var parkingSpotPhotoEnabled: Boolean
        get() = prefs.getBoolean("parking_spot_photo_enabled", true)
        set(value) = prefs.edit().putBoolean("parking_spot_photo_enabled", value).apply()

    var weatherAutomationEnabled: Boolean
        get() = prefs.getBoolean("weather_automation_enabled", false)
        set(value) = prefs.edit().putBoolean("weather_automation_enabled", value).apply()

    var hillStrategyEnabled: Boolean
        get() = prefs.getBoolean("hill_strategy_enabled", true)
        set(value) = prefs.edit().putBoolean("hill_strategy_enabled", value).apply()

    var valetModeEnabled: Boolean
        get() = prefs.getBoolean("valet_mode_enabled", false)
        set(value) = prefs.edit().putBoolean("valet_mode_enabled", value).apply()

    var valetPin: String
        get() = prefs.getString("valet_pin", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("valet_pin", value.trim()).apply()

    var remoteActionPin: String
        get() = prefs.getString("remote_action_pin", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("remote_action_pin", value.trim()).apply()

    var webAuthToken: String
        get() = prefs.getString("web_auth_token", "")?.trim().orEmpty()
        set(value) = prefs.edit().putString("web_auth_token", value.trim()).apply()

    var evccPvPowerTopic: String
        get() = prefs.getString("evcc_pv_power_topic", "evcc/site/pvPower")?.trim()
            .takeUnless { it.isNullOrBlank() } ?: "evcc/site/pvPower"
        set(value) = prefs.edit()
            .putString("evcc_pv_power_topic", value.trim().ifBlank { "evcc/site/pvPower" })
            .apply()

    var mqttUseTls: Boolean
        get() = prefs.getBoolean("mqtt_use_tls", false)
        set(value) = prefs.edit().putBoolean("mqtt_use_tls", value).apply()

    // --- Floating overlay persisted coordinates (Int.MIN_VALUE = auto safe default) ---
    var overlayQuickX: Int
        get() = prefs.getInt("overlay_quick_x", Int.MIN_VALUE)
        set(value) = prefs.edit().putInt("overlay_quick_x", value).apply()

    var overlayQuickY: Int
        get() = prefs.getInt("overlay_quick_y", Int.MIN_VALUE)
        set(value) = prefs.edit().putInt("overlay_quick_y", value).apply()

    var overlayTelemetryX: Int
        get() = prefs.getInt("overlay_telemetry_x", Int.MIN_VALUE)
        set(value) = prefs.edit().putInt("overlay_telemetry_x", value).apply()

    var overlayTelemetryY: Int
        get() = prefs.getInt("overlay_telemetry_y", Int.MIN_VALUE)
        set(value) = prefs.edit().putInt("overlay_telemetry_y", value).apply()

    // --- Backup helpers ---
    fun exportRawMap(): JSONObject {
        val obj = JSONObject()
        val sensitiveKeys = setOf(
            "gemini_api_key",
            "embedded_gemini_key_hash",
            "gemini_key_from_embedded",
            "remote_api_token",
            "telegram_bot_token",
            "mqtt_password",
            "debug_sheet_token",
            "valet_pin",
            "remote_action_pin",
            "web_auth_token"
        )
        prefs.all.forEach { (k, v) ->
            if (k in sensitiveKeys) return@forEach
            when (v) {
                is Boolean, is Int, is Long, is Float, is Double, is String -> {
                    obj.put(k, JSONObject().put("t", v::class.simpleName).put("v", v))
                }
            }
        }
        return obj
    }

    fun importRawMap(obj: JSONObject) {
        val preservedSecrets = mapOf(
            "gemini_api_key" to prefs.getString("gemini_api_key", null),
            "remote_api_token" to prefs.getString("remote_api_token", null),
            "telegram_bot_token" to prefs.getString("telegram_bot_token", null),
            "mqtt_password" to prefs.getString("mqtt_password", null),
            "debug_sheet_token" to prefs.getString("debug_sheet_token", null),
            "valet_pin" to prefs.getString("valet_pin", null),
            "remote_action_pin" to prefs.getString("remote_action_pin", null),
            "web_auth_token" to prefs.getString("web_auth_token", null)
        )
        val editor = prefs.edit().clear()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = obj.optJSONObject(k) ?: continue
            val t = entry.optString("t")
            when (t) {
                "Boolean" -> editor.putBoolean(k, entry.optBoolean("v"))
                "Int" -> editor.putInt(k, entry.optInt("v"))
                "Long" -> editor.putLong(k, entry.optLong("v"))
                "Float" -> editor.putFloat(k, entry.optDouble("v").toFloat())
                "Double" -> editor.putFloat(k, entry.optDouble("v").toFloat())
                "String" -> editor.putString(k, entry.optString("v"))
            }
        }
        preservedSecrets.forEach { (k, v) ->
            if (!obj.has(k) && !v.isNullOrEmpty()) editor.putString(k, v)
        }
        editor.apply()
    }
}
