package br.com.songplus.companion.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.audio.BassBoostEqualizerManager
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.LanBackupManager
import br.com.songplus.companion.connected.ProximityManager
import br.com.songplus.companion.connected.TelegramNotifier
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.BackupManager
import br.com.songplus.companion.extras.CarProjectionHelper
import br.com.songplus.companion.extras.ClusterProjectionManager
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.overlay.FloatingOverlayManager
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service hosting all v2.0 Song Plus DM-i Companion subsystems:
 * audio EQ/BassBoost, ADB vehicle controller, split-screen presets, overlays,
 * dashcam/sentry manager, embedded web dashboard, Telegram/MQTT helpers, proximity, and backup.
 */
class CompanionService : Service() {

    companion object {
        const val ACTION_START = "br.com.songplus.companion.action.START"
        const val ACTION_BOOT_AUTOMATION = "br.com.songplus.companion.action.BOOT_AUTOMATION"
        private const val CHANNEL_ID = "song_plus_companion_channel"
        private const val NOTIFICATION_ID = 1001
    }

    inner class LocalBinder : Binder() {
        fun getService(): CompanionService = this@CompanionService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    lateinit var prefs: AppPrefs
        private set
    lateinit var stateStore: VehicleStateStore
        private set
    lateinit var widgetRepo: WidgetRepository
        private set
    lateinit var profileRepo: DriverProfileRepository
        private set
    lateinit var splitPresetRepo: SplitPresetRepository
        private set
    lateinit var dockRepo: DockRepository
        private set
    lateinit var tripRepo: TripAndBatteryRepository
        private set
    lateinit var adbClient: LocalAdbClient
        private set
    lateinit var vehicleController: BydVehicleController
        private set
    lateinit var splitManager: FreeformSplitManager
        private set
    lateinit var audioManager: BassBoostEqualizerManager
        private set
    lateinit var dashcamManager: DashcamSentryManager
        private set
    lateinit var telegramNotifier: TelegramNotifier
        private set
    lateinit var webServer: WebDashboardServer
        private set
    lateinit var overlayManager: FloatingOverlayManager
        private set
    lateinit var proximityManager: ProximityManager
        private set
    lateinit var lanBackupManager: LanBackupManager
        private set
    lateinit var clusterManager: ClusterProjectionManager
        private set
    lateinit var carProjectionHelper: CarProjectionHelper
        private set
    lateinit var backupManager: BackupManager
        private set

    private val audioSessionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val sessionId = intent?.getIntExtra(
                android.media.audiofx.AudioEffect.EXTRA_AUDIO_SESSION,
                -1
            ) ?: return
            if (sessionId <= 0) return
            when (intent.action) {
                android.media.audiofx.AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    audioManager.attachSession(sessionId)
                }
                android.media.audiofx.AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    audioManager.detachSession(sessionId)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        stateStore = VehicleStateStore()
        widgetRepo = WidgetRepository(this)
        profileRepo = DriverProfileRepository(this)
        splitPresetRepo = SplitPresetRepository(this)
        dockRepo = DockRepository(this)
        tripRepo = TripAndBatteryRepository(this, prefs)
        adbClient = LocalAdbClient(this)
        vehicleController = BydVehicleController(adbClient, prefs, stateStore)
        splitManager = FreeformSplitManager(this, adbClient, prefs)
        audioManager = BassBoostEqualizerManager(prefs)
        dashcamManager = DashcamSentryManager(this, prefs)
        telegramNotifier = TelegramNotifier(prefs)
        overlayManager = FloatingOverlayManager(this)
        proximityManager = ProximityManager(prefs)
        lanBackupManager = LanBackupManager(prefs)
        clusterManager = ClusterProjectionManager(this, adbClient, prefs)
        carProjectionHelper = CarProjectionHelper(this)
        backupManager = BackupManager(
            this,
            prefs,
            widgetRepo,
            profileRepo,
            splitPresetRepo,
            dockRepo,
            tripRepo
        )
        webServer = WebDashboardServer(stateStore, dashcamManager) { cmdKey ->
            val action = VehicleAction.fromKey(cmdKey)
            if (action != null) {
                vehicleController.executeAction(action).summary
            } else {
                "Comando desconhecido: $cmdKey"
            }
        }

        // Sync initial snapshot from persisted prefs
        stateStore.update {
            it.copy(
                driveMode = prefs.driveMode,
                highRegen = prefs.highRegenEnabled,
                evHevMode = prefs.evHevMode,
                steeringFeel = prefs.steeringFeel,
                brakeFeel = prefs.brakeFeel,
                sentryArmed = prefs.sentryEnabled,
                dashcamRecording = prefs.dashcamEnabled
            )
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Song Plus Companion ativo"))
        audioManager.initAndApply()

        val audioFilter = android.content.IntentFilter().apply {
            addAction(android.media.audiofx.AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(android.media.audiofx.AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        runCatching { registerReceiver(audioSessionReceiver, audioFilter) }

        if (prefs.webServerEnabled) {
            webServer.start(prefs.webServerPort)
        }
        syncOverlays()
    }

    /**
     * Enables SongPlusAccessibilityService via local ADB without overwriting existing services
     * (such as SystemUI, Yoldas, DashArc, Sentry, or GPack), so pressing the Home button opens
     * Song Plus Companion cleanly on BYD DiLink 3.0.
     */
    suspend fun enableHomeAccessibilityViaAdb(): Pair<Boolean, String> {
        val current = adbClient.shell(
            "settings get secure enabled_accessibility_services",
            prefs.adbHost,
            prefs.adbPort
        )
        if (!current.isSuccess) {
            return false to "ADB desconectado (${current.error.ifBlank { current.output }})."
        }
        val merged = SongPlusAccessibilityService.appendServiceToEnabledList(current.output)
        val escaped = merged.replace("\"", "\\\"")
        val putServices = adbClient.shell(
            "settings put secure enabled_accessibility_services \"$escaped\"",
            prefs.adbHost,
            prefs.adbPort
        )
        val putEnabled = adbClient.shell(
            "settings put secure accessibility_enabled 1",
            prefs.adbHost,
            prefs.adbPort
        )
        return if (putServices.isSuccess && putEnabled.isSuccess) {
            prefs.homeButtonInterceptEnabled = true
            true to "Botão Casa (Home) ativado via Acessibilidade! Pressione a casinha para testar."
        } else {
            false to "Erro ao gravar acessibilidade: ${putServices.error.ifBlank { putEnabled.error }}"
        }
    }

    fun syncOverlays() {
        if (prefs.floatingQuickButtonEnabled) {
            overlayManager.showQuickButton {
                serviceScope.launch {
                    val preset = splitPresetRepo.loadAll().firstOrNull()
                    if (preset != null) splitManager.launchPreset(preset)
                }
            }
        } else {
            overlayManager.hideQuickButton()
        }

        if (prefs.floatingTelemetryEnabled) {
            overlayManager.showTelemetryMini(stateStore.current)
        } else {
            overlayManager.hideTelemetryMini()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_BOOT_AUTOMATION) {
            serviceScope.launch {
                // Give DiLink 3.0 head unit time to finish initializing ADB and services after ignition
                delay(8000)
                if (prefs.keepWifiOn) {
                    vehicleController.ensureWifiEnabled()
                }
                if (prefs.autoApplyOnBoot) {
                    val activeProfile = profileRepo.getActive(prefs)
                    vehicleController.applyDriverProfile(activeProfile)
                }
                if (prefs.hotDayStartEnabled) {
                    vehicleController.runHotDayStart(stateStore.current.outsideTempC)
                }
                if (prefs.autoLaunchSplitOnBoot) {
                    delay(1000)
                    val presetId = profileRepo.getActive(prefs).preferredSplitPresetId
                    val preset = splitPresetRepo.loadAll().firstOrNull { it.id == presetId }
                    if (preset != null) {
                        splitManager.launchPreset(preset)
                    } else {
                        splitManager.launchCustomSplit()
                    }
                }
                audioManager.applyAllFromPrefs()
                if (prefs.eqEnabled) {
                    audioManager.scanAndAttachActiveSessions(adbClient, prefs.adbHost, prefs.adbPort)
                }
                if (prefs.webServerEnabled) {
                    webServer.start(prefs.webServerPort)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { unregisterReceiver(audioSessionReceiver) }
        webServer.stop()
        overlayManager.releaseAll()
        audioManager.release()
        adbClient.close()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Song Plus Companion",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Mantém EQ, overlays, web app local e automações ativos no DiLink."
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Song Plus Companion")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
    }
}
