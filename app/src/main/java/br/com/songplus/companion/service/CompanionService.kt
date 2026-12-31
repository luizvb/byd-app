package br.com.songplus.companion.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import androidx.core.app.NotificationCompat
import br.com.songplus.companion.adb.AdbConnectionState
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.ai.GeminiLiveSessionManager
import br.com.songplus.companion.audio.BassBoostEqualizerManager
import br.com.songplus.companion.audio.MediaSessionHub
import br.com.songplus.companion.audio.SpeedCompensatedAudioController
import br.com.songplus.companion.mcp.SongPlusMcpTools
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.LiveTelemetryReading
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.AvmCameraBackend
import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.CarCloudSyncManager
import br.com.songplus.companion.connected.HomeAssistantDiscovery
import br.com.songplus.companion.connected.LanBackupManager
import br.com.songplus.companion.connected.MqttClientLite
import br.com.songplus.companion.connected.ProximityEvent
import br.com.songplus.companion.connected.ProximityManager
import br.com.songplus.companion.connected.TelegramNotifier
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.Battery12vTrendRepository
import br.com.songplus.companion.data.ChargeSessionTracker
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.MaintenanceRepository
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TpmsTrendRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.data.TripSessionTracker
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.BackupManager
import br.com.songplus.companion.extras.CarProjectionHelper
import br.com.songplus.companion.features.AcChargerLocator
import br.com.songplus.companion.features.BrazilTariffRepository
import br.com.songplus.companion.features.EvccSolarAdvisor
import br.com.songplus.companion.features.GarageReminderManager
import br.com.songplus.companion.features.HillStrategyAdvisor
import br.com.songplus.companion.features.OpenMeteoClient
import br.com.songplus.companion.features.OpenMeteoForecast
import br.com.songplus.companion.features.ParkingSpotManager
import br.com.songplus.companion.features.ValetModeController
import br.com.songplus.companion.features.WeatherSolarAutomation
import br.com.songplus.companion.launcher.HomeOperationResult
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.overlay.CustomNavBarOverlay
import br.com.songplus.companion.overlay.FloatingOverlayManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.tts.GeminiTtsClient
import br.com.songplus.companion.tts.VehicleTtsManager
import br.com.songplus.companion.ui.HmiNavigator
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient

/**
 * Foreground service hosting all v2.0 Song Plus DM-i Companion subsystems:
 * audio EQ/BassBoost, ADB vehicle controller, split-screen presets, overlays,
 * dashcam/sentry manager, embedded web dashboard, Telegram/MQTT helpers, proximity, and backup.
 */
class CompanionService : Service() {

    companion object {
        private const val TAG_BOOT = "SongPlusBoot"
        const val ACTION_START = "br.com.songplus.companion.action.START"
        const val ACTION_BOOT_AUTOMATION = "br.com.songplus.companion.action.BOOT_AUTOMATION"
        const val ACTION_WAKE_ENSURE = "br.com.songplus.companion.action.WAKE_ENSURE"
        const val EXTRA_OPEN_TRIP_SUMMARY = "extra_open_trip_summary"
        const val EXTRA_OPEN_CLIMATE = "extra_open_climate"
        const val EXTRA_OPEN_WIDGETS = "extra_open_widgets"
        const val EXTRA_OPEN_GEMINI_LIVE_BOOT = "extra_open_gemini_live_boot"
        private const val CHANNEL_ID = "song_plus_companion_channel"
        private const val TRIP_CHANNEL_ID = "song_plus_trip_summary_channel"
        private const val WAKE_LAUNCH_CHANNEL_ID = "song_plus_wake_launch_channel"
        private const val NOTIFICATION_ID = 1001
        private const val TRIP_NOTIFICATION_ID = 1002
        private const val WAKE_LAUNCH_NOTIFICATION_ID = 1003
        private const val BOOT_AUTOMATION_DEBOUNCE_MS = 15_000L
    }

