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
import br.com.songplus.companion.mcp.SongPlusMcpTools
import br.com.songplus.companion.mcp.VehicleMcpServer
import br.com.songplus.companion.automation.BydVehicleController
import br.com.songplus.companion.automation.LiveTelemetryReading
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.camera.AvmCameraBackend
import br.com.songplus.companion.camera.DashcamCaptureEngine
import br.com.songplus.companion.camera.DashcamSentryManager
import br.com.songplus.companion.connected.CarCloudSyncManager
import br.com.songplus.companion.connected.LanBackupManager
import br.com.songplus.companion.connected.ProximityManager
import br.com.songplus.companion.connected.TelegramNotifier
import br.com.songplus.companion.connected.WebDashboardServer
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.AutonomyHistoryRepository
import br.com.songplus.companion.data.DockRepository
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.RouteRepository
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.TripRecord
import br.com.songplus.companion.data.TripSessionTracker
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.extras.BackupManager
import br.com.songplus.companion.extras.CarProjectionHelper
import br.com.songplus.companion.launcher.HomeOperationResult
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.launcher.WidgetRepository
import br.com.songplus.companion.overlay.CustomNavBarOverlay
import br.com.songplus.companion.overlay.FloatingOverlayManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.split.FreeformSplitManager
import br.com.songplus.companion.tts.VehicleTtsManager
import java.io.File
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
        routeRepo = RouteRepository(this)
        routeTracker = LiveRouteTracker(this, prefs, stateStore, routeRepo)
        autonomyRepo = AutonomyHistoryRepository(this)
        adbClient = LocalAdbClient(this)
        vehicleController = BydVehicleController(adbClient, prefs, stateStore)
        vehicleController.writeLogger.attachPersistence(File(filesDir, "pending_write_logs.json"))
        vehicleController.writeLogger.installCrashHandler()
        splitManager = FreeformSplitManager(this, adbClient, prefs)
        audioManager = BassBoostEqualizerManager(prefs)
        ttsManager = VehicleTtsManager(this, prefs)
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
            autonomyRepo = autonomyRepo
        )
        mcpServer = VehicleMcpServer(
            applyOnlyInParkProvider = { false },
            requireConfirmationProvider = { prefs.mcpRequireSensitiveConfirmation },
            isVehicleInParkProvider = { vehicleController.isLikelyInPark() }
        )
        externalAppNavigator = br.com.songplus.companion.extras.ExternalAppNavigator(
            context = this,
            adb = adbClient,
            prefs = prefs,
            splitManager = splitManager,
            overlayManager = overlayManager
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
            }
        )
        geminiLiveManager = GeminiLiveSessionManager(
            context = this,
            prefs = prefs,
            mcpServer = mcpServer,
            vehicleStateFlow = stateStore.state,
            routeInfoProvider = { WazeRouteMonitor.getEffectiveRoute() },
            onRefreshTelemetry = { refreshLiveTelemetryNow(priority = true) }
        )
        webServer = WebDashboardServer(
            stateStore = stateStore,
            dashcamManager = dashcamManager,
            tripRepo = tripRepo,
            routeRepo = routeRepo,
            autonomyRepo = autonomyRepo,
            dashcamEngine = dashcamEngine,
            apiTokenProvider = { prefs.remoteApiToken },
            vehicleNameProvider = { prefs.vehicleDisplayName },
            onCameraControl = { mode, enabled -> handleRemoteCameraControl(mode, enabled) },
            onSaveCameraEvent = {
                val saved = dashcamEngine.saveManualEventClip()
                if (saved != null) "Evento protegido: ${saved.name}" else "Nenhum clipe ativo para proteger."
            },
            mcpEnabledProvider = { prefs.mcpHttpEnabled },
            mcpHandler = { body -> mcpServer.handleJsonRpc(body, source = "http_mcp") },
            onAction = { cmdKey -> executeRemoteCommandKey(cmdKey) }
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

        audioManager.initAndApply()

        val audioFilter = android.content.IntentFilter().apply {
            addAction(android.media.audiofx.AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(android.media.audiofx.AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        runCatching { registerReceiver(audioSessionReceiver, audioFilter) }

        val wakeFilter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction("com.byd.action.ACC_ON")
            addAction("com.byd.action.IGN_ON")
            addAction("com.byd.accmode.ACC_MODE_CHANGED")
        }
        runCatching { registerReceiver(screenWakeReceiver, wakeFilter) }

        if (prefs.webServerEnabled) {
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
        val reading = vehicleController.refreshLiveTelemetry(priority = priority)
        tripTracker.onLiveTelemetry(reading)
        val snap = stateStore.current
        withContext(Dispatchers.IO) { autonomyRepo.recordIfChanged(snap) }
        reading.gear?.let { gear ->
            dashcamEngine.onGearChanged(gear)
            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
        }
        lastFullPollMs = System.currentTimeMillis()
        forceNextFullPoll = false
        return reading
    }

    suspend fun refreshClimateQuickNow(priority: Boolean = true): LiveTelemetryReading {
        return vehicleController.refreshClimateQuick(priority = priority)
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
                        val reading = vehicleController.refreshLiveTelemetry(priority = forced)
                        tripTracker.onLiveTelemetry(reading)
                        val snap = stateStore.current
                        withContext(Dispatchers.IO) { autonomyRepo.recordIfChanged(snap) }
                        lastFullPollMs = System.currentTimeMillis()
                        reading.gear?.let { gear ->
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
                        }
                        lastGear = reading.gear ?: lastGear
                    } else if (fg) {
                        // Fast 1-batch autonomy & gear refresh between full polls while UI is visible
                        val quick = vehicleController.refreshAutonomyQuick(priority = false)
                        tripTracker.onLiveTelemetry(quick)
                        val gear = quick.gear
                        if (gear != null) {
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
                        }
                        if (gear != null && lastGear != null && gear != lastGear) {
                            forceNextFullPoll = true
                            lastGear = gear
                            continue
                        }
                        if (gear != null) lastGear = gear
                    } else {
                        val gear = vehicleController.autoservice.readGearQuick()
                        if (gear != null) {
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, SongPlusAccessibilityService.currentForegroundPackage)
                            stateStore.update { if (it.gear != gear) it.copy(gear = gear) else it }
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
     * Lightweight 400ms gear watcher that ONLY runs while a split screen is active or temporarily
     * suspended for reverse, so shifting into `R` exits split quickly for a 100% fullscreen camera
     * and shifting out of `R` restores the exact previous split.
     */
    private fun startReverseGearWatcher() {
        reverseGearWatchJob?.cancel()
        reverseGearWatchJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                if (prefs.splitAutoFullscreenOnReverse && splitManager.hasActiveOrSuspendedSplit) {
                    val fgPkg = SongPlusAccessibilityService.currentForegroundPackage
                    if (adbClient.isConnected() && !adbClient.isUserActivityRecent()) {
                        val gear = runCatching { vehicleController.autoservice.readGearQuick() }.getOrNull()
                        if (gear != null) {
                            stateStore.update { if (it.gear != gear) it.copy(gear = gear) else it }
                            dashcamEngine.onGearChanged(gear)
                            splitManager.onGearChanged(gear, fgPkg)
                        } else {
                            splitManager.checkPendingReverseRestore(fgPkg)
                        }
                    } else {
                        splitManager.checkPendingReverseRestore(fgPkg)
                    }
                    delay(400L)
                } else {
                    delay(1_200L)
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
     * Enables SongPlusAccessibilityService via local ADB without overwriting existing services
     * (such as SystemUI, Yoldas, DashArc, Sentry, or GPack), so pressing the Home button opens
     * Song Plus Companion cleanly on BYD DiLink 3.0.
     */
    suspend fun enableHomeAccessibilityViaAdb(enableHomeIntercept: Boolean = true): Pair<Boolean, String> {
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
            if (enableHomeIntercept) {
                prefs.homeButtonInterceptEnabled = true
                prefs.autoOpenCockpitOnBoot = true
                prefs.pauseHomeInterceptUntilMs = 0L
            }
            true to "Botão Casa (Home) ativado via Acessibilidade! Pressione a casinha para testar."
        } else {
            false to "Erro ao gravar acessibilidade: ${putServices.error.ifBlank { putEnabled.error }}"
        }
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
            SystemNavBarController.performHome(this@CompanionService, prefs)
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
                prefs.homeButtonInterceptEnabled
            if (wantsHomeOrAutoOpen && !SongPlusAccessibilityService.isEnabledInSettings(this@CompanionService)) {
                val preserveHomeIntercept = prefs.officialHomeEnabled || prefs.homeButtonInterceptEnabled
                runCatching { enableHomeAccessibilityViaAdb(enableHomeIntercept = preserveHomeIntercept) }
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
     * Opens the Cockpit ([LauncherActivity]) safely across Android 10 & BYD DiLink 3.0 launch limits:
     * 1) Privileged AccessibilityService context (verified to actually foreground)
     * 2) Direct startActivity when SYSTEM_ALERT_WINDOW is granted (verified to actually foreground)
     * 3) Local ADB `am start` via DUMP-protected [WakeActivity] (with direct [LauncherActivity] fallback)
     * 4) Silent high-priority FullScreenIntent notification (DiAuto pattern)
     */
    private suspend fun launchCockpitFromBackground(reason: String): Boolean {
        val now = System.currentTimeMillis()
        if (!OfficialHomeManager.canAutoOpenCockpitNow(prefs, now)) {
            android.util.Log.i(
                TAG_BOOT,
                "skip launch reason=$reason autoOpen=${prefs.autoOpenCockpitOnBoot} pauseUntil=${prefs.pauseHomeInterceptUntilMs} now=$now"
            )
            return false
        }
        if (isAnyActivityInForeground()) {
            pendingBootCockpitOpen = false
            return true
        }
        if (now - lastWakeLaunchMs < 2_000L) {
            android.util.Log.d(TAG_BOOT, "debounced launch reason=$reason")
            return false
        }
        lastWakeLaunchMs = now

        if (SongPlusAccessibilityService.launchCockpitIfAllowed(prefs, nowMs = now)) {
            delay(700L)
            if (isCockpitForegroundNow()) {
                pendingBootCockpitOpen = false
                android.util.Log.i(TAG_BOOT, "launched cockpit via accessibility reason=$reason")
                return true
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
                    return true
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
                return true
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
                return true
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
            return true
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
        return false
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

    suspend fun executeRemoteCommandKey(cmdKey: String): String {
        return when (cmdKey.trim().uppercase()) {
            "CAMERA_DASHCAM_ON" -> handleRemoteCameraControl("dashcam", true)
            "CAMERA_DASHCAM_OFF" -> handleRemoteCameraControl("dashcam", false)
            "CAMERA_SENTRY_ON" -> handleRemoteCameraControl("sentry", true)
            "CAMERA_SENTRY_OFF" -> handleRemoteCameraControl("sentry", false)
            "CAMERA_SAVE_EVENT" -> {
                val saved = dashcamEngine.saveManualEventClip()
                if (saved != null) "Evento protegido: ${saved.name}" else "Nenhum clipe disponível para proteger."
            }
            else -> {
                val climateCmd = br.com.songplus.companion.automation.ClimateCommand.fromCommandKey(cmdKey)
                val action = VehicleAction.fromKey(cmdKey)
                when {
                    climateCmd != null -> vehicleController.executeClimateCommand(climateCmd).summary
                    action != null -> vehicleController.executeAction(action).summary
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
            while (isActive) {
                if (prefs.cloudSyncEnabled && prefs.cloudSyncUrl.isNotBlank()) {
                    cloudSyncManager.pushTelemetryNow()
                    cloudSyncManager.pollAndExecuteRemoteCommand { cmd -> executeRemoteCommandKey(cmd) }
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
        val push = cloudSyncManager.pushTelemetryNow()
        if (push.isSuccess) {
            cloudSyncManager.pollAndExecuteRemoteCommand { cmd -> executeRemoteCommandKey(cmd) }
        }
        return push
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
        cloudSyncJob?.cancel()
        telemetryPollJob?.cancel()
        reverseGearWatchJob?.cancel()
        adbMonitorJob?.cancel()
        wakeLaunchJob?.cancel()
        runCatching { unregisterReceiver(audioSessionReceiver) }
        runCatching { unregisterReceiver(screenWakeReceiver) }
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