    inner class LocalBinder : Binder() {
        fun getService(): CompanionService = this@CompanionService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var adbMonitorJob: Job? = null
    private var telemetryPollJob: Job? = null
    private var reverseGearWatchJob: Job? = null
    private var cloudSyncJob: Job? = null
    private var wakeLaunchJob: Job? = null
    private val adbCheckTrigger = Channel<Unit>(Channel.CONFLATED)
    private val telemetryTrigger = Channel<Unit>(Channel.CONFLATED)
    private val foregroundActivities = AtomicInteger(0)
    private val wakeLaunchMutex = Mutex()
    private var mqttJob: Job? = null

    @Volatile
    private var mqttClient: MqttClientLite? = null

    @Volatile
    private var lastObservedGear: String? = null

    @Volatile
    private var lastMqttPublishMs: Long = 0L

    @Volatile
    private var lastWeatherCheckMs: Long = 0L

    @Volatile
    private var lastTariffRefreshMs: Long = 0L

    @Volatile
    private var cachedForecast: OpenMeteoForecast? = null

    @Volatile
    private var powerShutdownFlushed: Boolean = false

    @Volatile
    private var autoConnectTriedWhileOpen = false

    @Volatile
    private var pendingBootCockpitOpen = false

    @Volatile
    private var lastWakeLaunchMs = 0L

    @Volatile
    private var lastBootAutomationMs = 0L

    @Volatile
    private var lastFullPollMs: Long = 0L

    @Volatile
    private var forceNextFullPoll: Boolean = false

    private val _pendingBootVoiceGreeting = kotlinx.coroutines.flow.MutableStateFlow(false)
    val pendingBootVoiceGreeting: kotlinx.coroutines.flow.StateFlow<Boolean> =
        _pendingBootVoiceGreeting

    fun consumePendingBootVoiceGreeting(): Boolean {
        val pending = _pendingBootVoiceGreeting.value
        if (pending) {
            _pendingBootVoiceGreeting.value = false
        }
        return pending
    }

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
    lateinit var navBarRepo: NavBarRepository
        private set
    lateinit var tripRepo: TripAndBatteryRepository
        private set
    lateinit var tripTracker: TripSessionTracker
        private set
    lateinit var chargeTracker: ChargeSessionTracker
        private set
    lateinit var battery12vRepo: Battery12vTrendRepository
        private set
    lateinit var tpmsTrendRepo: TpmsTrendRepository
        private set
    lateinit var maintenanceRepo: MaintenanceRepository
        private set
    lateinit var routeRepo: RouteRepository
        private set
    lateinit var routeTracker: LiveRouteTracker
        private set
    lateinit var autonomyRepo: AutonomyHistoryRepository
        private set
    lateinit var cloudSyncManager: CarCloudSyncManager
        private set
    lateinit var adbClient: LocalAdbClient
        private set
    lateinit var vehicleController: BydVehicleController
        private set
    lateinit var splitManager: FreeformSplitManager
        private set
    lateinit var audioManager: BassBoostEqualizerManager
        private set
    lateinit var mediaSessionHub: MediaSessionHub
        private set
    lateinit var svcController: SpeedCompensatedAudioController
        private set
    lateinit var ttsManager: VehicleTtsManager
        private set
    lateinit var mcpServer: VehicleMcpServer
        private set
    lateinit var geminiLiveManager: GeminiLiveSessionManager
        private set
    lateinit var externalAppNavigator: br.com.songplus.companion.extras.ExternalAppNavigator
        private set
    lateinit var dashcamManager: DashcamSentryManager
        private set
    lateinit var dashcamEngine: DashcamCaptureEngine
        private set
    lateinit var telegramNotifier: TelegramNotifier
        private set
    lateinit var webServer: WebDashboardServer
        private set
    lateinit var overlayManager: FloatingOverlayManager
        private set
    lateinit var customNavBarOverlay: CustomNavBarOverlay
        private set
    lateinit var proximityManager: ProximityManager
        private set
    lateinit var lanBackupManager: LanBackupManager
        private set
    lateinit var carProjectionHelper: CarProjectionHelper
        private set
    lateinit var backupManager: BackupManager
        private set
    lateinit var sharedHttpClient: OkHttpClient
        private set
    lateinit var garageReminderManager: GarageReminderManager
        private set
    lateinit var parkingSpotManager: ParkingSpotManager
        private set
    lateinit var openMeteoClient: OpenMeteoClient
        private set
    lateinit var weatherSolarAutomation: WeatherSolarAutomation
        private set
    lateinit var hillStrategyAdvisor: HillStrategyAdvisor
        private set
    lateinit var brazilTariffRepository: BrazilTariffRepository
        private set
    lateinit var acChargerLocator: AcChargerLocator
        private set
    lateinit var valetModeController: ValetModeController
        private set
    lateinit var evccSolarAdvisor: EvccSolarAdvisor
        private set

    private val audioSessionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val sessionId = intent?.getIntExtra(
                android.media.audiofx.AudioEffect.EXTRA_AUDIO_SESSION,
                -1
            ) ?: return
            if (sessionId <= 0) return
            val pkg = intent.getStringExtra(android.media.audiofx.AudioEffect.EXTRA_PACKAGE_NAME)
            when (intent.action) {
                android.media.audiofx.AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    audioManager.attachSession(sessionId, pkg)
                }
                android.media.audiofx.AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    audioManager.detachSession(sessionId)
                }
            }
        }
    }

    private val shutdownReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SHUTDOWN || action == "android.intent.action.QUICKBOOT_POWEROFF") {
                if (!powerShutdownFlushed) {
                    powerShutdownFlushed = true
                    runCatching { dashcamEngine.finalizeAndFlushQuickly() }
                }
            }
        }
    }

    private val screenWakeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val isWakeAction = action == Intent.ACTION_SCREEN_ON ||
                action == Intent.ACTION_USER_PRESENT ||
                action == "com.byd.action.ACC_ON" ||
                action == "com.byd.action.IGN_ON" ||
                action == "com.byd.accmode.ACC_MODE_CHANGED"
            if (!isWakeAction) return
            if (!OfficialHomeManager.canAutoOpenCockpitNow(prefs)) return
            wakeLaunchJob?.cancel()
            wakeLaunchJob = serviceScope.launch {
                // Allow DiLink 3.0 display & accessibility to finish waking from ACC standby (STR)
                delay(1_200L)
                if (!isAnyActivityInForeground()) {
                    launchCockpitFromBackground("wake:$action")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        prefs.syncEmbeddedGeminiKeyIfRotated()
        // Promote to foreground immediately so cold boot on DiLink 3.0 never hits Android's 5s FGS deadline.
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("Song Plus Companion ativo"))
        br.com.songplus.companion.extras.OtaUpdateChecker.cleanupAfterInstallIfUpdated(
            this,
            prefs,
            br.com.songplus.companion.BuildConfig.VERSION_CODE
        )
        stateStore = VehicleStateStore()
        widgetRepo = WidgetRepository(this)
        profileRepo = DriverProfileRepository(this)
        splitPresetRepo = SplitPresetRepository(this)
        dockRepo = DockRepository(this)
        navBarRepo = NavBarRepository(this)
        tripRepo = TripAndBatteryRepository(this, prefs)
        tripTracker = TripSessionTracker(tripRepo, stateStore, prefs)
        chargeTracker = ChargeSessionTracker(tripRepo, stateStore, prefs)
        battery12vRepo = Battery12vTrendRepository(filesDir)
        tpmsTrendRepo = TpmsTrendRepository(filesDir)
        maintenanceRepo = MaintenanceRepository(filesDir)
        routeRepo = RouteRepository(this)
        routeTracker = LiveRouteTracker(this, prefs, stateStore, routeRepo)
        autonomyRepo = AutonomyHistoryRepository(this)
        sharedHttpClient = OpenMeteoClient.defaultHttpClient()
        garageReminderManager = GarageReminderManager(prefs)
        parkingSpotManager = ParkingSpotManager(this, prefs)
        openMeteoClient = OpenMeteoClient(httpClient = sharedHttpClient)
        weatherSolarAutomation = WeatherSolarAutomation(prefs)
        hillStrategyAdvisor = HillStrategyAdvisor(prefs, openMeteoClient)
        brazilTariffRepository = BrazilTariffRepository(this, prefs, httpClient = sharedHttpClient)
        acChargerLocator = AcChargerLocator(this, prefs, httpClient = sharedHttpClient)
        valetModeController = ValetModeController(prefs)
        evccSolarAdvisor = EvccSolarAdvisor(prefs)
        adbClient = LocalAdbClient(this)
        vehicleController = BydVehicleController(adbClient, prefs, stateStore)
        vehicleController.writeLogger.attachPersistence(File(filesDir, "pending_write_logs.json"))
        vehicleController.writeLogger.installCrashHandler()
        splitManager = FreeformSplitManager(this, adbClient, prefs)
        audioManager = BassBoostEqualizerManager(prefs)
        mediaSessionHub = MediaSessionHub(this)
        svcController = SpeedCompensatedAudioController().also { it.enabled = prefs.svcEnabled }
        val ttsClient = GeminiTtsClient(
            cacheDir = File(cacheDir, "gemini_tts_cache"),
            transport = GeminiTtsClient.okHttpTransport(sharedHttpClient)
        )
        ttsManager = VehicleTtsManager(this, prefs, client = ttsClient)
        vehicleController.onActionFeedback = { action, report, snapshot ->
            if (!geminiLiveManager.isSessionActive()) {
                ttsManager.onActionExecuted(action, report, snapshot)
            }
        }
        vehicleController.onClimateFeedback = { cmd, report ->
            if (!geminiLiveManager.isSessionActive()) {
                ttsManager.onClimateExecuted(cmd, report)
            }
        }
        vehicleController.onCustomSpeech = { phrase ->
            if (!geminiLiveManager.isSessionActive()) {
                ttsManager.speakIfEnabled(phrase)
            }
        }
        if (prefs.sentryEnabled) {
            prefs.sentryEnabled = false
        }
        dashcamManager = DashcamSentryManager(this, prefs)
        telegramNotifier = TelegramNotifier(prefs)
        dashcamEngine = DashcamCaptureEngine(
            context = this,
            prefs = prefs,
            manager = dashcamManager,
            getCurrentSocPercent = { stateStore.current.socPercent },
            getCurrentGear = { stateStore.current.gear },
            getTelemetrySnapshot = { stateStore.current },
            onSentryAlert = { msg ->
                stateStore.update { it.copy(lastActionStatus = msg) }
                if (prefs.telegramAlertsEnabled) {
                    serviceScope.launch(Dispatchers.IO) {
                        telegramNotifier.sendMessage(msg)
                    }
                }
            }
        )
        serviceScope.launch {
            dashcamEngine.isRecording.collectLatest { recording ->
                stateStore.update {
                    if (it.dashcamRecording == recording && !it.sentryArmed) it
                    else it.copy(dashcamRecording = recording, sentryArmed = false)
                }
            }
        }
        overlayManager = FloatingOverlayManager(this)
        customNavBarOverlay = CustomNavBarOverlay(this, prefs, navBarRepo)
        splitManager.onSessionChanged = { session ->
            mainHandler.post {
                syncSplitAppOverlay(session)
                syncSplitResizeOverlay(session)
                customNavBarOverlay.updateActiveIndicators(
                    isHomeForeground = SongPlusAccessibilityService.currentForegroundPackage == packageName,
                    isSplitActive = session != null
                )
            }
        }
        SongPlusAccessibilityService.onConnectionChanged = {
            mainHandler.post { syncCustomNavBar(applySystemHide = prefs.customNavBarEnabled) }
        }
        SongPlusAccessibilityService.onForegroundPackageChanged = { pkg ->
            mainHandler.post {
                customNavBarOverlay.updateActiveIndicators(
                    isHomeForeground = pkg == packageName,
                    isSplitActive = splitManager.activeSession != null
                )
            }
            if (pkg == packageName) {
                pendingBootCockpitOpen = false
            } else if (pendingBootCockpitOpen &&
                pkg in SongPlusAccessibilityService.STOCK_HOME_PACKAGES &&
                !isAnyActivityInForeground()
            ) {
                serviceScope.launch {
                    launchCockpitFromBackground("home_appeared_boot")
                }
            }
            if (splitManager.hasActiveOrSuspendedSplit) {
                serviceScope.launch(Dispatchers.IO) {
                    splitManager.onForegroundPackageChanged(pkg)
                }
            }
        }
        proximityManager = ProximityManager(prefs)
        lanBackupManager = LanBackupManager(prefs)
        carProjectionHelper = CarProjectionHelper(this)
        backupManager = BackupManager(
            this,
            prefs,
            widgetRepo,
            profileRepo,
            splitPresetRepo,
            dockRepo,
            tripRepo,
            navBarRepo
        )
        cloudSyncManager = CarCloudSyncManager(
            prefs = prefs,
            stateStore = stateStore,
            dashcamManager = dashcamManager,
            dashcamEngine = dashcamEngine,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            autonomyRepo = autonomyRepo,
            commandStateFile = File(filesDir, "cloud_cmd_state.json")
        )
        mcpServer = VehicleMcpServer(
            applyOnlyInParkProvider = { true },
            requireConfirmationProvider = { prefs.mcpRequireSensitiveConfirmation },
            isVehicleInParkProvider = { vehicleController.isLikelyInPark() }
        )
        externalAppNavigator = br.com.songplus.companion.extras.ExternalAppNavigator(
            context = this,
            adb = adbClient,
            prefs = prefs,
            splitManager = splitManager,
            overlayManager = overlayManager,
            httpClient = sharedHttpClient
        )
        SongPlusMcpTools.registerAll(
            server = mcpServer,
            stateStore = stateStore,
            vehicleController = vehicleController,
            autonomyRepo = autonomyRepo,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            dashcamManager = dashcamManager,
            dashcamEngine = dashcamEngine,
            audioManager = audioManager,
            splitManager = splitManager,
            splitPresetRepo = splitPresetRepo,
            onCameraControl = { mode, enabled -> handleRemoteCameraControl(mode, enabled) },
            onSaveCameraEvent = {
                val saved = dashcamEngine.saveManualEventClip()
                if (saved != null) "Evento protegido: ${saved.name}" else "Nenhum clipe ativo para proteger."
            },
            onRefreshTelemetry = { refreshLiveTelemetryNow(priority = true) },
            onNavigateWaze = { query, lat, lon, navigate ->
                val res = externalAppNavigator.navigateWaze(
                    query = query,
                    latitude = lat,
                    longitude = lon,
                    navigate = navigate
                )
                val payload = org.json.JSONObject()
                    .put("packageName", res.packageName)
                    .put("launchMode", res.launchMode)
                if (res.success) {
                    br.com.songplus.companion.mcp.McpToolResult.ok(res.message, payload)
                } else {
                    br.com.songplus.companion.mcp.McpToolResult.error(res.message, res.errorCode ?: "WAZE_FAILED", payload)
                }
            },
            onSearchYouTubeMusic = { query, app, autoplay ->
                val res = externalAppNavigator.searchYouTubeMusic(
                    query = query,
                    appPreference = app,
                    autoplay = autoplay,
                    preferOverlay = true
                )
                val payload = org.json.JSONObject()
                    .put("packageName", res.packageName)
                    .put("launchMode", res.launchMode)
                    .apply {
                        res.videoId?.let { put("videoId", it) }
                        res.title?.let { put("title", it) }
                    }
                if (res.success) {
                    br.com.songplus.companion.mcp.McpToolResult.ok(res.message, payload)
                } else {
                    br.com.songplus.companion.mcp.McpToolResult.error(res.message, res.errorCode ?: "YOUTUBE_FAILED", payload)
                }
            },
            diagnosticsProvider = { buildMcpDiagnosticsJson() },
            onApplyProfile = { name -> applyMcpDriverProfile(name) }
        )
        geminiLiveManager = GeminiLiveSessionManager(
            context = this,
            prefs = prefs,
            mcpServer = mcpServer,
            vehicleStateFlow = stateStore.state,
            routeInfoProvider = { WazeRouteMonitor.getEffectiveRoute() },
            onRefreshTelemetry = { refreshLiveTelemetryNow(priority = true) },
            onMicSessionChanged = { active ->
                if (active) dashcamEngine.pauseMicForVoice() else dashcamEngine.resumeMicAfterVoice()
            },
            useVoiceCommunicationProvider = { prefs.useVoiceCommAudio }
        )
        webServer = WebDashboardServer(
            stateStore = stateStore,
            dashcamManager = dashcamManager,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            autonomyRepo = autonomyRepo,
            dashcamEngine = dashcamEngine,
            apiTokenProvider = { prefs.webAuthToken.ifBlank { prefs.remoteApiToken } },
            vehicleNameProvider = { prefs.vehicleDisplayName },
            onCameraControl = { mode, enabled -> handleRemoteCameraControl(mode, enabled) },
            onSaveCameraEvent = {
                val saved = dashcamEngine.saveManualEventClip()
                if (saved != null) "Evento protegido: ${saved.name}" else "Nenhum clipe ativo para proteger."
            },
            mcpEnabledProvider = { prefs.mcpHttpEnabled },
            mcpHandler = { body -> mcpServer.handleJsonRpc(body, source = "http_mcp") },
            onAction = { cmdKey -> executeRemoteCommandKey(cmdKey) },
            latestJpegProvider = { dashcamEngine.getLatestJpegWithSeq() },
            allowedOriginsProvider = { prefs.parsedWebAllowedOrigins() },
            prefs = prefs,
            onGeminiKeyChanged = {
                val statusMsg = if (prefs.geminiApiKey.isNotBlank()) {
                    "Chave API Gemini atualizada via LAN (${prefs.geminiApiKeyMasked()})."
                } else {
                    "Chave API Gemini removida via LAN."
                }
                stateStore.update { it.copy(lastActionStatus = statusMsg) }
            }
        )

        // Restore initial state from prefs synchronously; load last real autonomy snapshot off the main thread
        stateStore.update {
            it.copy(
                driveMode = prefs.driveMode,
                highRegen = prefs.highRegenEnabled,
                evHevMode = prefs.evHevMode,
                steeringFeel = prefs.steeringFeel,
                brakeFeel = prefs.brakeFeel,
                laneAssistMode = prefs.laneAssistMode,
                laneAssistFeel = prefs.laneAssistFeel,
                socTargetPercent = prefs.socTargetPercent,
                sentryArmed = false,
                dashcamRecording = false,
                telemetryLive = false
            )
        }
        serviceScope.launch {
            val lastSample = withContext(Dispatchers.IO) {
                autonomyRepo.loadSamples(limit = 1).lastOrNull()
            }
            if (lastSample != null && !stateStore.current.telemetryLive) {
                stateStore.update { s ->
                    if (s.telemetryLive) s else s.copy(
                        socPercent = lastSample.socPercent,
                        socExactPercent = lastSample.socExactPercent,
                        evRangeKm = lastSample.evRangeKm,
                        fuelRangeKm = lastSample.fuelRangeKm,
                        fuelPercent = lastSample.fuelPercent,
                        totalRangeKm = lastSample.totalRangeKm,
                        battery12vVolts = lastSample.battery12vVolts.takeIf { v -> v > 0f } ?: s.battery12vVolts,
                        outsideTempC = lastSample.outsideTempC,
                        avgFuel50KmLPer100Km = lastSample.avg50KmPerL.takeIf { kmL -> kmL > 0.1f }?.let { kmL -> 100f / kmL } ?: s.avgFuel50KmLPer100Km,
                        consumptionKwhPer100 = lastSample.consumptionKwhPer100.takeIf { k -> k > 0.1f } ?: s.consumptionKwhPer100
                    )
                }
            }
            withContext(Dispatchers.IO) {
                autonomyRepo.recordIfChanged(stateStore.current)
            }
        }

        audioManager.setHostPackageName(packageName)
        audioManager.initAndApply()
        mediaSessionHub.start()

        val audioFilter = android.content.IntentFilter().apply {
            addAction(android.media.audiofx.AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(android.media.audiofx.AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        runCatching { registerReceiver(audioSessionReceiver, audioFilter) }

        val shutdownFilter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
        }
        runCatching { registerReceiver(shutdownReceiver, shutdownFilter) }

        val wakeFilter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction("com.byd.action.ACC_ON")
            addAction("com.byd.action.IGN_ON")
            addAction("com.byd.accmode.ACC_MODE_CHANGED")
        }
        runCatching { registerReceiver(screenWakeReceiver, wakeFilter) }

        if (prefs.webServerEnabled) {
            ensureWebAuthTokenPersisted()
            webServer.start(prefs.webServerPort)
        }
        syncOverlays()
        syncCustomNavBar(applySystemHide = false)
        observeTripEvents()
        observeStateForNavBar()
        startAdbMonitor()
        startTelemetryPolling()
        startReverseGearWatcher()
        startCloudSyncLoop()
        startMqttLoop()

        if (prefs.routeTrackingEnabled && routeTracker.hasLocationPermission()) {
            routeTracker.startTracking()
        }
        if (prefs.dashcamEnabled && dashcamEngine.hasCameraPermission()) {
            dashcamEngine.syncFromPrefs()
        }
    }

    fun onActivityForeground() {
        foregroundActivities.incrementAndGet()
        pendingBootCockpitOpen = false
        cancelWakeLaunchNotification()
        overlayManager.hideTripSummaryOverlay()
        requestTelemetryRefreshIfStale(maxAgeMs = 2_000L)
    }

    fun onActivityBackground() {
        foregroundActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
    }

    fun isAnyActivityInForeground(): Boolean = foregroundActivities.get() > 0

    fun requestTelemetryRefreshNow() {
        forceNextFullPoll = true
        telemetryTrigger.trySend(Unit)
    }

    fun requestTelemetryRefreshIfStale(maxAgeMs: Long = 2_000L) {
        if (!adbClient.isConnected()) return
        val age = System.currentTimeMillis() - lastFullPollMs
        if (lastFullPollMs == 0L || age >= maxAgeMs || !stateStore.current.telemetryLive) {
            requestTelemetryRefreshNow()
        }
    }

    suspend fun refreshLiveTelemetryNow(priority: Boolean = true): LiveTelemetryReading {
        val prevGear = lastObservedGear ?: stateStore.current.gear.takeIf { it.isNotBlank() }
        val reading = vehicleController.refreshLiveTelemetry(priority = priority)
        postProcessTelemetryReading(reading, prevGear, isFullPoll = true, isWakeReading = lastFullPollMs == 0L)
        return reading
    }

    suspend fun refreshClimateQuickNow(priority: Boolean = true): LiveTelemetryReading {
        return vehicleController.refreshClimateQuick(priority = priority)
    }

    private suspend fun postProcessTelemetryReading(
        reading: LiveTelemetryReading,
        prevGear: String?,
        isFullPoll: Boolean,
        isWakeReading: Boolean
    ) {
        val now = System.currentTimeMillis()
        val hasCoreData = reading.socPercent != null || reading.evRangeKm != null ||
            reading.fuelRangeKm != null || reading.gear != null ||
            reading.outsideTempC != null || reading.battery12vVolts != null
        stateStore.update { s ->
            s.copy(
                hasRealData = hasCoreData || s.hasRealData,
                lastTelemetrySyncMs = if (hasCoreData) now else s.lastTelemetrySyncMs,
                odometerKm = reading.odometerKm ?: s.odometerKm,
                sohRealPercent = reading.batterySohPercent?.toFloat() ?: s.sohRealPercent,
                batteryTempAvgC = reading.batteryTempAvgC?.toFloat() ?: s.batteryTempAvgC,
                chargingRestMinutes = reading.chargingRestMinutes ?: s.chargingRestMinutes,
                pm25In = reading.pm25InsideUgM3 ?: s.pm25In,
                pm25Out = reading.pm25OutsideUgM3 ?: s.pm25Out,
                epbState = reading.epbState ?: s.epbState,
                powerLevel = reading.bodyworkPowerLevel ?: s.powerLevel
            )
        }
        tripTracker.onLiveTelemetry(reading)
        chargeTracker.onLiveTelemetry(
            reading = reading,
            nowMs = now,
            chargingPowerKw = reading.chargingPowerKw,
            chargingRestMinutes = reading.chargingRestMinutes
        )
        val snap = stateStore.current
        if (reading.battery12vVolts != null) {
            withContext(Dispatchers.IO) {
                battery12vRepo.recordSample(
                    volts = reading.battery12vVolts,
                    gear = reading.gear ?: snap.gear,
                    isCharging = reading.isCharging ?: snap.isCharging,
                    powerKw = reading.powerKw ?: snap.powerKw,
                    outsideTempC = reading.outsideTempC ?: snap.outsideTempC,
                    isWakeReading = isWakeReading,
                    nowMs = now
                )
            }
        }
        val tpmsPsi = reading.tpmsPsi
        if (tpmsPsi != null && tpmsPsi.size >= 4) {
            withContext(Dispatchers.IO) {
                tpmsTrendRepo.recordSample(
                    tpmsPsi = tpmsPsi,
                    outsideTempC = reading.outsideTempC ?: snap.outsideTempC,
                    nowMs = now
                )
            }
        }
        val musicVol = runCatching {
            getSystemService(android.media.AudioManager::class.java)
                ?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
        }.getOrNull()
        svcController.enabled = prefs.svcEnabled
        audioManager.setSpeedCompensationDb(
            svcController.onSpeedSample(snap.speedKmh, snap.gear, musicVol)
        )
        if (reading.bodyworkPowerLevel == 0 && !powerShutdownFlushed) {
            powerShutdownFlushed = true
            runCatching { dashcamEngine.finalizeAndFlushQuickly() }
        } else if (reading.bodyworkPowerLevel != null && reading.bodyworkPowerLevel > 0) {
            powerShutdownFlushed = false
        }
        if (isFullPoll) {
            withContext(Dispatchers.IO) { autonomyRepo.recordIfChanged(snap) }
            lastFullPollMs = now
            forceNextFullPoll = false
        }
        val gear = reading.gear
        if (gear != null) {
            dashcamEngine.onGearChanged(gear)
            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
            if (prevGear == "D" && gear == "P") {
                onGearTransitionDriveToPark(snap)
            } else if (prevGear == "P" && gear == "D") {
                onGearTransitionParkToDrive(snap)
            }
            lastObservedGear = gear
        }
        if (snap.evHevMode.equals("HEV", ignoreCase = true) && snap.instantFuelLPer100Km > 0.2f) {
            withContext(Dispatchers.IO) { brazilTariffRepository.markIceRun(now) }
        }
        if (isFullPoll) {
            runBrAutomationsTick(snap, now)
            publishMqttStateThrottled(now)
        }
    }

    private fun onGearTransitionDriveToPark(snap: br.com.songplus.companion.data.VehicleSnapshot) {
        serviceScope.launch(Dispatchers.IO) {
            val loc = currentLatLon()
            val photo = if (prefs.parkingSpotPhotoEnabled) {
                dashcamEngine.getLatestJpegWithSeq()?.second
            } else {
                null
            }
            val spot = parkingSpotManager.recordOnPark(
                latitude = loc?.first,
                longitude = loc?.second,
                accuracyM = routeTracker.latestPoint.value?.accuracyM,
                snapshotJpeg = photo,
                socPercent = snap.socPercent,
                evRangeKm = snap.evRangeKm
            )
            val ssid = readCurrentWifiSsid()
            val garageAlert = garageReminderManager.evaluateParked(snap, ssid)
            if (garageAlert != null) {
                stateStore.update { it.copy(lastActionStatus = garageAlert.titlePt) }
                if (prefs.telegramAlertsEnabled) {
                    telegramNotifier.sendMessage(garageAlert.formatTelegramText())
                }
            } else if (prefs.telegramAlertsEnabled && prefs.parkingSpotPhotoEnabled && spot.latitude != null) {
                telegramNotifier.sendMessage(spot.formatTelegramText())
            }
        }
    }

    private fun onGearTransitionParkToDrive(snap: br.com.songplus.companion.data.VehicleSnapshot) {
        serviceScope.launch(Dispatchers.IO) {
            val alert = garageReminderManager.evaluateDepartureChecklist(snap)
            if (alert != null) {
                stateStore.update { it.copy(lastActionStatus = alert.titlePt) }
                if (prefs.telegramAlertsEnabled) {
                    telegramNotifier.sendMessage(alert.formatTelegramText())
                }
            }
        }
    }

    private suspend fun runBrAutomationsTick(snap: br.com.songplus.companion.data.VehicleSnapshot, nowMs: Long) {
        val loc = currentLatLon()
        val valetAlert = valetModeController.evaluateTelemetry(snap, loc?.first, loc?.second)
        if (valetAlert != null) {
            stateStore.update { it.copy(lastActionStatus = valetAlert.messagePt) }
            if (prefs.telegramAlertsEnabled) {
                withContext(Dispatchers.IO) { telegramNotifier.sendMessage("🚨 ${valetAlert.messagePt}") }
            }
        }

        if (snap.gear == "P") {
            val ssid = readCurrentWifiSsid()
            val garageAlert = garageReminderManager.evaluateParked(snap, ssid)
            if (garageAlert != null) {
                stateStore.update { it.copy(lastActionStatus = garageAlert.titlePt) }
                if (prefs.telegramAlertsEnabled) {
                    withContext(Dispatchers.IO) { telegramNotifier.sendMessage(garageAlert.formatTelegramText()) }
                }
            }
        }

        if (prefs.hillStrategyEnabled) {
            val hillRec = hillStrategyAdvisor.evaluateWithLiveSlope(snap)
            if (hillRec != null && hillRec.hasActionableAdvice) {
                stateStore.update { it.copy(lastActionStatus = hillRec.headlinePt) }
            }
        }

        val solarTip = evccSolarAdvisor.evaluate(snap)
        if (solarTip != null && solarTip.shouldPlugNow) {
            stateStore.update { it.copy(lastActionStatus = solarTip.headlinePt) }
        }

        if (prefs.weatherAutomationEnabled && loc != null && nowMs - lastWeatherCheckMs >= 10L * 60_000L) {
            lastWeatherCheckMs = nowMs
            val forecastRes = withContext(Dispatchers.IO) {
                openMeteoClient.fetchForecast(loc.first, loc.second)
            }
            val forecast = forecastRes.getOrNull() ?: cachedForecast
            if (forecast != null) {
                cachedForecast = forecast
                val plan = weatherSolarAutomation.evaluate(snap, forecast)
                if (!plan.isEmpty) {
                    plan.vehicleActions.forEach { action ->
                        if (!valetModeController.isActionBlocked(action)) {
                            vehicleController.executeAction(action, emitFeedback = false, isRemote = false)
                        }
                    }
                    plan.climateCommands.forEach { cmd ->
                        vehicleController.executeClimateCommand(cmd, emitFeedback = false)
                    }
                    val note = plan.safetyWarningPt ?: plan.reasonSummaryPt
                    if (note.isNotBlank()) {
                        stateStore.update { it.copy(lastActionStatus = note) }
                    }
                    if (plan.notifyTelegram && prefs.telegramAlertsEnabled && note.isNotBlank()) {
                        withContext(Dispatchers.IO) { telegramNotifier.sendMessage(note) }
                    }
                }
            }
        }

        if (nowMs - lastTariffRefreshMs >= 24L * 3_600_000L) {
            lastTariffRefreshMs = nowMs
            serviceScope.launch(Dispatchers.IO) {
                brazilTariffRepository.refreshAneelBandeira()
                brazilTariffRepository.fetchHolidays()
            }
        }
    }

    private fun observeTripEvents() {
        serviceScope.launch {
            tripTracker.tripStartedEvents.collect {
                updateForegroundNotification("Viagem em andamento · Modo D")
            }
        }
        serviceScope.launch {
            tripTracker.tripCompletedEvents.collect { record ->
                updateForegroundNotification("Song Plus Companion ativo")
                if (prefs.showTripSummaryOnPark && !isAnyActivityInForeground()) {
                    val shownOverlay = overlayManager.showTripSummaryOverlay(
                        record = record,
                        prefs = prefs,
                        onOpenApp = {
                            tripTracker.setPendingSummary(record)
                            val openIntent = Intent(this@CompanionService, LauncherActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                putExtra(EXTRA_OPEN_TRIP_SUMMARY, true)
                            }
                            runCatching { startActivity(openIntent) }
                        },
                        onDismiss = {
                            tripTracker.consumePendingSummary()
                        }
                    )
                    postTripCompletedNotification(record, shownOverlay)
                }
            }
        }
    }

    private fun startTelemetryPolling() {
        telemetryPollJob?.cancel()
        telemetryPollJob = serviceScope.launch {
            var lastGear: String? = null
            while (isActive) {
                if (adbClient.isConnected()) {
                    // Yield immediately while the driver is tapping cockpit / A/C buttons
                    if (adbClient.isUserActivityRecent() && !forceNextFullPoll) {
                        withTimeoutOrNull(400L) { telemetryTrigger.receive() }
                        continue
                    }
                    val now = System.currentTimeMillis()
                    val fg = isAnyActivityInForeground()
                    val routeActive = routeTracker.isRecording.value
                    val fullPollIntervalMs = when {
                        routeActive && fg -> 3_000L
                        routeActive || fg -> 5_000L
                        else -> 10_000L
                    }
                    val forced = forceNextFullPoll
                    val shouldFullPoll = forced ||
                        lastFullPollMs == 0L ||
                        (now - lastFullPollMs >= fullPollIntervalMs)

                    if (shouldFullPoll) {
                        forceNextFullPoll = false
                        val isWake = lastFullPollMs == 0L
                        val reading = vehicleController.refreshLiveTelemetry(priority = forced)
                        postProcessTelemetryReading(reading, lastGear ?: lastObservedGear, isFullPoll = true, isWakeReading = isWake)
                        lastGear = reading.gear ?: lastGear
                    } else if (fg) {
                        // Fast 1-batch autonomy & gear refresh between full polls while UI is visible
                        val quick = vehicleController.refreshAutonomyQuick(priority = false)
                        postProcessTelemetryReading(quick, lastGear ?: lastObservedGear, isFullPoll = false, isWakeReading = false)
                        val gear = quick.gear
                        if (gear != null && lastGear != null && gear != lastGear) {
                            forceNextFullPoll = true
                            lastGear = gear
                            continue
                        }
                        if (gear != null) lastGear = gear
                    } else {
                        val gear = vehicleController.autoservice.readGearQuick()
                        if (gear != null) {
                            val prev = lastGear ?: lastObservedGear
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
                            stateStore.update { if (it.gear != gear) it.copy(gear = gear) else it }
                            if (prev == "D" && gear == "P") {
                                onGearTransitionDriveToPark(stateStore.current)
                            } else if (prev == "P" && gear == "D") {
                                onGearTransitionParkToDrive(stateStore.current)
                            }
                            lastObservedGear = gear
                            if (gear == "P" && tripTracker.activeTrip.value != null) {
                                // Grab fresh end autonomy/SoC/fuel in 1 fast roundtrip before closing the trip
                                val quickEnd = runCatching { vehicleController.refreshAutonomyQuick(priority = true) }.getOrNull()
                                val closeReading = if (quickEnd?.gear != null) quickEnd else LiveTelemetryReading(gear = "P")
                                tripTracker.onLiveTelemetry(closeReading)
                                lastGear = closeReading.gear ?: gear
                                forceNextFullPoll = true
                                continue
                            }
                            if (gear == "D" && tripTracker.activeTrip.value == null && prefs.autoTripTrackingEnabled) {
                                forceNextFullPoll = true
                                lastGear = gear
                                continue
                            }
                            if (lastGear != null && gear != lastGear) {
                                forceNextFullPoll = true
                                lastGear = gear
                                continue
                            }
                            lastGear = gear
                        }
                    }

                    val sleepMs = when {
                        fg || routeActive || prefs.dashcamEnabled -> 2_500L
                        else -> 4_000L
                    }
                    withTimeoutOrNull(sleepMs) { telemetryTrigger.receive() }
                } else {
                    withTimeoutOrNull(3_000L) { telemetryTrigger.receive() }
                }
            }
        }
    }

    /**
     * Lightweight reverse-camera watcher aligned with the telemetry scheduler so shifting into `R`
     * exits split cleanly without aggressively contending for `shellMutex` with full polls.
     */
    private fun startReverseGearWatcher() {
        reverseGearWatchJob?.cancel()
        reverseGearWatchJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                if (prefs.splitAutoFullscreenOnReverse && splitManager.hasActiveOrSuspendedSplit) {
                    val fgPkg = SongPlusAccessibilityService.currentForegroundPackage
                    val recentFullPoll = System.currentTimeMillis() - lastFullPollMs in 0L..450L
                    if (adbClient.isConnected() && !adbClient.isUserActivityRecent() && !recentFullPoll) {
                        val gear = runCatching { vehicleController.autoservice.readGearQuick() }.getOrNull()
                        if (gear != null) {
                            val prev = lastObservedGear
                            stateStore.update { if (it.gear != gear) it.copy(gear = gear) else it }
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, fgPkg)
                            if (prev == "D" && gear == "P") onGearTransitionDriveToPark(stateStore.current)
                            else if (prev == "P" && gear == "D") onGearTransitionParkToDrive(stateStore.current)
                            lastObservedGear = gear
                        } else {
                            splitManager.checkPendingReverseRestore(fgPkg)
                        }
                    } else {
                        splitManager.checkPendingReverseRestore(fgPkg)
                    }
                    delay(550L)
                } else {
                    delay(1_500L)
                }
            }
        }
    }

    /**
     * BYD AVM (360°) cameras need privileged `BYDAUTO_PANORAMA_*` permissions that can only be granted
     * from the shell. Runs once per ADB connection, then syncs the Dashcam engine if enabled.
     */
    private fun grantCameraPermissionsViaAdb() {
        serviceScope.launch(Dispatchers.IO) {
            var granted = 0
            AvmCameraBackend.grantCommands(packageName).forEach { cmd ->
                val r = runCatching { adbClient.shell(cmd) }.getOrNull()
                if (r != null) granted++
            }
            if (granted > 0 && prefs.dashcamEnabled) {
                withContext(Dispatchers.Main) {
                    if (dashcamEngine.hasCameraPermission()) dashcamEngine.syncFromPrefs()
                }
            }
        }
    }

    private fun startAdbMonitor() {
        adbMonitorJob?.cancel()
        serviceScope.launch {
            var wasConnected = false
            adbClient.connectionState.collectLatest { state ->
                val isConnected = state is AdbConnectionState.Connected
                if (isConnected && !wasConnected) {
                    splitManager.resetGlobalSettingsCache()
                    serviceScope.launch { vehicleController.writeLogger.flushPending() }
                    // Immediately fetch live autonomy & button states upon ADB connection
                    requestTelemetryRefreshNow()
                    grantCameraPermissionsViaAdb()
                    ensureStandbyResilienceViaAdb()
                    if (prefs.customNavBarEnabled && prefs.hideSystemNavBarViaAdb) {
                        serviceScope.launch {
                            SystemNavBarController.applyHideSystemNavBar(adbClient, prefs)
                        }
                    }
                    if (pendingBootCockpitOpen && !prefs.autoLaunchSplitOnBoot && !isAnyActivityInForeground()) {
                        serviceScope.launch {
                            delay(400L)
                            if (pendingBootCockpitOpen && !isAnyActivityInForeground()) {
                                val sinceLast = System.currentTimeMillis() - lastWakeLaunchMs
                                if (sinceLast in 0 until 2_000L) {
                                    delay(2_100L - sinceLast)
                                }
                                if (pendingBootCockpitOpen && !isAnyActivityInForeground()) {
                                    launchCockpitFromBackground("adb_boot_connect")
                                }
                            }
                        }
                    }
                }
                wasConnected = isConnected
                if (state is AdbConnectionState.Error) {
                    vehicleController.writeLogger.recordError(
                        actionLabel = "ADB_CONNECTION",
                        mode = "adb_error",
                        message = state.message,
                        rawStderr = "${state.host}:${state.port} ${state.message}",
                        throttleKey = "adb_err_${state.message.take(40)}",
                        throttleMs = 60_000L
                    )
                }
                if (!isConnected && state !is AdbConnectionState.Connecting) {
                    if (stateStore.current.telemetryLive) {
                        stateStore.update { it.copy(telemetryLive = false) }
                    }
                }
            }
        }
        adbMonitorJob = serviceScope.launch {
            var wasPortOpen = false
            while (isActive) {
                val host = prefs.adbHost
                val port = prefs.adbPort
                if (adbClient.isConnected()) {
                    val ok = adbClient.checkHealth(host, port)
                    wasPortOpen = ok || adbClient.isPortReachable(host, port)
                    if (!ok) {
                        autoConnectTriedWhileOpen = false
                    }
                } else {
                    val portOpen = adbClient.isPortReachable(host, port)
                    if (portOpen && (!wasPortOpen || !autoConnectTriedWhileOpen)) {
                        autoConnectTriedWhileOpen = true
                        adbClient.connect(host, port)
                    } else if (!portOpen) {
                        autoConnectTriedWhileOpen = false
                        adbClient.markDisconnected(host, port, "ADB desativado")
                    }
                    wasPortOpen = portOpen
                }
                val intervalMs = if (adbClient.isConnected()) 6_000L else 2_500L
                withTimeoutOrNull(intervalMs) {
                    adbCheckTrigger.receive()
                }
            }
        }
    }

    fun requestAdbCheck() {
        autoConnectTriedWhileOpen = false
        adbCheckTrigger.trySend(Unit)
    }

    suspend fun requestAdbConnectNow(): Result<Unit> {
        autoConnectTriedWhileOpen = true
        return adbClient.connect(prefs.adbHost, prefs.adbPort)
    }

    /**
     * Enables SongPlusAccessibilityService via local ADB without overwriting existing services.
     * Delegates to [OfficialHomeManager.enableHomeAccessibilityViaAdb].
     */
    suspend fun enableHomeAccessibilityViaAdb(enableHomeIntercept: Boolean = true): Pair<Boolean, String> {
        val result = OfficialHomeManager.enableHomeAccessibilityViaAdb(
            context = this,
            adb = adbClient,
            prefs = prefs,
            enableHomeIntercept = enableHomeIntercept
        )
        return result.success to result.summary
    }

    suspend fun setAsOfficialHomeViaAdb(): HomeOperationResult =
        OfficialHomeManager.setAsOfficialHomeViaAdb(this, adbClient, prefs)

    suspend fun restoreStockBydHomeViaAdb(): HomeOperationResult =
        OfficialHomeManager.restoreStockBydHomeViaAdb(this, adbClient, prefs)

    private fun observeStateForNavBar() {
        serviceScope.launch {
            stateStore.state.collectLatest { snapshot ->
                customNavBarOverlay.updateVehicleSnapshot(snapshot)
            }
        }
    }

    fun syncCustomNavBar(applySystemHide: Boolean = true) {
        if (prefs.customNavBarEnabled) {
            customNavBarOverlay.updateVehicleSnapshot(stateStore.current)
            customNavBarOverlay.updateActiveIndicators(
                isHomeForeground = SongPlusAccessibilityService.currentForegroundPackage == packageName,
                isSplitActive = splitManager.activeSession != null
            )
            customNavBarOverlay.showOrUpdate(buildNavBarCallbacks())
            if (applySystemHide && prefs.hideSystemNavBarViaAdb && adbClient.isConnected()) {
                serviceScope.launch {
                    SystemNavBarController.applyHideSystemNavBar(adbClient, prefs)
                }
            }
        } else {
            customNavBarOverlay.hide()
            if (applySystemHide && adbClient.isConnected()) {
                serviceScope.launch {
                    SystemNavBarController.restoreSystemNavBar(adbClient, prefs)
                }
            }
        }
    }

    suspend fun setCustomNavBarEnabled(enabled: Boolean): Pair<Boolean, String> {
        prefs.customNavBarEnabled = enabled
        if (enabled) {
            // If Accessibility isn't running yet and ADB is connected, auto-enable it for TYPE_ACCESSIBILITY_OVERLAY
            // without altering the user's Home / auto-open preferences.
            if (!SongPlusAccessibilityService.isServiceRunning() && adbClient.isConnected()) {
                enableHomeAccessibilityViaAdb(enableHomeIntercept = false)
            }
            val shown = customNavBarOverlay.showOrUpdate(buildNavBarCallbacks())
            customNavBarOverlay.updateVehicleSnapshot(stateStore.current)
            customNavBarOverlay.updateActiveIndicators(
                isHomeForeground = SongPlusAccessibilityService.currentForegroundPackage == packageName,
                isSplitActive = splitManager.activeSession != null
            )
            val hideMsg = if (prefs.hideSystemNavBarViaAdb && adbClient.isConnected()) {
                SystemNavBarController.applyHideSystemNavBar(adbClient, prefs).second
            } else if (prefs.hideSystemNavBarViaAdb) {
                "Conecte o ADB para ocultar a barra original automaticamente."
            } else {
                ""
            }
            return if (shown) {
                true to listOf("Barra inferior Song Plus ATIVA.", hideMsg).filter { it.isNotBlank() }.joinToString(" ")
            } else {
                false to "Ative Acessibilidade ou 'Sobrepor a outros apps' para exibir a barra inferior."
            }
        } else {
            customNavBarOverlay.hide()
            val restoreMsg = if (adbClient.isConnected()) {
                SystemNavBarController.restoreSystemNavBar(adbClient, prefs).second
            } else {
                "Barra personalizada desativada."
            }
            return true to restoreMsg
        }
    }

    suspend fun restoreAndroidNavBarViaAdb(): Pair<Boolean, String> {
        prefs.customNavBarEnabled = false
        customNavBarOverlay.hide()
        return SystemNavBarController.restoreSystemNavBar(adbClient, prefs)
    }

    private fun buildNavBarCallbacks(): CustomNavBarOverlay.Callbacks = object : CustomNavBarOverlay.Callbacks {
        override fun onBack() {
            serviceScope.launch { SystemNavBarController.performBack(adbClient, prefs) }
        }

        override fun onHome() {
            prefs.pauseHomeInterceptUntilMs = 0L
            HmiNavigator.resetToRoot()
            val intent = Intent(this@CompanionService, LauncherActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
                putExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, true)
            }
            runCatching { startActivity(intent) }
        }

        override fun onHomeLongPress() {
            val intent = Intent(this@CompanionService, br.com.songplus.companion.ui.MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { startActivity(intent) }
        }

        override fun onRecents() {
            serviceScope.launch { SystemNavBarController.performRecents(adbClient, prefs) }
        }

        override fun onSplit() {
            serviceScope.launch {
                val res = if (splitManager.hasActiveOrSuspendedSplit) {
                    splitManager.exitSplit()
                } else {
                    val preset = splitPresetRepo.loadAll().firstOrNull()
                    if (preset != null) splitManager.launchPreset(preset)
                    else splitManager.launchCustomSplit()
                }
                notifySplitResult(res)
            }
        }

        override fun onClimate() {
            val intent = Intent(this@CompanionService, LauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra(EXTRA_OPEN_CLIMATE, true)
            }
            runCatching { startActivity(intent) }
        }

        override fun onNotifications() {
            serviceScope.launch { SystemNavBarController.performNotifications(adbClient, prefs) }
        }

        override fun onVoice() {
            val intent = Intent(this@CompanionService, LauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra(HmiNavigator.EXTRA_OPEN_VOICE, true)
            }
            runCatching { startActivity(intent) }
        }

        override fun onBydHome() {
            prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 20_000L
            val intent = OfficialHomeManager.findStockBydHomeIntent(this@CompanionService)
            if (intent != null) {
                runCatching { startActivity(intent) }
            }
        }

        override fun onVolumeDown() {
            val am = getSystemService(android.media.AudioManager::class.java)
            am?.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_LOWER,
                android.media.AudioManager.FLAG_SHOW_UI
            )
        }

        override fun onVolumeUp() {
            val am = getSystemService(android.media.AudioManager::class.java)
            am?.adjustStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                android.media.AudioManager.ADJUST_RAISE,
                android.media.AudioManager.FLAG_SHOW_UI
            )
        }

        override fun onMediaPlayPause() {
            val am = getSystemService(android.media.AudioManager::class.java) ?: return
            val down = android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            val up = android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            am.dispatchMediaKeyEvent(down)
            am.dispatchMediaKeyEvent(up)
        }

        override fun onLaunchApp(packageName: String) {
            var intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent == null && packageName in FreeformSplitManager.YOUTUBE_CANDIDATES) {
                for (alt in FreeformSplitManager.YOUTUBE_CANDIDATES) {
                    intent = packageManager.getLaunchIntentForPackage(alt)
                    if (intent != null) break
                }
            }
            intent?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (intent != null) {
                runCatching { startActivity(intent) }
            }
        }
    }

    fun syncOverlays() {
        if (prefs.floatingQuickButtonEnabled) {
            overlayManager.showQuickButton {
                if (splitManager.activeSession != null && prefs.splitResizeHandleEnabled) {
                    if (!overlayManager.isSplitResizeHandleVisible()) {
                        syncSplitResizeOverlay(splitManager.activeSession)
                    }
                    overlayManager.toggleSplitResizeToolbar()
                } else {
                    serviceScope.launch {
                        val preset = splitPresetRepo.loadAll().firstOrNull()
                        val res = if (preset != null) splitManager.launchPreset(preset)
                        else splitManager.launchCustomSplit()
                        notifySplitResult(res)
                    }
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

        syncSplitAppOverlay(splitManager.activeSession)
        syncSplitResizeOverlay(splitManager.activeSession)
    }

    private fun notifySplitResult(res: FreeformSplitManager.SplitResult) {
        val summary = res.message.lines().firstOrNull().orEmpty()
        stateStore.update { it.copy(lastActionStatus = summary) }
        if (!res.success) {
            mainHandler.post {
                android.widget.Toast.makeText(
                    this@CompanionService,
                    summary.ifBlank { "Não foi possível abrir o Split." },
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    fun syncSplitAppOverlay(session: br.com.songplus.companion.split.ActiveSplitSession? = splitManager.activeSession) {
        if (session == null || session.mode != FreeformSplitManager.MODE_OVERLAY || !overlayManager.canDrawOverlays()) {
            overlayManager.hideSplitAppOverlay()
            return
        }
        overlayManager.showOrUpdateSplitAppOverlay(
            session = session,
            callbacks = object : br.com.songplus.companion.overlay.SplitAppOverlay.Callbacks {
                override fun onSwapApps() {
                    serviceScope.launch {
                        val res = splitManager.swapActiveSplit()
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onOpenAppNative(packageName: String) {
                    val intent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (intent != null) {
                        runCatching { startActivity(intent) }
                    }
                }

                override fun onFullscreenApp(packageName: String) {
                    serviceScope.launch {
                        val res = splitManager.makeFullscreen(packageName)
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onTryPip(packageName: String) {
                    serviceScope.launch {
                        val res = splitManager.tryPipApp(packageName)
                        notifySplitResult(res)
                    }
                }

                override fun onSwitchToNativeSplit() {
                    prefs.splitMode = FreeformSplitManager.MODE_NATIVE
                    serviceScope.launch {
                        val res = splitManager.launchCustomSplit(modeOverride = FreeformSplitManager.MODE_NATIVE)
                        notifySplitResult(res)
                    }
                }

                override fun onSwitchToFreeformSplit() {
                    prefs.splitMode = FreeformSplitManager.MODE_FREEFORM
                    serviceScope.launch {
                        val res = splitManager.launchCustomSplit(modeOverride = FreeformSplitManager.MODE_FREEFORM)
                        notifySplitResult(res)
                    }
                }

                override fun onCloseOverlay() {
                    splitManager.clearActiveSession()
                }
            }
        )
    }

    fun syncSplitResizeOverlay(session: br.com.songplus.companion.split.ActiveSplitSession? = splitManager.activeSession) {
        if (session == null || !prefs.splitResizeHandleEnabled || !overlayManager.canDrawOverlays()) {
            overlayManager.hideSplitResizeHandle()
            return
        }
        overlayManager.showOrUpdateSplitResizeHandle(
            session = session,
            callbacks = object : br.com.songplus.companion.overlay.SplitResizeOverlay.Callbacks {
                override fun onResizeRatio(newRatio: Int) {
                    serviceScope.launch {
                        val res = splitManager.resizeActiveSplit(
                            ratioPercent = newRatio,
                            orientation = splitManager.activeSession?.layout?.orientation ?: prefs.splitOrientation
                        )
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onResizeFreeform(
                    app1Rect: br.com.songplus.companion.split.WindowRect,
                    app2Rect: br.com.songplus.companion.split.WindowRect
                ) {
                    serviceScope.launch {
                        val res = splitManager.resizeActiveSplit(
                            ratioPercent = prefs.splitRatioPercent,
                            orientation = splitManager.activeSession?.layout?.orientation ?: prefs.splitOrientation,
                            customApp1Bounds = app1Rect.toCsv(),
                            customApp2Bounds = app2Rect.toCsv()
                        )
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onToggleOrientation() {
                    serviceScope.launch {
                        val cur = splitManager.activeSession?.layout?.orientation ?: prefs.splitOrientation
                        val next = if (cur == FreeformSplitManager.ORIENTATION_VERTICAL) {
                            FreeformSplitManager.ORIENTATION_HORIZONTAL
                        } else {
                            FreeformSplitManager.ORIENTATION_VERTICAL
                        }
                        val res = splitManager.resizeActiveSplit(
                            ratioPercent = splitManager.activeSession?.layout?.ratioPercent ?: prefs.splitRatioPercent,
                            orientation = next
                        )
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onSwapSides() {
                    serviceScope.launch {
                        val res = splitManager.swapActiveSplit()
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onReplaceApp(slot: Int, packageName: String) {
                    serviceScope.launch {
                        val res = splitManager.replaceAppInActiveSplit(slot, packageName)
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onFullscreen(packageName: String) {
                    serviceScope.launch {
                        val res = splitManager.makeFullscreen(packageName)
                        stateStore.update { it.copy(lastActionStatus = res.message.lines().firstOrNull().orEmpty()) }
                    }
                }

                override fun onExitSplit() {
                    serviceScope.launch {
                        val res = splitManager.exitSplit()
                        notifySplitResult(res)
                    }
                }

                override fun onDismissHandle() {
                    overlayManager.hideSplitResizeHandle()
                }
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WAKE_ENSURE) {
            android.util.Log.i(
                TAG_BOOT,
                "ACTION_WAKE_ENSURE autoOpen=${prefs.autoOpenCockpitOnBoot} split=${prefs.autoLaunchSplitOnBoot} " +
                    "fg='${SongPlusAccessibilityService.currentForegroundPackage}'"
            )
            if (OfficialHomeManager.canAutoOpenCockpitNow(prefs) &&
                !prefs.autoLaunchSplitOnBoot &&
                !isAnyActivityInForeground() &&
                SongPlusAccessibilityService.currentForegroundPackage != "com.android.settings"
            ) {
                wakeLaunchJob?.cancel()
                wakeLaunchJob = serviceScope.launch {
                    delay(1_200L)
                    if (!isAnyActivityInForeground() &&
                        SongPlusAccessibilityService.currentForegroundPackage != "com.android.settings"
                    ) {
                        launchCockpitFromBackground("wake_ensure")
                    }
                }
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_BOOT_AUTOMATION) {
            val nowMs = System.currentTimeMillis()
            if (lastBootAutomationMs > 0L && nowMs - lastBootAutomationMs in 0 until BOOT_AUTOMATION_DEBOUNCE_MS) {
                android.util.Log.i(TAG_BOOT, "ACTION_BOOT_AUTOMATION debounced (already triggered ${nowMs - lastBootAutomationMs}ms ago)")
                return START_STICKY
            }
            lastBootAutomationMs = nowMs
            android.util.Log.i(
                TAG_BOOT,
                "ACTION_BOOT_AUTOMATION autoOpen=${prefs.autoOpenCockpitOnBoot} split=${prefs.autoLaunchSplitOnBoot} " +
                    "home=${prefs.officialHomeEnabled} intercept=${prefs.homeButtonInterceptEnabled} " +
                    "a11yRunning=${SongPlusAccessibilityService.isServiceRunning()} overlay=${overlayManager.canDrawOverlays()} adb=${adbClient.isConnected()}"
            )
            if (prefs.autoOpenCockpitOnBoot && !prefs.autoLaunchSplitOnBoot) {
                pendingBootCockpitOpen = true
                serviceScope.launch {
                    // Wait ~4s so BYD's stock launcher settles before bringing the Cockpit forward.
                    delay(4_000L)
                    if (pendingBootCockpitOpen && !isAnyActivityInForeground()) {
                        launchCockpitFromBackground("boot")
                    }
                }
            }
            serviceScope.launch {
                // Allow DiLink 3.0 services a brief window, then wait reactively for ADB instead of blind 8s sleep
                delay(2_000L)
                withTimeoutOrNull(12_000L) {
                    adbClient.connectionState.first { it is AdbConnectionState.Connected }
                }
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
                    val splitRes = if (preset != null) {
                        splitManager.launchPreset(preset)
                    } else {
                        splitManager.launchCustomSplit()
                    }
                    if (!splitRes.success && prefs.autoOpenCockpitOnBoot && !isAnyActivityInForeground()) {
                        android.util.Log.w(TAG_BOOT, "autoLaunchSplitOnBoot failed (${splitRes.message}); falling back to cockpit")
                        pendingBootCockpitOpen = true
                        launchCockpitFromBackground("boot_split_fallback")
                    }
                } else if (pendingBootCockpitOpen && !isAnyActivityInForeground()) {
                    launchCockpitFromBackground("boot_retry")
                }
                audioManager.applyAllFromPrefs()
                if (prefs.eqEnabled) {
                    audioManager.scanAndAttachActiveSessions(adbClient, prefs.adbHost, prefs.adbPort)
                }
                if (prefs.webServerEnabled) {
                    ensureWebAuthTokenPersisted()
                    webServer.start(prefs.webServerPort)
                }
                if (prefs.customNavBarEnabled) {
                    syncCustomNavBar(applySystemHide = prefs.hideSystemNavBarViaAdb)
                }
                if (prefs.geminiLiveEnabled &&
                    prefs.geminiLiveBootGreetingEnabled &&
                    prefs.geminiApiKey.isNotBlank() &&
                    !geminiLiveManager.isSessionActive()
                ) {
                    _pendingBootVoiceGreeting.value = true
                    if (!isAnyActivityInForeground()) {
                        launchCockpitFromBackground("boot_voice")
                    }
                }
                // Refresh BR tariffs/holidays asynchronously on boot
                serviceScope.launch(Dispatchers.IO) {
                    brazilTariffRepository.refreshAneelBandeira()
                    brazilTariffRepository.fetchHolidays()
                }
            }
        }
        return START_STICKY
    }

    /**
     * Reduces chance of BYD DiLink 3.0 killing the service or dropping Accessibility during ACC standby.
     */
    private fun ensureStandbyResilienceViaAdb() {
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                adbClient.shell(
                    "dumpsys deviceidle whitelist +$packageName",
                    prefs.adbHost,
                    prefs.adbPort
                )
            }
            val wantsHomeOrAutoOpen = prefs.autoOpenCockpitOnBoot ||
                prefs.officialHomeEnabled ||
                prefs.homeButtonInterceptEnabled ||
                prefs.customNavBarEnabled
            if (wantsHomeOrAutoOpen) {
                val listed = SongPlusAccessibilityService.isEnabledInSettings(this@CompanionService)
                val running = SongPlusAccessibilityService.isServiceRunning()
                if (listed && !running) {
                    runCatching {
                        OfficialHomeManager.rebindAccessibilityIfStuck(this@CompanionService, adbClient, prefs)
                    }
                } else if (!listed) {
                    val preserveHomeIntercept = prefs.officialHomeEnabled || prefs.homeButtonInterceptEnabled
                    runCatching { enableHomeAccessibilityViaAdb(enableHomeIntercept = preserveHomeIntercept) }
                }
            }
            // Reuse WazeNotificationListenerService as a DiLink 3.0 QuickBoot anchor (Android binds
            // enabled listeners at boot even when BroadcastQueue drops BOOT_COMPLETED).
            if (wantsHomeOrAutoOpen &&
                !br.com.songplus.companion.launcher.BydAutoStartManager.isNotificationListenerGranted(this@CompanionService)
            ) {
                runCatching {
                    adbClient.shell(
                        br.com.songplus.companion.launcher.BydAutoStartManager.buildAllowBootAnchorListenerCommand(),
                        prefs.adbHost,
                        prefs.adbPort
                    )
                }
            }
        }
    }

    private fun isCockpitForegroundNow(): Boolean =
        isAnyActivityInForeground() ||
            SongPlusAccessibilityService.currentForegroundPackage == packageName

    /**
     * Opens the Cockpit ([LauncherActivity]) safely across Android 10 & BYD DiLink 3.0 launch limits,
     * serialized by [wakeLaunchMutex] so concurrent wake/ADB/foreground triggers cannot double-launch.
     */
    private suspend fun launchCockpitFromBackground(reason: String): Boolean = wakeLaunchMutex.withLock {
        val now = System.currentTimeMillis()
        if (!OfficialHomeManager.canAutoOpenCockpitNow(prefs, now)) {
            android.util.Log.i(
                TAG_BOOT,
                "skip launch reason=$reason autoOpen=${prefs.autoOpenCockpitOnBoot} pauseUntil=${prefs.pauseHomeInterceptUntilMs} now=$now"
            )
            return@withLock false
        }
        if (isAnyActivityInForeground()) {
            pendingBootCockpitOpen = false
            return@withLock true
        }
        if (now - lastWakeLaunchMs < 2_000L) {
            android.util.Log.d(TAG_BOOT, "debounced launch reason=$reason")
            return@withLock false
        }
        lastWakeLaunchMs = now

        if (SongPlusAccessibilityService.launchCockpitIfAllowed(prefs, nowMs = now)) {
            delay(700L)
            if (isCockpitForegroundNow()) {
                pendingBootCockpitOpen = false
                android.util.Log.i(TAG_BOOT, "launched cockpit via accessibility reason=$reason")
                return@withLock true
            }
            android.util.Log.w(TAG_BOOT, "accessibility startActivity did not foreground app reason=$reason; trying fallbacks")
        }

        if (overlayManager.canDrawOverlays()) {
            val started = runCatching {
                startActivity(OfficialHomeManager.createLaunchCockpitIntent(this))
            }.onFailure { err ->
                android.util.Log.w(TAG_BOOT, "overlay startActivity failed reason=$reason: ${err.message}")
            }.isSuccess
            if (started) {
                delay(700L)
                if (isCockpitForegroundNow()) {
                    pendingBootCockpitOpen = false
                    android.util.Log.i(TAG_BOOT, "launched cockpit via overlay reason=$reason")
                    return@withLock true
                }
                android.util.Log.w(TAG_BOOT, "overlay startActivity did not foreground app reason=$reason; trying adb")
            }
        }

        if (adbClient.isConnected()) {
            val wakeRes = withContext(Dispatchers.IO) {
                adbClient.shell(
                    OfficialHomeManager.buildWakeLaunchCockpitAdbCommand(),
                    prefs.adbHost,
                    prefs.adbPort
                )
            }
            if (OfficialHomeManager.isAdbLaunchSuccessful(wakeRes.exitCode, wakeRes.output, wakeRes.error)) {
                pendingBootCockpitOpen = false
                android.util.Log.i(TAG_BOOT, "launched cockpit via adb WakeActivity reason=$reason")
                return@withLock true
            }
            val res = withContext(Dispatchers.IO) {
                adbClient.shell(
                    OfficialHomeManager.buildLaunchCockpitAdbCommand(),
                    prefs.adbHost,
                    prefs.adbPort
                )
            }
            if (OfficialHomeManager.isAdbLaunchSuccessful(res.exitCode, res.output, res.error)) {
                pendingBootCockpitOpen = false
                android.util.Log.i(TAG_BOOT, "launched cockpit via adb reason=$reason")
                return@withLock true
            }
            val detail = "wake=${wakeRes.exitCode}/${wakeRes.output.take(80)} direct=${res.exitCode}/${res.output.take(80)} err=${res.error.take(80)}"
            android.util.Log.w(TAG_BOOT, "adb am start failed reason=$reason $detail")
            vehicleController.writeLogger.recordError(
                actionLabel = "AUTO_OPEN_COCKPIT",
                mode = reason,
                message = "ADB am start falhou ($detail)",
                throttleKey = "auto_open_adb_fail",
                throttleMs = 60_000L
            )
        }

        val fullScreenPosted = postWakeFullScreenNotification(reason)
        if (fullScreenPosted) {
            android.util.Log.i(TAG_BOOT, "posted FullScreenIntent fallback notification reason=$reason")
            return@withLock true
        }

        android.util.Log.w(
            TAG_BOOT,
            "unable to launch cockpit reason=$reason a11yRunning=${SongPlusAccessibilityService.isServiceRunning()} overlay=${overlayManager.canDrawOverlays()} adb=${adbClient.isConnected()}"
        )
        vehicleController.writeLogger.recordError(
            actionLabel = "AUTO_OPEN_COCKPIT",
            mode = reason,
            message = "Não abriu no boot (a11y=${SongPlusAccessibilityService.isServiceRunning()}, overlay=${overlayManager.canDrawOverlays()}, adb=${adbClient.isConnected()})",
            throttleKey = "auto_open_unavailable",
            throttleMs = 60_000L
        )
        false
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun handleRemoteCameraControl(mode: String, enabled: Boolean): String {
        when (mode.lowercase()) {
            "dashcam" -> {
                prefs.dashcamEnabled = enabled
            }
            "sentry" -> {
                prefs.sentryEnabled = false
                stateStore.update { it.copy(sentryArmed = false) }
                return "Modo Sentinela desativado — use a gravação automática em loop ao dirigir (D → P)."
            }
            else -> return "Modo de câmera desconhecido: $mode"
        }
        val (_, msg) = dashcamEngine.syncFromPrefs()
        return msg
    }

    private fun isSensitiveRemoteAction(action: VehicleAction): Boolean =
        action == VehicleAction.DOORS_UNLOCK ||
            action == VehicleAction.TRUNK_TOGGLE ||
            action == VehicleAction.WINDOWS_OPEN_ALL ||
            action == VehicleAction.SUNROOF_OPEN

    private fun verifyRemoteActionPin(providedPin: String?): Boolean {
        val expected = prefs.remoteActionPin.trim()
        if (expected.isEmpty()) return true
        val given = providedPin?.trim().orEmpty()
        if (given.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            given.toByteArray(Charsets.UTF_8)
        )
    }

    suspend fun executeRemoteCommandKey(cmdKey: String): String {
        val raw = cmdKey.trim()
        val pipeIdx = raw.indexOf('|')
        return if (pipeIdx > 0) {
            executeRemoteCommandKey(raw.substring(0, pipeIdx), raw.substring(pipeIdx + 1))
        } else {
            executeRemoteCommandKey(raw, pin = null)
        }
    }

    suspend fun executeRemoteCommandKey(cmdKey: String, pin: String?): String {
        val normalized = cmdKey.trim().uppercase()
        return when (normalized) {
            "CAMERA_DASHCAM_ON" -> handleRemoteCameraControl("dashcam", true)
            "CAMERA_DASHCAM_OFF" -> handleRemoteCameraControl("dashcam", false)
            "CAMERA_SENTRY_ON" -> handleRemoteCameraControl("sentry", true)
            "CAMERA_SENTRY_OFF" -> handleRemoteCameraControl("sentry", false)
            "CAMERA_SAVE_EVENT" -> {
                val saved = dashcamEngine.saveManualEventClip()
                if (saved != null) "Evento protegido: ${saved.name}" else "Nenhum clipe disponível para proteger."
            }
            else -> {
                val climateCmd = br.com.songplus.companion.automation.ClimateCommand.fromCommandKey(normalized)
                val action = VehicleAction.fromKey(normalized)
                when {
                    climateCmd != null -> vehicleController.executeClimateCommand(climateCmd).summary
                    action != null -> {
                        if (valetModeController.isActionBlocked(action)) {
                            return "Bloqueado pelo modo Manobrista/Lavagem: ${action.label}"
                        }
                        if (isSensitiveRemoteAction(action) && !verifyRemoteActionPin(pin)) {
                            val msg = "PIN remoto obrigatório ou inválido para ${action.label}."
                            vehicleController.writeLogger.recordError(action.key, "remote_pin_denied", msg)
                            return msg
                        }
                        vehicleController.executeAction(action, isRemote = true).summary
                    }
                    else -> {
                        val msg = "Comando desconhecido: $cmdKey"
                        vehicleController.writeLogger.recordError(cmdKey, "remote_unknown_cmd", msg)
                        msg
                    }
                }
            }
        }
    }

    private fun startCloudSyncLoop() {
        cloudSyncJob?.cancel()
        cloudSyncJob = serviceScope.launch {
            var tickCount = 0
            while (isActive) {
                if (prefs.cloudSyncEnabled && prefs.cloudSyncUrl.isNotBlank()) {
                    if (cloudSyncManager.shouldAttemptPush()) {
                        if (tickCount % 6 == 0) {
                            cloudSyncManager.pushTelemetryNow()
                        } else {
                            cloudSyncManager.pushLightTelemetryNow()
                        }
                        cloudSyncManager.pollAndExecuteRemoteCommand { cmd -> executeRemoteCommandKey(cmd) }
                        tickCount++
                    }
                    delay((prefs.cloudSyncIntervalSec * 1000L).coerceAtLeast(5_000L))
                } else {
                    delay(5_000L)
                }
            }
        }
    }

    suspend fun syncCloudNow(): Result<String> {
        val snap = stateStore.current
        withContext(Dispatchers.IO) { autonomyRepo.recordIfChanged(snap) }
        val push = cloudSyncManager.pushSnapshotNow()
        if (push.isSuccess) {
            cloudSyncManager.pollAndExecuteRemoteCommand { cmd -> executeRemoteCommandKey(cmd) }
        }
        return push
    }

    private fun ensureWebAuthTokenPersisted() {
        val tok = webServer.ensureToken()
        if (prefs.webAuthToken.isBlank() && prefs.remoteApiToken.isBlank() && tok.isNotBlank()) {
            prefs.webAuthToken = tok
        }
    }

    private fun buildMcpDiagnosticsJson(): org.json.JSONObject {
        val snap = stateStore.current
        val ext = vehicleController.lastExtendedTelemetry
        val b12 = runCatching { battery12vRepo.analyze() }.getOrNull()
        val tpms = runCatching { tpmsTrendRepo.analyze() }.getOrNull()
        return org.json.JSONObject().apply {
            put("adbConnected", adbClient.isConnected())
            put("adbErrorKind", adbClient.lastErrorKind.name)
            put("protocol", ext?.protocol.orEmpty())
            put("telemetryLive", snap.telemetryLive)
            put("hasRealData", snap.hasRealData)
            put("battery12vVolts", snap.battery12vVolts.toDouble())
            b12?.let {
                put("battery12vAlert", it.alertLevel.name)
                put("battery12vMessage", it.messagePt)
            }
            put("tpmsPsi", org.json.JSONArray(snap.tpmsPsi))
            put("tpmsBar", org.json.JSONArray(snap.tpmsBar.map { it.toDouble() }))
            tpms?.let {
                put("tpmsAlert", it.alertLevel.name)
                put("tpmsAlerts", org.json.JSONArray(it.alertsPt))
            }
            ext?.batterySohPercent?.let { put("batterySohPercent", it) }
            ext?.batteryTempAvgC?.let { put("batteryTempAvgC", it) }
            ext?.pm25InsideUgM3?.let { put("pm25In", it) }
            ext?.pm25OutsideUgM3?.let { put("pm25Out", it) }
            ext?.epbState?.let { put("epbState", it) }
            ext?.bodyworkPowerLevel?.let { put("powerLevel", it) }
            put("writeLogger", vehicleController.writeLogger.statusSummary())
        }
    }

    private suspend fun applyMcpDriverProfile(name: String): br.com.songplus.companion.mcp.McpToolResult {
        val needle = name.trim()
        val profiles = profileRepo.loadAll()
        val match = profiles.firstOrNull {
            it.name.equals(needle, ignoreCase = true) || it.id.equals(needle, ignoreCase = true)
        } ?: return br.com.songplus.companion.mcp.McpToolResult.error(
            "Perfil '$needle' não encontrado. Disponíveis: ${profiles.joinToString { it.name }}",
            "PROFILE_NOT_FOUND"
        )
        profileRepo.setActive(match.id, prefs)
        val report = vehicleController.applyDriverProfile(match)
        val payload = org.json.JSONObject().put("profileId", match.id).put("profileName", match.name)
        return if (report.success) {
            br.com.songplus.companion.mcp.McpToolResult.ok("Perfil '${match.name}' aplicado: ${report.summary}", payload)
        } else {
            br.com.songplus.companion.mcp.McpToolResult.error(report.summary, "PROFILE_APPLY_FAILED", payload)
        }
    }

    private fun startMqttLoop() {
        mqttJob?.cancel()
        mqttJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                if (!prefs.mqttEnabled || prefs.mqttHost.isBlank()) {
                    mqttClient?.disconnect()
                    mqttClient = null
                    delay(10_000L)
                    continue
                }
                val prefix = prefs.mqttTopicPrefix.trim().trim('/').ifBlank { "songplus" }
                val port = prefs.mqttPort
                val useTls = prefs.mqttUseTls || port == 8883
                val client = MqttClientLite(
                    host = prefs.mqttHost.trim(),
                    port = port,
                    username = prefs.mqttUser,
                    password = prefs.mqttPassword,
                    useTls = useTls,
                    willTopic = "$prefix/availability",
                    willPayload = "offline",
                    willRetain = true,
                    onMessage = { topic, payload -> handleMqttMessage(prefix, topic, payload) }
                )
                mqttClient = client
                val connRes = client.connectWithBackoff()
                if (connRes.isSuccess) {
                    client.publish("$prefix/availability", "online", retain = true)
                    HomeAssistantDiscovery.buildDiscoveryPayloads(prefix).forEach { (t, p) ->
                        client.publish(t, p, retain = true)
                    }
                    HomeAssistantDiscovery.buildControlDiscoveryPayloads(prefix).forEach { (t, p) ->
                        client.publish(t, p, retain = true)
                    }
                    client.subscribe(listOf("$prefix/command", evccSolarAdvisor.topicToSubscribe()), qos = 0)
                    publishMqttStateThrottled(System.currentTimeMillis(), force = true)
                    while (isActive && prefs.mqttEnabled && client.isConnected()) {
                        delay(5_000L)
                    }
                } else {
                    client.disconnect()
                    delay(30_000L)
                }
            }
        }
    }

    private fun handleMqttMessage(prefix: String, topic: String, payload: String) {
        if (topic == evccSolarAdvisor.topicToSubscribe()) {
            evccSolarAdvisor.onMqttPayload(topic, payload)
            val tip = evccSolarAdvisor.evaluate(stateStore.current)
            if (tip != null && tip.shouldPlugNow) {
                stateStore.update { it.copy(lastActionStatus = tip.headlinePt) }
            }
            return
        }
        if (topic == "$prefix/command") {
            serviceScope.launch(Dispatchers.IO) {
                val res = executeRemoteCommandKey(payload)
                mqttClient?.publish("$prefix/command/ack", res, retain = false)
            }
        }
    }

    private fun publishMqttStateThrottled(nowMs: Long, force: Boolean = false) {
        val client = mqttClient ?: return
        if (!prefs.mqttEnabled || !client.isConnected()) return
        if (!force && nowMs - lastMqttPublishMs < 10_000L) return
        lastMqttPublishMs = nowMs
        val prefix = prefs.mqttTopicPrefix.trim().trim('/').ifBlank { "songplus" }
        val json = stateStore.toJson().toString()
        serviceScope.launch(Dispatchers.IO) {
            client.publish("$prefix/state", json, retain = true)
        }
    }

    @Suppress("DEPRECATION")
    private fun readCurrentWifiSsid(): String = runCatching {
        val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        val raw = wm?.connectionInfo?.ssid
        val norm = garageReminderManager.normalizeSsid(raw)
        if (norm.equals("<unknown ssid>", ignoreCase = true)) "" else norm
    }.getOrDefault("")

    fun isOnHomeWifiNow(): Boolean = lanBackupManager.isOnHomeWifi(readCurrentWifiSsid())

    fun evaluateProximityReading(mac: String, rssiDbm: Int): ProximityEvent {
        if (valetModeController.shouldPauseProximityLock()) return ProximityEvent.NONE
        return proximityManager.onReading(mac, rssiDbm)
    }

    private fun currentLatLon(): Pair<Double, Double>? {
        routeTracker.latestPoint.value?.let { return it.latitude to it.longitude }
        val hasFine = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hasCoarse = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null
        return runCatching {
            val lm = getSystemService(android.location.LocationManager::class.java) ?: return@runCatching null
            val gps = if (hasFine) lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER) else null
            val net = lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            val best = listOfNotNull(gps, net).maxByOrNull { it.time } ?: return@runCatching null
            best.latitude to best.longitude
        }.getOrNull()
    }

    fun getLocalServerUrl(): String {
        val tunnel = prefs.webTunnelUrl.trim()
        if (tunnel.isNotBlank()) return tunnel
        val ip = detectLocalIpv4Address() ?: "127.0.0.1"
        val port = if (webServer.listeningPort > 0) webServer.listeningPort else prefs.webServerPort
        return "http://$ip:$port"
    }

    fun getPairingUri(): String = cloudSyncManager.buildPairingUri(getLocalServerUrl())

    private fun detectLocalIpv4Address(): String? = runCatching {
        val ifaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        for (iface in ifaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                    return@runCatching addr.hostAddress
                }
            }
        }
        null
    }.getOrNull()

    override fun onDestroy() {
        SongPlusAccessibilityService.onConnectionChanged = null
        SongPlusAccessibilityService.onForegroundPackageChanged = null
        mqttJob?.cancel()
        mqttClient?.disconnect()
        mqttClient = null
        cloudSyncJob?.cancel()
        telemetryPollJob?.cancel()
        reverseGearWatchJob?.cancel()
        adbMonitorJob?.cancel()
        wakeLaunchJob?.cancel()
        runCatching { unregisterReceiver(audioSessionReceiver) }
        runCatching { unregisterReceiver(shutdownReceiver) }
        runCatching { unregisterReceiver(screenWakeReceiver) }
        mediaSessionHub.stop()
        routeTracker.release()
        dashcamEngine.release()
        webServer.stop()
        geminiLiveManager.release()
        customNavBarOverlay.hide()
        overlayManager.releaseAll()
        ttsManager.release()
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
        val tripChannel = NotificationChannel(
            TRIP_CHANNEL_ID,
            "Resumo de Viagens",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Exibe resumo de consumo e autonomia ao estacionar em P."
        }
        val wakeChannel = NotificationChannel(
            WAKE_LAUNCH_CHANNEL_ID,
            "Abertura Automática do Cockpit",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Fallback silencioso (FullScreenIntent) para abrir o Cockpit ao ligar a multimídia."
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        manager.createNotificationChannel(channel)
        manager.createNotificationChannel(tripChannel)
        manager.createNotificationChannel(wakeChannel)
    }

    private fun postWakeFullScreenNotification(reason: String): Boolean {
        return runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return false
            val launchIntent = OfficialHomeManager.createLaunchCockpitIntent(this)
            val pendingIntent = PendingIntent.getActivity(
                this,
                WAKE_LAUNCH_NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(this, WAKE_LAUNCH_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Song Plus Companion")
                .setContentText("Toque para abrir o Cockpit ($reason)")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setSilent(true)
                .setAutoCancel(true)
                .setTimeoutAfter(8_000L)
                .setContentIntent(pendingIntent)
                .setFullScreenIntent(pendingIntent, true)
                .build()
            manager.notify(WAKE_LAUNCH_NOTIFICATION_ID, notif)
            true
        }.onFailure { err ->
            android.util.Log.w(TAG_BOOT, "FullScreenIntent notification failed reason=$reason: ${err.message}")
        }.getOrDefault(false)
    }

    private fun cancelWakeLaunchNotification() {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.cancel(WAKE_LAUNCH_NOTIFICATION_ID)
        }
    }

    private fun updateForegroundNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun postTripCompletedNotification(record: TripRecord, overlayShown: Boolean) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val ptBr = Locale("pt", "BR")
        val kmL = record.effectiveAvgKmPerL
        val consumptionTxt = when {
            kmL != null && prefs.showKmPerLiter -> "${"%.1f".format(ptBr, kmL)} km/L"
            kmL != null -> "${"%.1f".format(ptBr, 100f / kmL)} L/100"
            record.electricKwh >= 0.05f -> "${"%.1f".format(ptBr, record.electricKwh)} kWh EV"
            else -> "--"
        }
        val rangeTxt = record.endTotalRangeKm?.let { " · Autonomia: $it km" }.orEmpty()
        val body = "${"%.1f".format(ptBr, record.distanceKm)} km · $consumptionTxt$rangeTxt"

        val openIntent = Intent(this, LauncherActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(EXTRA_OPEN_TRIP_SUMMARY, true)
        }
        val pi = PendingIntent.getActivity(
            this,
            TRIP_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, TRIP_CHANNEL_ID)
            .setContentTitle("Viagem encerrada · Modo P")
            .setContentText(body)
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(if (overlayShown) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .build()
        manager.notify(TRIP_NOTIFICATION_ID, notif)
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
