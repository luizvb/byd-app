package br.com.songplus.companion.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.R
import br.com.songplus.companion.adb.AdbConnectionState
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.VehicleStateStore
import br.com.songplus.companion.databinding.ActivityMainBinding
import br.com.songplus.companion.launcher.BydAutoStartManager
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.service.SongPlusAccessibilityService
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var profileRepo: DriverProfileRepository
    private lateinit var tripRepo: TripAndBatteryRepository

    private var companionService: CompanionService? = null
    private var bound = false
    private var isResumed = false
    private var serviceForegroundNotified = false
    private var isSyncingUi = false
    private var bydAutostartDialogShownThisSession = false
    private var adbStateJob: Job? = null
    private var tripSummaryJob: Job? = null
    private var cameraStatusJob: Job? = null
    private var cloudSyncStatusJob: Job? = null
    private var ttsStatusJob: Job? = null
    private var mcpAuditJob: Job? = null
    private var vehicleStateJob: Job? = null
    private enum class SettingsBtnRole { CYAN, MINT, GHOST }
    private enum class SettingsTextRole { INK, MUTED, CYAN, MINT }

    private var activeConfigTabIndex = 0
    private var eqBypassed = false
    private val cachedArticleCards = mutableListOf<LinearLayout>()
    private val cachedInputSurfaces = mutableListOf<View>()
    private val cachedHairlineDividers = mutableListOf<View>()
    private val cachedSwitches = mutableListOf<SwitchMaterial>()
    private val cachedButtons = mutableListOf<Pair<MaterialButton, SettingsBtnRole>>()
    private val cachedTextRoles = mutableListOf<Pair<TextView, SettingsTextRole>>()

    private fun palette(): HmiPalette = ObsidianTokens.palette(prefs.activeCockpitTheme)
    private val localFallbackState = VehicleStateStore()
    private val ptBr = java.util.Locale("pt", "BR")

    private val autoEqDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            importAutoEqFromUri(uri)
        }
    }

    private val recordAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val svc = companionService
        if (granted && svc != null) {
            GeminiLiveDialog.show(this, svc.geminiLiveManager, svc.stateStore.state) { reason ->
                toast(reason)
            }
        } else {
            toast("Permissão de microfone negada — abrindo configurações de voz.")
            selectConfigTab(1)
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val (_, msg) = companionService?.dashcamEngine?.syncFromPrefs() ?: (false to "Serviço inicializando...")
            binding.tvCameraStatus.text = msg
            toast(msg)
        } else {
            prefs.dashcamEnabled = false
            prefs.sentryEnabled = false
            companionService?.stateStore?.update { it.copy(dashcamRecording = false, sentryArmed = false) }
            syncUiFromPrefs()
            toast("Permissão de Câmera negada.")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            val svc = binder.getService()
            companionService = svc
            bound = true
            if (isResumed && !serviceForegroundNotified) {
                svc.onActivityForeground()
                serviceForegroundNotified = true
            }
            observeAdbState()
            observePendingTripSummary()
            observeCameraStatus()
            observeCloudSyncStatus()
            observeTtsStatus()
            observeMcpAuditLog()
            observeVehicleState()
            svc.requestAdbCheck()
            binding.tvAudioStatus.text = svc.audioManager.lastStatusMessage
            refreshTtsStatusLine()
            refreshGeminiLiveMcpStatus()
            rebuildEqBandSliders()
            refreshTripsSummary()
            maybeShowPendingTripSummary()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            adbStateJob?.cancel()
            cameraStatusJob?.cancel()
            cloudSyncStatusJob?.cancel()
            ttsStatusJob?.cancel()
            mcpAuditJob?.cancel()
            vehicleStateJob?.cancel()
            vehicleStateJob = null
            adbStateJob = null
            tripSummaryJob?.cancel()
            tripSummaryJob = null
            serviceForegroundNotified = false
            companionService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = AppPrefs(this)
        profileRepo = DriverProfileRepository(this)
        tripRepo = TripAndBatteryRepository(this, prefs)

        binding.tvHeaderSubtitle.text = "DiLink 3.0 · Firmware 13.1.32.2608 · Song Plus Companion v${BuildConfig.VERSION_NAME}"
        binding.tvExtrasLog.text = "Versão atual: v${BuildConfig.VERSION_NAME} · Song Plus DM-i DiLink 3.0"

        capturePanelThemeRoles()
        setupConfigTabs()
        setupShellNavigationAndFooter()
        applyCockpitTheme()

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        setupAdbAndHomeControls()
        setupInitialChecklist()
        setupThemeControls()
        setupProfileAndOverlayControls()
        setupAutomationControls()
        setupSplitControls()
        setupClimateControls()
        setupTripsAndCameraControls()
        setupConnectedAndExtrasControls()
        setupAudioControls()
        setupTtsControls()
        setupGeminiLiveAndMcpControls()
        setupDiagnosticsControls()

        syncUiFromPrefs()
        refreshPresetPillHighlights()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleSettingsBack()
            }
        })
        if (intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) != true) {
            HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.SETTINGS))
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) != true) {
            HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.SETTINGS))
        }
    }

    private fun handleSettingsBack() {
        persistTextFields()
        if (!HmiNavigator.navigateBack(this, HmiRoute(HmiNavDestination.SETTINGS))) {
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
        applyCockpitTheme()
        syncUiFromPrefs()
        refreshPresetPillHighlights()
        companionService?.let { svc ->
            if (!serviceForegroundNotified) {
                svc.onActivityForeground()
                serviceForegroundNotified = true
            }
            renderAdbState(svc.adbClient.connectionState.value)
            svc.requestAdbCheck()
            svc.audioManager.let {
                binding.tvAudioStatus.text = it.lastStatusMessage
                rebuildEqBandSliders()
            }
            maybeShowPendingTripSummary()
        }
        maybeShowBydAutostartReminder()
    }

    override fun onPause() {
        isResumed = false
        if (serviceForegroundNotified) {
            companionService?.onActivityBackground()
            serviceForegroundNotified = false
        }
        persistTextFields()
        super.onPause()
    }

    override fun onDestroy() {
        adbStateJob?.cancel()
        tripSummaryJob?.cancel()
        cameraStatusJob?.cancel()
        cloudSyncStatusJob?.cancel()
        ttsStatusJob?.cancel()
        mcpAuditJob?.cancel()
        vehicleStateJob?.cancel()
        if (serviceForegroundNotified) {
            companionService?.onActivityBackground()
            serviceForegroundNotified = false
        }
        persistTextFields()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun observePendingTripSummary() {
        val svc = companionService ?: return
        tripSummaryJob?.cancel()
        tripSummaryJob = lifecycleScope.launch {
            svc.tripTracker.pendingSummary.collect { record ->
                if (record != null && isResumed) {
                    maybeShowPendingTripSummary()
                }
            }
        }
    }

    private fun maybeShowPendingTripSummary() {
        val svc = companionService ?: return
        if (!isResumed || isFinishing || isDestroyed) return
        val record = svc.tripTracker.consumePendingSummary() ?: return
        TripDialogs.showTripSummaryDialog(
            activity = this,
            record = record,
            prefs = prefs,
            tripRepo = tripRepo,
            onOpenHistory = {
                TripDialogs.showConsumptionHistoryDialog(
                    activity = this,
                    prefs = prefs,
                    tripRepo = tripRepo,
                    onDataChanged = { refreshTripsSummary() }
                )
            },
            onDataChanged = { refreshTripsSummary() }
        )
    }

    private fun observeAdbState() {
        val svc = companionService ?: return
        adbStateJob?.cancel()
        renderAdbState(svc.adbClient.connectionState.value)
        adbStateJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.adbClient.connectionState.collectLatest { state ->
                    renderAdbState(state)
                }
            }
        }
    }

    private fun observeVehicleState() {
        val svc = companionService ?: return
        vehicleStateJob?.cancel()
        renderVehicleSnapshot(svc.stateStore.current)
        vehicleStateJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.stateStore.state.collectLatest { snapshot ->
                    renderVehicleSnapshot(snapshot)
                }
            }
        }
    }

    private fun activeProfileShortCode(): String {
        val profiles = profileRepo.loadAll()
        val active = profileRepo.getActive(prefs)
        val idx = profiles.indexOfFirst { it.id == active.id }.coerceAtLeast(0)
        return "P${idx + 1}"
    }

    private fun renderVehicleSnapshot(snapshot: VehicleSnapshot) {
        val profileCode = activeProfileShortCode()
        HmiShellController.renderOceanTopBar(
            topBar = binding.oceanSettingsHeader,
            active = HmiNavDestination.SETTINGS,
            snapshot = snapshot,
            profileShortCode = profileCode
        )
        HmiShellController.renderOceanFloatingDock(
            dock = binding.oceanConfigBottomDock,
            snapshot = snapshot,
            prefs = prefs
        )

        binding.obsidianTopBar.ivObsidianHeaderIcon.setImageResource(R.drawable.ic_tune)
        binding.obsidianTopBar.tvGreeting.text = "Configurações & Sistema"
        binding.obsidianTopBar.tvLiveMotionStatus.text =
            "${snapshot.gear} · DILINK 3.0 · FW 13.1.32.2608 · v${BuildConfig.VERSION_NAME}"
        HmiShellController.renderObsidianTopBar(
            topBar = binding.obsidianTopBar,
            active = HmiNavDestination.SETTINGS,
            snapshot = snapshot,
            profileShortCode = profileCode
        )

        val eqLabel = if (prefs.eqEnabled) "Bass EQ Ativo (${prefs.eqPreset})" else "Bass EQ Off"
        val climateLabel = if (snapshot.acOn) "Cabine ${snapshot.acTargetTempC}°C" else "Clima Off"
        HmiShellController.renderObsidianFooterBar(
            footer = binding.obsidianFooterBar,
            prefs = prefs,
            statusText = "$climateLabel · $eqLabel"
        )
    }

    private fun refreshDockEqHighlight() {
        renderVehicleSnapshot((companionService?.stateStore ?: localFallbackState).current)
    }

    private fun runDockVehicleAction(action: VehicleAction) {
        val svc = companionService
        if (svc == null) {
            toast("Serviço inicializando...")
            return
        }
        lifecycleScope.launch {
            val report = svc.vehicleController.executeAction(action)
            renderVehicleSnapshot(svc.stateStore.current)
            toast(report.summary)
        }
    }

    private fun showThemeSelectorDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showCockpitThemeDialog(
            context = this,
            prefs = prefs,
            anchorView = anchorView,
            onThemeSelected = { chosen ->
                applyCockpitTheme()
                syncUiFromPrefs()
                toast("Tema ativado: ${chosen.titlePt}")
            }
        )
    }

    private fun setupShellNavigationAndFooter() {
        val settingsRoute = HmiRoute(HmiNavDestination.SETTINGS)
        fun go(dest: HmiNavDestination) {
            persistTextFields()
            HmiNavigator.navigate(this, dest, fromRoute = settingsRoute)
        }

        val navCallbacks = HmiShellController.NavCallbacks(
            onCockpit = { go(HmiNavDestination.COCKPIT) },
            onWidgets = { go(HmiNavDestination.WIDGETS) },
            onClimate = { go(HmiNavDestination.CLIMATE) },
            onMap = { go(HmiNavDestination.MAP) },
            onSentry = { go(HmiNavDestination.SENTRY) },
            onSettings = { /* already on Settings */ },
            onCockpitLongPress = { showThemeSelectorDialog() },
            onCockpitLongPressAnchor = { anchor -> showThemeSelectorDialog(anchor) }
        )

        val onVoiceAction: () -> Unit = {
            val svc = companionService
            if (prefs.geminiLiveEnabled && svc != null) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    GeminiLiveDialog.show(this, svc.geminiLiveManager, svc.stateStore.state) { reason -> toast(reason) }
                } else {
                    recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            } else if (svc != null && prefs.ttsEnabled) {
                svc.ttsManager.speakPreview("Painel de configurações pronto", forceRefresh = false)
                toast("Voz PT-BR pronta · configure Gemini Live em Conectividade.")
            } else {
                selectConfigTab(1)
                toast("Configure a voz do carro ou ative o Gemini Live.")
            }
        }

        val topCallbacks = HmiShellController.TopBarCallbacks(
            nav = navCallbacks,
            onLeftPillClick = { selectConfigTab(4) },
            on12vSyncClick = {
                val svc = companionService
                if (svc != null) {
                    lifecycleScope.launch {
                        val r = svc.refreshLiveTelemetryNow(priority = true)
                        renderVehicleSnapshot(svc.stateStore.current)
                        toast("Telemetria: SoC ${r.socPercent ?: "--"}% · 12V ${"%.1f".format(ptBr, svc.stateStore.current.battery12vVolts)}V")
                    }
                } else {
                    toast("Serviço ainda inicializando...")
                }
            },
            onProfileClick = { showProfilePickerDialog() },
            onProfileAnchorClick = { anchor -> showProfilePickerDialog(anchor) },
            onVoiceClick = onVoiceAction,
            onVoiceLongClick = { showGeminiLiveConfigDialog() },
            onBackClick = { handleSettingsBack() }
        )

        val dockCallbacks = HmiShellController.DockCallbacks(
            onWindows = {
                VehicleQuickDialogs.showWindowsDialog(
                    this,
                    snapshot = (companionService?.stateStore ?: localFallbackState).current
                ) { action ->
                    runDockVehicleAction(action)
                }
            },
            onWindowsAnchor = { anchor ->
                VehicleQuickDialogs.showWindowsDialog(
                    this,
                    anchorView = anchor,
                    snapshot = (companionService?.stateStore ?: localFallbackState).current
                ) { action ->
                    runDockVehicleAction(action)
                }
            },
            onSunroof = {
                VehicleQuickDialogs.showSunroofDialog(
                    this,
                    snapshot = (companionService?.stateStore ?: localFallbackState).current
                ) { action ->
                    runDockVehicleAction(action)
                }
            },
            onSunroofAnchor = { anchor ->
                VehicleQuickDialogs.showSunroofDialog(
                    this,
                    anchorView = anchor,
                    snapshot = (companionService?.stateStore ?: localFallbackState).current
                ) { action ->
                    runDockVehicleAction(action)
                }
            },
            onTrunk = { runDockVehicleAction(VehicleAction.TRUNK_TOGGLE) },
            onLocks = {
                val locked = (companionService?.stateStore ?: localFallbackState).current.doorsLocked
                runDockVehicleAction(if (locked) VehicleAction.DOORS_UNLOCK else VehicleAction.DOORS_LOCK)
            },
            onWaze = {
                HmiUiUtils.launchPackageWithYoutubeFallback(this, "com.waze") {
                    toast("Waze não está instalado nesta central.")
                }
            },
            onYouTube = {
                HmiUiUtils.launchPackageWithYoutubeFallback(this, "app.revanced.android.youtube") {
                    toast("YouTube ReVanced não encontrado nesta central.")
                }
            },
            onToggleBassEq = {
                val next = !prefs.eqEnabled
                prefs.eqEnabled = next
                companionService?.audioManager?.setEnabled(next)
                isSyncingUi = true
                binding.switchEqEnabled.isChecked = next
                isSyncingUi = false
                refreshDockEqHighlight()
                toast(if (next) "Bass Booster & EQ ATIVO" else "Bass Booster & EQ DESATIVADO")
            },
            onBassEqLongClick = { selectConfigTab(1) },
            onSplit = {
                val svc = companionService
                if (svc == null) {
                    toast("Serviço ainda inicializando...")
                } else {
                    val modeLabel = br.com.songplus.companion.split.FreeformSplitManager.splitModeShortLabel(prefs.splitMode)
                    toast("Abrindo $modeLabel...")
                    lifecycleScope.launch {
                        val res = svc.splitManager.launchCustomSplit()
                        binding.tvSplitLog.text = res.message
                        binding.tvSplitLog.visibility = if (res.message.isBlank()) View.GONE else View.VISIBLE
                        toast(res.message.lines().firstOrNull().orEmpty().ifBlank { "Split concluído." })
                    }
                }
            },
            onSplitLongClick = {
                selectConfigTab(0)
                binding.btnSplitConfigureApps.performClick()
            },
            onOverlays = { showOverlaysPickerDialog(includeNavBarOptions = true) },
            onOverlaysAnchor = { anchor -> showOverlaysPickerDialog(includeNavBarOptions = true, anchorView = anchor) }
        )

        HmiShellController.bindOceanTopBar(binding.oceanSettingsHeader, topCallbacks)
        HmiShellController.bindOceanFloatingDock(binding.oceanConfigBottomDock, dockCallbacks)
        HmiShellController.bindObsidianTopBar(this, binding.obsidianTopBar, topCallbacks)
        HmiShellController.bindObsidianFooterBar(this, binding.obsidianFooterBar, dockCallbacks)
    }

    private fun renderAdbState(state: AdbConnectionState) {
        val p = palette()
        when (state) {
            is AdbConnectionState.Connected -> {
                binding.tvAdbStatus.text = "● Conectado (${state.host}:${state.port})"
                binding.tvAdbStatus.setTextColor(p.mint)
                binding.tvRailStatus.text = "ADB: OK (${state.host})\nFW: 13.1.32.2608"
                binding.tvRailStatus.setTextColor(p.mint)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Reconectar"
            }
            is AdbConnectionState.Connecting -> {
                binding.tvAdbStatus.text = "◌ Conectando (${state.host}:${state.port})..."
                binding.tvAdbStatus.setTextColor(p.cyan)
                binding.tvRailStatus.text = "ADB: conectando...\nFW: 13.1.32.2608"
                binding.tvRailStatus.setTextColor(p.cyan)
                binding.btnConnectAdb.isEnabled = false
                binding.btnConnectAdb.text = "Conectando..."
            }
            is AdbConnectionState.Error -> {
                binding.tvAdbStatus.text = "● Erro (${state.host}:${state.port}): ${state.message}"
                binding.tvAdbStatus.setTextColor(p.warning)
                binding.tvRailStatus.text = "ADB: erro\nFW: 13.1.32.2608"
                binding.tvRailStatus.setTextColor(p.warning)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Conectar agora"
            }
            is AdbConnectionState.Disconnected -> {
                val suffix = state.reason?.let { " · $it" }.orEmpty()
                binding.tvAdbStatus.text = "○ Desconectado (${state.host}:${state.port})$suffix"
                binding.tvAdbStatus.setTextColor(p.onSurfaceVariant)
                binding.tvRailStatus.text = "ADB: desconectado\nFW: 13.1.32.2608"
                binding.tvRailStatus.setTextColor(p.onSurfaceVariant)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Conectar agora"
            }
        }
        refreshSplitModeStatus()
        refreshInitialChecklist()
    }

    private fun persistTextFields() {
        // Text fields are persisted on change.
    }

    /**
     * Reloads EVERY control on the Settings screen from SharedPreferences so reopening
     * this singleTask Activity always reflects the exact saved values.
     */
    private fun syncUiFromPrefs() {
        isSyncingUi = true
        try {
            binding.switchHomeInterceptor.isChecked = prefs.homeButtonInterceptEnabled
            val a11yActive = SongPlusAccessibilityService.isEnabledInSettings(this)
            binding.btnEnableHomeAdb.text = if (a11yActive) "Casa Ativa ✓" else "Ativar Casa"

            binding.switchAutoOpenCockpit.isChecked = prefs.autoOpenCockpitOnBoot
            binding.switchCustomNavBar.isChecked = prefs.customNavBarEnabled
            binding.switchHideSystemNavBar.isChecked = prefs.hideSystemNavBarViaAdb
            binding.switchHideSystemNavBar.isEnabled = prefs.customNavBarEnabled
            binding.switchHideSystemNavBar.alpha = if (prefs.customNavBarEnabled) 1f else 0.45f
            refreshHomeAndNavStatus()
            refreshThemeSelectionUi()

            binding.switchAutoContext.isChecked = prefs.autoSwitchContext
            binding.switchEco.isChecked = prefs.ecoModeEnabled
            binding.switchHighRegen.isChecked = prefs.highRegenEnabled
            binding.switchOnlyPark.isChecked = prefs.applyOnlyInPark
            binding.switchAutoBoot.isChecked = prefs.autoApplyOnBoot
            binding.switchSplitResizeHandle.isChecked = prefs.splitResizeHandleEnabled
            binding.switchSplitAutoBoot.isChecked = prefs.autoLaunchSplitOnBoot
            binding.switchSplitReverseFullscreen.isChecked = prefs.splitAutoFullscreenOnReverse

            binding.switchHotDayStart.isChecked = prefs.hotDayStartEnabled
            binding.switchSeatAuto.isChecked = prefs.seatAutoTempEnabled
            binding.switchKeepWifiOn.isChecked = prefs.keepWifiOn

            binding.switchAutoTripTracking.isChecked = prefs.autoTripTrackingEnabled
            binding.switchShowTripSummaryOnPark.isChecked = prefs.showTripSummaryOnPark
            binding.switchRouteTracking.isChecked = prefs.routeTrackingEnabled

            binding.switchDashcam.isChecked = prefs.dashcamEnabled

            binding.switchWebServer.isChecked = prefs.webServerEnabled
            binding.switchCloudSync.isChecked = prefs.cloudSyncEnabled
            binding.switchMqtt.isChecked = prefs.mqttEnabled
            binding.switchTelegram.isChecked = prefs.telegramAlertsEnabled
            binding.switchProximity.isChecked = prefs.proximityEnabled

            binding.switchEqEnabled.isChecked = prefs.eqEnabled
            binding.seekBassBoost.progress = prefs.bassBoostStrength
            binding.seekLoudness.progress = prefs.loudnessGainMb
            binding.tvBassLevel.text = "Bass Boost: ${prefs.bassBoostStrength / 10}%"
            binding.tvLoudnessLevel.text =
                "Ganho de Volume (Loudness): ${"%.1f".format(prefs.loudnessGainMb / 100.0)} dB"
            rebuildEqBandSliders()

            binding.switchTtsEnabled.isChecked = prefs.ttsEnabled
            binding.switchTtsCache.isChecked = prefs.ttsCacheEnabled
            binding.switchTtsFallbackAndroid.isChecked = prefs.ttsFallbackAndroid
            binding.switchTtsOnlySuccess.isChecked = prefs.ttsSpeakOnlyOnSuccess
            if (binding.etGeminiApiKey.text?.toString() != prefs.geminiApiKey && !binding.etGeminiApiKey.hasFocus()) {
                binding.etGeminiApiKey.setText(prefs.geminiApiKey)
            }
            binding.btnTtsModel.text = "Modelo: ${prefs.geminiTtsModel}"
            binding.btnTtsVoice.text = "Voz: ${prefs.geminiTtsVoice}"
            refreshTtsStatusLine()

            binding.switchGeminiLiveEnabled.isChecked = prefs.geminiLiveEnabled
            binding.switchGeminiLiveFallbackOffline.isChecked = prefs.geminiLiveFallbackOffline
            binding.switchMcpRequireConfirmation.isChecked = prefs.mcpRequireSensitiveConfirmation
            binding.switchMcpHttpEnabled.isChecked = prefs.mcpHttpEnabled
            refreshGeminiLiveMcpStatus()

            refreshProfileInfo()
            refreshTripsSummary()
            refreshSplitModeStatus()
            refreshConnectivityTiles()
            refreshPresetPillHighlights()
            renderVehicleSnapshot((companionService?.stateStore ?: localFallbackState).current)
        } finally {
            isSyncingUi = false
        }
    }

    private fun setupAdbAndHomeControls() {
        binding.btnConnectAdb.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val res = svc.requestAdbConnectNow()
                if (res.isFailure) {
                    toast("Erro ADB: ${res.exceptionOrNull()?.message ?: "verifique a depuração no carro"}")
                } else {
                    toast("Conectado ao carro (${prefs.adbHost}:${prefs.adbPort})")
                }
            }
        }

        binding.btnEditCommands.setOnClickListener {
            showEditCommandsDialog()
        }

        binding.switchHomeInterceptor.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.homeButtonInterceptEnabled = checked
            if (checked) {
                prefs.autoOpenCockpitOnBoot = true
                prefs.pauseHomeInterceptUntilMs = 0L
            }
            isSyncingUi = true
            binding.switchAutoOpenCockpit.isChecked = prefs.autoOpenCockpitOnBoot
            isSyncingUi = false
            refreshHomeAndNavStatus()
            if (checked && !SongPlusAccessibilityService.isEnabledInSettings(this)) {
                toast("Toque em 'Ativar Casa (1 toque)' para habilitar o serviço de Acessibilidade.")
            } else {
                toast(if (checked) "Botão Casa (Home) abre Song Plus: ATIVO" else "Botão Casa (Home): DESATIVADO")
            }
        }

        binding.btnEnableHomeAdb.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                openAccessibilitySettingsFallback()
                return@setOnClickListener
            }
            toast("Habilitando botão Casa via Acessibilidade ADB...")
            lifecycleScope.launch {
                val (ok, msg) = svc.enableHomeAccessibilityViaAdb()
                syncUiFromPrefs()
                toast(msg)
                if (!ok) {
                    openAccessibilitySettingsFallback()
                }
            }
        }

        binding.btnSetOfficialHome.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                launchDefaultHomeChooser()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val result = svc.setAsOfficialHomeViaAdb()
                toast(result.summary)
                syncUiFromPrefs()
                if (result.needsManualChooser) {
                    launchDefaultHomeChooser()
                }
            }
        }

        binding.btnRestoreBydHome.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                prefs.officialHomeEnabled = false
                prefs.homeButtonInterceptEnabled = false
                prefs.autoOpenCockpitOnBoot = false
                prefs.pauseHomeInterceptUntilMs = System.currentTimeMillis() + 30_000L
                syncUiFromPrefs()
                toast("Home original da BYD restaurada.")
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val result = svc.restoreStockBydHomeViaAdb()
                toast(result.summary)
                syncUiFromPrefs()
            }
        }

        binding.switchAutoOpenCockpit.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.autoOpenCockpitOnBoot = checked
            refreshHomeAndNavStatus()
            val msg = when {
                checked && prefs.autoLaunchSplitOnBoot ->
                    "Auto-abrir ativo (no boot o Split tem prioridade enquanto 'Abrir split no boot' estiver ligado)."
                checked ->
                    "Cockpit abrirá automaticamente ao ligar ou acordar a multimídia."
                else ->
                    "Abertura automática do Cockpit desativada."
            }
            toast(msg)
        }

        binding.btnOpenBydAutostart.setOnClickListener {
            openBydAutostartSettings()
        }

        binding.switchCustomNavBar.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            binding.switchHideSystemNavBar.isEnabled = checked
            binding.switchHideSystemNavBar.alpha = if (checked) 1f else 0.45f
            val svc = companionService
            if (svc == null) {
                prefs.customNavBarEnabled = checked
                SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
                refreshHomeAndNavStatus()
                return@setOnCheckedChangeListener
            }
            lifecycleScope.launch {
                val (ok, msg) = svc.setCustomNavBarEnabled(checked)
                SystemNavBarController.applyActivityBottomBarInsets(this@MainActivity, binding.root, prefs)
                refreshHomeAndNavStatus()
                toast(msg)
                if (checked && !ok) {
                    openAccessibilitySettingsFallback()
                }
            }
        }

        binding.switchHideSystemNavBar.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.hideSystemNavBarViaAdb = checked
            companionService?.syncCustomNavBar(applySystemHide = true)
            refreshHomeAndNavStatus()
            toast(
                if (checked) "Barra original do Android será oculta via ADB."
                else "Barra original do Android mantida (apenas sobreposição)."
            )
        }

        binding.btnCustomizeNavBar.setOnClickListener {
            val svc = companionService
            val repo = svc?.navBarRepo ?: br.com.songplus.companion.data.NavBarRepository(this)
            NavBarConfigDialog.show(this, prefs, repo) {
                svc?.syncCustomNavBar(applySystemHide = true)
                SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
                refreshHomeAndNavStatus()
            }
        }

        binding.btnRestoreAndroidNavBar.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val (_, msg) = svc.restoreAndroidNavBarViaAdb()
                isSyncingUi = true
                binding.switchCustomNavBar.isChecked = false
                isSyncingUi = false
                SystemNavBarController.applyActivityBottomBarInsets(this@MainActivity, binding.root, prefs)
                refreshHomeAndNavStatus()
                toast(msg)
            }
        }
    }

    private fun openBydAutostartSettings() {
        BydAutoStartManager.markReminded(this, prefs)
        val openedByd = BydAutoStartManager.open(this)
        refreshHomeAndNavStatus()
        if (openedByd) {
            toast("Deixe Song Plus em DESL (permitido) em 'Desativar Inicialização Automática'.")
        } else {
            toast("Tela BYD indisponível — abrimos as informações do app no Android.")
        }
    }

    private fun maybeShowBydAutostartReminder() {
        if (bydAutostartDialogShownThisSession) return
        if (!BydAutoStartManager.hasAnyBootFeatureEnabled(prefs)) return
        if (!BydAutoStartManager.shouldRemind(this, prefs)) return
        bydAutostartDialogShownThisSession = true
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Inicialização Automática BYD",
            subtitle = "Recomendado após instalar ou atualizar o APK",
            message = "Na central BYD DiLink, a lista 'Desativar Inicialização Automática' é vinculada ao diretório do APK e volta a bloquear o app após atualizações.\n\nO interruptor é invertido: deixe Song Plus Companion em DESL (desligado) para PERMITIR que ele inicie sozinho ao ligar o carro.",
            positiveText = "Abrir Tela BYD",
            negativeText = "Agora não",
            onNegative = {
                BydAutoStartManager.markReminded(this, prefs)
                refreshHomeAndNavStatus()
            },
            onPositive = {
                openBydAutostartSettings()
            }
        )
    }

    private fun launchDefaultHomeChooser() {
        runCatching {
            startActivity(OfficialHomeManager.createRequestDefaultHomeIntent(this))
        }.onFailure {
            openAccessibilitySettingsFallback()
        }
    }

    private fun refreshHomeAndNavStatus() {
        val isOfficial = OfficialHomeManager.isOfficialHome(this)
        val currentPkg = OfficialHomeManager.getCurrentDefaultHomePackage(this) ?: "com.byd.wallpaperhome"
        val homeLabel = when {
            isOfficial -> "Song Plus ATIVA (Acessibilidade)"
            prefs.officialHomeEnabled || prefs.homeButtonInterceptEnabled -> "Aguardando Acessibilidade"
            else -> "Original BYD ($currentPkg)"
        }
        val a11yLabel = when {
            SongPlusAccessibilityService.isServiceRunning() -> "rodando"
            SongPlusAccessibilityService.isEnabledInSettings(this) -> "ativada"
            else -> "desativada"
        }
        val barLabel = companionService?.customNavBarOverlay?.getStatusLabel()
            ?: if (prefs.customNavBarEnabled) "Ativa (aguardando serviço)" else "Desativada"
        val autoOpenLabel = if (prefs.autoOpenCockpitOnBoot) "ativada" else "desativada"
        val autostartBydLabel = when {
            !BydAutoStartManager.isAvailable(this) -> "indisponível"
            BydAutoStartManager.shouldRemind(this, prefs) -> "revisar (pós-update)"
            else -> "verificado"
        }
        val anchorLabel = if (BydAutoStartManager.isNotificationListenerGranted(this)) "ativo" else "off"
        binding.tvHomeAndNavStatus.text =
            "Home: $homeLabel · Acessibilidade: $a11yLabel\n" +
                "Auto-abrir ao ligar: $autoOpenLabel · Autostart BYD: $autostartBydLabel · Âncora boot: $anchorLabel\n" +
                "Barra inferior: $barLabel (${prefs.systemNavBarHideMode})"
        refreshInitialChecklist()
    }

    private fun setupInitialChecklist() {
        binding.btnRefreshChecklist.setOnClickListener {
            companionService?.requestAdbCheck()
            refreshInitialChecklist()
            toast("Status do checklist atualizado.")
        }
        binding.rowCheckAdb.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                selectConfigTab(3)
                toast("Serviço inicializando — verifique a aba Diagnóstico.")
                return@setOnClickListener
            }
            if (svc.adbClient.isConnected()) {
                selectConfigTab(3)
                toast("ADB Local já conectado ✓")
            } else {
                lifecycleScope.launch {
                    val res = svc.requestAdbConnectNow()
                    refreshInitialChecklist()
                    if (res.isFailure) {
                        toast("Erro ADB: ${res.exceptionOrNull()?.message ?: "verifique a depuração no carro"}")
                    } else {
                        toast("ADB Local conectado (${prefs.adbHost}:${prefs.adbPort}) ✓")
                    }
                }
            }
        }
        binding.rowCheckA11y.setOnClickListener {
            binding.btnEnableHomeAdb.performClick()
        }
        binding.rowCheckWazeNotif.setOnClickListener {
            openNotificationListenerSettings()
        }
        binding.rowCheckAutoStart.setOnClickListener {
            openBydAutostartSettings()
        }
        binding.rowCheckMobilePair.setOnClickListener {
            selectConfigTab(2)
            toast("Configure Web/Túnel/Nuvem e toque em Copiar Link de Pareamento.")
        }
        refreshInitialChecklist()
    }

    private fun refreshInitialChecklist() {
        val p = palette()
        val adbOk = companionService?.adbClient?.isConnected() == true
        val a11yOk = SongPlusAccessibilityService.isEnabledInSettings(this) ||
            SongPlusAccessibilityService.isServiceRunning()
        val wazeNotifOk = BydAutoStartManager.isNotificationListenerGranted(this)
        val autostartAvail = BydAutoStartManager.isAvailable(this)
        val autostartNeedsReview = autostartAvail && BydAutoStartManager.shouldRemind(this, prefs)
        val autostartOk = autostartAvail && !autostartNeedsReview
        val mobilePairOk = (prefs.webServerEnabled && prefs.webTunnelUrl.isNotBlank()) ||
            (prefs.cloudSyncEnabled && prefs.cloudSyncUrl.isNotBlank()) ||
            prefs.webServerEnabled

        fun paint(tv: TextView, label: String, color: Int) {
            tv.text = label
            tv.setTextColor(color)
        }

        paint(binding.tvCheckAdbStatus, if (adbOk) "OK ✓" else "CONECTAR", if (adbOk) p.mint else p.warning)
        paint(binding.tvCheckA11yStatus, if (a11yOk) "OK ✓" else "ATIVAR", if (a11yOk) p.mint else p.warning)
        paint(binding.tvCheckWazeNotifStatus, if (wazeNotifOk) "OK ✓" else "ATIVAR", if (wazeNotifOk) p.mint else p.cyan)
        paint(
            binding.tvCheckAutoStartStatus,
            when {
                !autostartAvail -> "N/D"
                autostartNeedsReview -> "REVISAR"
                else -> "OK ✓"
            },
            when {
                !autostartAvail -> p.onSurfaceVariant
                autostartNeedsReview -> p.warning
                else -> p.mint
            }
        )
        paint(
            binding.tvCheckMobilePairStatus,
            if (mobilePairOk) "ATIVO ✓" else "CONFIGURAR",
            if (mobilePairOk) p.mint else p.cyan
        )

        val doneCount = listOf(adbOk, a11yOk, wazeNotifOk, autostartOk, mobilePairOk).count { it }
        binding.tvChecklistProgress.text = "$doneCount/5 passos prontos · Toque em qualquer item para configurar (sem category.HOME)"
    }

    private fun openNotificationListenerSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }.onFailure {
            toast("Abra Configurações > Apps > Acesso especial > Acesso às notificações.")
        }
    }

    private fun openAccessibilitySettingsFallback() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            toast("Abra Configurações > Acessibilidade e ative 'Song Plus Companion'.")
        }
    }

    private fun showEditCommandsDialog() {
        val p = palette()
        val actions = listOf("PARK_CHECK" to "Verificar marcha P (Park)") +
            VehicleAction.entries.map { it.key to it.label }
        val options = actions.map { (key, label) ->
            val hasCmd = prefs.getCommand(key).isNotBlank()
            ObsidianDialogs.Option(
                title = label,
                subtitle = key,
                badge = if (hasCmd) "CALIBRADO" else null,
                badgeColor = p.mint,
                selected = hasCmd
            )
        }

        ObsidianDialogs.showOptionList(
            context = this,
            title = "Calibrar Comandos",
            subtitle = "Firmware DiLink 3.0 · 13.1.32.2608",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            val (key, label) = actions[which]
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val input = ObsidianDialogs.styledInput(
                context = this,
                hint = "Ex: settings put system ... ou service call ...",
                initialText = prefs.getCommand(key)
            )
            container.addView(ObsidianDialogs.styledLabel(this, "COMANDO SHELL / SERVICE ($key)"))
            container.addView(input)
            ObsidianDialogs.showCustom(
                context = this,
                title = label,
                subtitle = "Chave: $key",
                content = container,
                positiveText = "Salvar",
                negativeText = "Cancelar",
                widthFraction = 0.56f,
                maxWidthDp = 620
            ) {
                prefs.setCommand(key, input.text.toString())
                toast("Comando '$key' salvo!")
            }
        }
    }

    private fun showProfilePickerDialog(anchorView: View? = null) {
        VehicleQuickDialogs.showDriverProfileDialog(
            context = this,
            scope = lifecycleScope,
            prefs = prefs,
            profileRepo = profileRepo,
            companionService = companionService,
            anchorView = anchorView
        ) { _, summary ->
            syncUiFromPrefs()
            if (!summary.isNullOrBlank()) toast(summary)
        }
    }

    private fun setupThemeControls() {
        binding.cardThemeOcean.setOnClickListener {
            prefs.cockpitTheme = CockpitTheme.OCEAN_SPATIAL.key
            applyCockpitTheme()
            syncUiFromPrefs()
            toast("Tema ativado: ${CockpitTheme.OCEAN_SPATIAL.titlePt} (padrão)")
        }
        binding.cardThemeObsidian.setOnClickListener {
            prefs.cockpitTheme = CockpitTheme.OBSIDIAN_DETAILED.key
            applyCockpitTheme()
            syncUiFromPrefs()
            toast("Tema ativado: ${CockpitTheme.OBSIDIAN_DETAILED.titlePt} (secundário)")
        }
        refreshThemeSelectionUi()
    }

    private fun refreshThemeSelectionUi() {
        val active = prefs.activeCockpitTheme
        val isOcean = active == CockpitTheme.OCEAN_SPATIAL

        if (isOcean) {
            binding.cardThemeOcean.setBackgroundResource(R.drawable.bg_ocean_theme_card_selected)
            binding.cardThemeObsidian.setBackgroundResource(R.drawable.bg_ocean_input)
            binding.tvActiveThemeBadge.setTextColor(ObsidianTokens.OCEAN_CYAN)
            binding.tvActiveThemeBadge.setBackgroundResource(R.drawable.bg_ocean_badge_cyan)
            binding.tvThemeOceanBadge.setBackgroundResource(R.drawable.bg_ocean_badge_cyan)
            binding.tvThemeOceanBadge.setTextColor(ObsidianTokens.OCEAN_CYAN)
            binding.tvThemeObsidianBadge.setBackgroundResource(R.drawable.bg_ocean_badge_mint)
            binding.tvThemeObsidianBadge.setTextColor(ObsidianTokens.OCEAN_MINT)
        } else {
            binding.cardThemeOcean.setBackgroundResource(R.drawable.bg_input_obsidian)
            binding.cardThemeObsidian.setBackgroundResource(R.drawable.bg_obsidian_card_selected)
            binding.tvActiveThemeBadge.setTextColor(ObsidianTokens.PRIMARY)
            binding.tvActiveThemeBadge.setBackgroundResource(R.drawable.bg_badge_glass)
            binding.tvThemeOceanBadge.setBackgroundResource(R.drawable.bg_badge_glass)
            binding.tvThemeOceanBadge.setTextColor(ObsidianTokens.EV_CYAN)
            binding.tvThemeObsidianBadge.setBackgroundResource(R.drawable.bg_badge_glass)
            binding.tvThemeObsidianBadge.setTextColor(ObsidianTokens.PRIMARY)
        }

        binding.tvThemeOceanBadge.text = if (isOcean) "PADRÃO · ATIVO" else "PADRÃO"
        binding.tvThemeObsidianBadge.text = if (!isOcean) "SECUNDÁRIO · ATIVO" else "SECUNDÁRIO"
        binding.tvActiveThemeBadge.text = "ATIVO: ${active.titlePt.uppercase(ptBr)}"
    }

    private fun showOverlaysPickerDialog(includeNavBarOptions: Boolean, anchorView: View? = null) {
        VehicleQuickDialogs.showOverlaysDialog(
            activity = this,
            rootView = binding.root,
            scope = lifecycleScope,
            prefs = prefs,
            companionService = companionService,
            includeNavBarOptions = includeNavBarOptions,
            anchorView = anchorView
        ) { msg ->
            syncUiFromPrefs()
            if (!msg.isNullOrBlank()) toast(msg)
        }
    }

    private fun setupProfileAndOverlayControls() {
        binding.switchAutoContext.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoSwitchContext = checked
        }

        binding.btnSwitchProfile.setOnClickListener { view ->
            showProfilePickerDialog(view)
        }

        binding.btnManageOverlays.setOnClickListener { view ->
            showOverlaysPickerDialog(includeNavBarOptions = false, anchorView = view)
        }
    }

    private fun refreshProfileInfo() {
        val active = profileRepo.getActive(prefs)
        val profileCode = activeProfileShortCode()
        binding.oceanSettingsHeader.btnOceanProfilePill.text = profileCode
        binding.obsidianTopBar.btnProfilePill.text = "$profileCode ▾"
        binding.tvActiveProfileInfo.text =
            "Ativo: ${active.name} (${active.driveMode} · ${if (active.highRegen) "Regen Alto" else "Regen Padrão"})"
    }

    private fun setupAutomationControls() {
        binding.switchEco.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.ecoModeEnabled = checked
            if (checked) prefs.driveMode = "Eco"
            companionService?.stateStore?.update { it.copy(driveMode = prefs.driveMode) }
            refreshPresetPillHighlights()
        }
        binding.switchHighRegen.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.highRegenEnabled = checked
            companionService?.stateStore?.update { it.copy(highRegen = checked) }
        }
        binding.switchOnlyPark.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.applyOnlyInPark = checked
        }
        binding.switchAutoBoot.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoApplyOnBoot = checked
        }

        fun applyQuickAction(action: VehicleAction, onSaved: () -> Unit) {
            onSaved()
            refreshPresetPillHighlights()
            val svc = companionService
            if (svc != null) {
                lifecycleScope.launch {
                    val report = svc.vehicleController.executeAction(action)
                    binding.tvAutomationLog.text = report.summary
                }
            } else {
                binding.tvAutomationLog.text = "${action.label}: salvo nas preferências."
            }
        }

        // 1 - Sistema de faixa & assistência (Off / Avisos / Manutenção + Normal / Sport)
        binding.btnCfgLaneOff.setOnClickListener {
            applyQuickAction(VehicleAction.LKA_OFF) { prefs.laneAssistMode = "Off" }
        }
        binding.btnCfgLaneWarn.setOnClickListener {
            applyQuickAction(VehicleAction.LANE_ASSIST_WARNING) { prefs.laneAssistMode = "Avisos" }
        }
        binding.btnCfgLaneKeep.setOnClickListener {
            applyQuickAction(VehicleAction.LANE_ASSIST_KEEP) { prefs.laneAssistMode = "Manutencao" }
        }
        binding.btnCfgLaneNormal.setOnClickListener {
            applyQuickAction(VehicleAction.LANE_ASSIST_NORMAL) { prefs.laneAssistFeel = "Normal" }
        }
        binding.btnCfgLaneSport.setOnClickListener {
            applyQuickAction(VehicleAction.LANE_ASSIST_SPORT) { prefs.laneAssistFeel = "Sport" }
        }

        // 2 - Sistema de Freio (Normal / Sport)
        binding.btnCfgBrakeNormal.setOnClickListener {
            applyQuickAction(VehicleAction.BRAKE_COMFORT) { prefs.brakeFeel = "Normal" }
        }
        binding.btnCfgBrakeSport.setOnClickListener {
            applyQuickAction(VehicleAction.BRAKE_SPORT) { prefs.brakeFeel = "Sport" }
        }

        // 3 - Sistema de modo (Eco / Normal / Sport)
        binding.btnCfgModeEco.setOnClickListener {
            applyQuickAction(VehicleAction.DRIVE_MODE_ECO) {
                prefs.driveMode = "Eco"
                prefs.ecoModeEnabled = true
                isSyncingUi = true
                binding.switchEco.isChecked = true
                isSyncingUi = false
            }
        }
        binding.btnCfgModeNormal.setOnClickListener {
            applyQuickAction(VehicleAction.DRIVE_MODE_NORMAL) {
                prefs.driveMode = "Normal"
                prefs.ecoModeEnabled = false
                isSyncingUi = true
                binding.switchEco.isChecked = false
                isSyncingUi = false
            }
        }
        binding.btnCfgModeSport.setOnClickListener {
            applyQuickAction(VehicleAction.DRIVE_MODE_SPORT) {
                prefs.driveMode = "Sport"
                prefs.ecoModeEnabled = false
                isSyncingUi = true
                binding.switchEco.isChecked = false
                isSyncingUi = false
            }
        }
        binding.btnCfgModeSnow.setOnClickListener {
            applyQuickAction(VehicleAction.DRIVE_MODE_SNOW) {
                prefs.driveMode = "Neve"
                prefs.ecoModeEnabled = false
                isSyncingUi = true
                binding.switchEco.isChecked = false
                isSyncingUi = false
            }
        }

        binding.btnApplyAutomation.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            binding.tvAutomationLog.text = "Aplicando automações..."
            lifecycleScope.launch {
                val report = svc.vehicleController.applyStartupAutomations()
                binding.tvAutomationLog.text = report.summary
            }
        }
    }

    private fun setupSplitControls() {
        fun selectSplitMode(mode: String) {
            prefs.splitMode = mode
            refreshPresetPillHighlights()
            refreshSplitModeStatus()
            toast("Modo Split salvo: ${br.com.songplus.companion.split.FreeformSplitManager.splitModeShortLabel(mode)}")
        }

        binding.btnCfgSplitNative.setOnClickListener {
            selectSplitMode(br.com.songplus.companion.split.FreeformSplitManager.MODE_NATIVE)
        }
        binding.btnCfgSplitOverlay.setOnClickListener {
            selectSplitMode(br.com.songplus.companion.split.FreeformSplitManager.MODE_OVERLAY)
        }
        binding.btnCfgSplitFreeform.setOnClickListener {
            selectSplitMode(br.com.songplus.companion.split.FreeformSplitManager.MODE_FREEFORM)
        }

        binding.switchSplitResizeHandle.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.splitResizeHandleEnabled = checked
            companionService?.syncSplitResizeOverlay()
            toast(if (checked) "Alça de redimensionamento: ATIVADA" else "Alça de redimensionamento: DESATIVADA")
        }

        binding.switchSplitAutoBoot.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoLaunchSplitOnBoot = checked
        }

        binding.switchSplitReverseFullscreen.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.splitAutoFullscreenOnReverse = checked
        }

        binding.btnSplitCloseNow.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                toast("Serviço ainda inicializando...")
                return@setOnClickListener
            }
            binding.tvSplitLog.text = "Fechando Split..."
            binding.tvSplitLog.visibility = View.VISIBLE
            lifecycleScope.launch {
                val res = svc.splitManager.exitSplit()
                binding.tvSplitLog.text = res.message
                binding.tvSplitLog.visibility = if (res.message.isBlank()) View.GONE else View.VISIBLE
                toast(res.message.lines().firstOrNull().orEmpty().ifBlank { "Split fechado." })
            }
        }

        binding.btnSplitTestNow.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                toast("Serviço ainda inicializando...")
                return@setOnClickListener
            }
            val modeLabel = br.com.songplus.companion.split.FreeformSplitManager.splitModeShortLabel(prefs.splitMode)
            binding.tvSplitLog.text = "Abrindo $modeLabel..."
            binding.tvSplitLog.visibility = View.VISIBLE
            lifecycleScope.launch {
                val res = svc.splitManager.launchCustomSplit()
                binding.tvSplitLog.text = res.message
                binding.tvSplitLog.visibility = if (res.message.isBlank()) View.GONE else View.VISIBLE
                toast(res.message.lines().firstOrNull().orEmpty().ifBlank { "Split concluído." })
            }
        }

        binding.btnSplitConfigureApps.setOnClickListener {
            val repo = companionService?.splitPresetRepo ?: br.com.songplus.companion.data.SplitPresetRepository(this)
            SplitDialogs.showSplitComposerDialog(
                context = this,
                prefs = prefs,
                splitPresetRepo = repo,
                isSplitActive = companionService?.splitManager?.hasActiveOrSuspendedSplit == true,
                onExitSplit = {
                    val svc = companionService ?: return@showSplitComposerDialog
                    lifecycleScope.launch {
                        val res = svc.splitManager.exitSplit()
                        binding.tvSplitLog.text = res.message
                        binding.tvSplitLog.visibility = if (res.message.isBlank()) View.GONE else View.VISIBLE
                        toast(res.message.lines().firstOrNull().orEmpty())
                    }
                }
            ) { pkg1, pkg2, ratio, orientation ->
                prefs.app1Package = pkg1
                prefs.app2Package = pkg2
                prefs.splitRatioPercent = ratio
                prefs.splitOrientation = orientation
                refreshSplitModeStatus()
                refreshPresetPillHighlights()
                val svc = companionService ?: return@showSplitComposerDialog
                binding.tvSplitLog.text = "Abrindo Split..."
                binding.tvSplitLog.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val res = svc.splitManager.launchCustomSplit(
                        app1Pkg = pkg1,
                        app2Pkg = pkg2,
                        ratioPercent = ratio,
                        orientation = orientation
                    )
                    binding.tvSplitLog.text = res.message
                    binding.tvSplitLog.visibility = if (res.message.isBlank()) View.GONE else View.VISIBLE
                    toast(res.message.lines().firstOrNull().orEmpty())
                }
            }
        }

        binding.btnSplitDimensions.setOnClickListener {
            SplitDialogs.showCustomDimensionsDialog(
                context = this,
                prefs = prefs
            ) {
                refreshSplitModeStatus()
                toast("Dimensões do Split salvas!")
            }
        }

        binding.btnSplitGrantOverlay.setOnClickListener {
            if (runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)) {
                toast("Permissão 'Sobrepor a outros apps' já está ativa ✓")
                refreshSplitModeStatus()
                return@setOnClickListener
            }
            val svc = companionService
            if (svc != null && svc.adbClient.isConnected()) {
                lifecycleScope.launch {
                    svc.adbClient.shell("appops set $packageName SYSTEM_ALERT_WINDOW allow", prefs.adbHost, prefs.adbPort)
                    refreshSplitModeStatus()
                    if (runCatching { Settings.canDrawOverlays(this@MainActivity) }.getOrDefault(false)) {
                        toast("Permissão 'Sobrepor a outros apps' concedida via ADB ✓")
                    } else {
                        openOverlayPermissionSettings()
                    }
                }
            } else {
                openOverlayPermissionSettings()
            }
        }
    }

    private fun openOverlayPermissionSettings() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        }.onFailure {
            toast("Abra Configurações > Apps > Song Plus Companion > Sobrepor a outros apps.")
        }
    }

    private fun refreshSplitModeStatus() {
        val mode = prefs.splitMode
        val desc = br.com.songplus.companion.split.FreeformSplitManager.splitModeDescription(mode)
        val a11yOk = SongPlusAccessibilityService.isServiceRunning() || SongPlusAccessibilityService.isEnabledInSettings(this)
        val adbOk = companionService?.adbClient?.isConnected() == true
        val overlayOk = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)
        val app1 = br.com.songplus.companion.split.InstalledAppsCatalog.getAppLabel(this, prefs.app1Package)
        val app2 = br.com.songplus.companion.split.InstalledAppsCatalog.getAppLabel(this, prefs.app2Package)

        binding.tvSplitEngineBadge.text = when (mode) {
            br.com.songplus.companion.split.FreeformSplitManager.MODE_NATIVE -> "SPLIT NATIVO"
            br.com.songplus.companion.split.FreeformSplitManager.MODE_OVERLAY -> "SOBREPOR APPS"
            else -> "ADB MODE 5"
        }
        binding.tvSplitAutoBootSubtitle.text = "Inicia $app1 + $app2 no boot"

        val prereq = when (mode) {
            br.com.songplus.companion.split.FreeformSplitManager.MODE_NATIVE ->
                "Acessibilidade: ${if (a11yOk) "OK ✓" else "desativada"} · ADB: ${if (adbOk) "conectado ✓" else "desconectado"}"
            br.com.songplus.companion.split.FreeformSplitManager.MODE_OVERLAY ->
                "Permissão Sobrepor Apps: ${if (overlayOk) "OK ✓" else "pendente"} · ADB: opcional"
            else ->
                "ADB local: ${if (adbOk) "conectado ✓" else "desconectado"} · Janelas Livres (modo 5)"
        }
        binding.tvSplitModeStatus.text =
            "$desc\nApps: $app1 + $app2 (${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}%) · $prereq"
    }

    private fun setupClimateControls() {
        binding.switchHotDayStart.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.hotDayStartEnabled = checked
        }
        binding.switchSeatAuto.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.seatAutoTempEnabled = checked
        }
        binding.switchKeepWifiOn.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.keepWifiOn = checked
        }

        binding.btnRunHotDay.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val r = svc.vehicleController.runHotDayStart(svc.stateStore.current.outsideTempC)
                toast(r.summary)
            }
        }
        binding.btnWifiOnNow.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val r = svc.vehicleController.ensureWifiEnabled()
                toast(if (r.isSuccess) "Wi-Fi reativado via ADB" else "Erro Wi-Fi: ${r.error}")
            }
        }
    }

    private fun setupTripsAndCameraControls() {
        binding.switchAutoTripTracking.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoTripTrackingEnabled = checked
        }
        binding.switchShowTripSummaryOnPark.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.showTripSummaryOnPark = checked
        }
        binding.switchRouteTracking.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            val tracker = companionService?.routeTracker
            if (checked) {
                if (tracker != null && tracker.hasLocationPermission()) {
                    val (_, msg) = tracker.startTracking()
                    toast(msg)
                } else {
                    prefs.routeTrackingEnabled = true
                    toast("Abra o Mapa para conceder a permissão de GPS.")
                    HmiNavigator.navigate(this, HmiNavDestination.MAP, fromRoute = HmiRoute(HmiNavDestination.SETTINGS))
                }
            } else {
                val saved = tracker?.stopTracking(save = true)
                prefs.routeTrackingEnabled = false
                if (saved != null) {
                    toast("Rota salva (${saved.pointCount} pts · ${"%.2f".format(saved.distanceKm)} km)")
                } else {
                    toast("Rastreio de rota desativado.")
                }
            }
        }
        binding.btnOpenRouteMapMain.setOnClickListener {
            HmiNavigator.navigate(this, HmiNavDestination.MAP, fromRoute = HmiRoute(HmiNavDestination.SETTINGS))
        }
        binding.btnOpenTripHistory.setOnClickListener {
            TripDialogs.showConsumptionHistoryDialog(
                activity = this,
                prefs = prefs,
                tripRepo = tripRepo,
                onDataChanged = { refreshTripsSummary() }
            )
        }
        binding.btnLogSampleTrip.setOnClickListener {
            val record = tripRepo.logTrip(distanceKm = 42f, durationMin = 48, electricKwh = 6.2f, fuelLiters = 0f)
            refreshTripsSummary()
            toast("Viagem registrada · Economia: R$ ${"%.2f".format(record.savingsVsGasBrl)}")
        }
        binding.btnLogCharge.setOnClickListener {
            val session = tripRepo.logCharge(type = "AC", startSoc = 20, endSoc = 100, kwhAdded = 14.2f)
            refreshTripsSummary()
            toast("Recarga AC salva (R$ ${"%.2f".format(session.costBrl)})")
        }

        binding.switchDashcam.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.dashcamEnabled = checked
            reconcileCameraEngine()
        }

        binding.btnProbeCameras.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val descs = svc.dashcamManager.describeCameras()
            if (descs.isEmpty()) {
                binding.tvCameraStatus.text =
                    "Nenhuma câmera encontrada. ${br.com.songplus.companion.camera.AvmCameraBackend.probeSummary()}"
                return@setOnClickListener
            }
            val currentCamId = prefs.dashcamCameraId
            val options = buildList {
                add(
                    ObsidianDialogs.Option(
                        title = "Automático",
                        subtitle = "360° BYD (grade 4 câmeras) → Externa → Traseira → Frontal",
                        badge = if (currentCamId.isBlank()) "ATIVA" else null,
                        selected = currentCamId.isBlank()
                    )
                )
                descs.forEach { cam ->
                    add(
                        ObsidianDialogs.Option(
                            title = cam.displayLabel(),
                            subtitle = if (cam.lensFacing == br.com.songplus.companion.camera.DashcamSentryManager.LENS_AVM) "Câmera 360° BYD (AVM)" else "Camera2 ID: ${cam.id}",
                            badge = if (currentCamId == cam.id) "ATIVA" else null,
                            selected = currentCamId == cam.id
                        )
                    )
                }
            }
            ObsidianDialogs.showOptionList(
                context = this,
                title = "Selecionar Câmera",
                subtitle = "Usada pela gravação em loop (D → P) e visualização ao vivo",
                options = options,
                cancelText = "Fechar"
            ) { which ->
                prefs.dashcamCameraId = if (which == 0) "" else descs[which - 1].id
                val chosen = svc.dashcamManager.resolvePreferredCamera(descs)
                binding.tvCameraStatus.text = chosen?.let { "Selecionada: ${it.displayLabel()}" } ?: "Auto"
                if (prefs.dashcamEnabled) {
                    reconcileCameraEngine()
                }
                toast(if (which == 0) "Seleção automática de câmera ativada." else "Câmera ${descs[which - 1].id} selecionada.")
            }
        }

        binding.btnLiveCameras.setOnClickListener {
            HmiNavigator.navigate(this, HmiNavDestination.SENTRY, fromRoute = HmiRoute(HmiNavDestination.SETTINGS))
        }

        binding.btnSaveCameraEvent.setOnClickListener {
            val saved = companionService?.dashcamEngine?.saveManualEventClip()
            if (saved != null) {
                toast("Clipe protegido: ${saved.name}")
                refreshCameraStatusLine()
            } else {
                toast("Nenhum clipe gravado ainda para proteger.")
            }
        }

        binding.btnManageClips.setOnClickListener {
            showSavedClipsDialog()
        }

        binding.btnDeleteAllVideos.setOnClickListener {
            confirmDeleteAllVideos()
        }
    }

    private fun refreshCameraStatusLine(statusOverride: String? = null) {
        val svc = companionService
        val mgr = svc?.dashcamManager ?: br.com.songplus.companion.camera.DashcamSentryManager(this, prefs)
        val status = statusOverride ?: svc?.dashcamEngine?.status?.value
            ?: if (prefs.dashcamEnabled) "Loop armado · inicia ao colocar em D" else "Dashcam desligada"
        val ptBr = java.util.Locale("pt", "BR")
        val count = mgr.listClips().size
        val mb = mgr.totalStorageBytes() / (1024.0 * 1024.0)
        val quota = prefs.dashcamMaxStorageMb
        val overFlag = if (mb > quota) " ⚠" else ""
        binding.tvCameraStatus.text = "$status · $count clipe(s) (${"%.1f".format(ptBr, mb)} / $quota MB)$overFlag"
    }

    private fun confirmDeleteAllVideos() {
        val svc = companionService
        val mgr = svc?.dashcamManager ?: br.com.songplus.companion.camera.DashcamSentryManager(this, prefs)
        val clips = mgr.listClips()
        if (clips.isEmpty()) {
            toast("Não há vídeos salvos para apagar.")
            return
        }
        val ptBr = java.util.Locale("pt", "BR")
        val usedMb = mgr.totalStorageBytes() / (1024.0 * 1024.0)
        ObsidianDialogs.showConfirm(
            context = this,
            title = "Apagar todos os vídeos?",
            message = "Remover permanentemente ${clips.size} vídeo(s) (${"%.1f".format(ptBr, usedMb)} MB) gravados pela Dashcam?",
            positiveText = "Apagar tudo",
            negativeText = "Cancelar",
            destructive = true
        ) {
            val (deleted, freedBytes) = svc?.dashcamEngine?.deleteAllClipsSafely() ?: mgr.deleteAllClips()
            val freedMb = freedBytes / (1024.0 * 1024.0)
            refreshCameraStatusLine()
            toast("$deleted vídeo(s) apagado(s) (${"%.1f".format(ptBr, freedMb)} MB liberados).")
        }
    }

    private fun observeCameraStatus() {
        cameraStatusJob?.cancel()
        val svc = companionService ?: return
        cameraStatusJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.dashcamEngine.status.collectLatest { status ->
                    refreshCameraStatusLine(status)
                }
            }
        }
    }

    private fun reconcileCameraEngine() {
        val svc = companionService ?: return
        if (prefs.dashcamEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        val (_, msg) = svc.dashcamEngine.syncFromPrefs()
        refreshCameraStatusLine(msg)
        toast(msg)
    }

    private fun showSavedClipsDialog() {
        val mgr = companionService?.dashcamManager ?: return
        val clips = mgr.listClips()
        if (clips.isEmpty()) {
            toast("Nenhum clipe MP4 salvo ainda.")
            return
        }
        val dateFmt = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("pt", "BR"))
        val options = clips.map { c ->
            val date = dateFmt.format(java.util.Date(c.timestampMs))
            ObsidianDialogs.Option(
                title = c.name,
                subtitle = "$date · ${c.formattedSize()}",
                badge = if (c.isSentry) "PROTEGIDO" else "LOOP",
                badgeColor = if (c.isSentry) ObsidianTokens.SECONDARY else ObsidianTokens.EV_CYAN
            )
        }

        val ptBr = java.util.Locale("pt", "BR")
        val usedMb = mgr.totalStorageBytes() / (1024.0 * 1024.0)
        ObsidianDialogs.showOptionList(
            context = this,
            title = "Clipes salvos (${clips.size})",
            subtitle = "Uso: ${"%.1f".format(ptBr, usedMb)} / ${prefs.dashcamMaxStorageMb} MB · Toque para gerenciar",
            options = options,
            cancelText = "Fechar",
            neutralText = "Apagar todos",
            onNeutral = {
                confirmDeleteAllVideos()
            }
        ) { which ->
            val clip = clips[which]
            val actionOptions = buildList {
                add(ObsidianDialogs.Option(title = "Reproduzir vídeo", subtitle = "Abre no player MP4 da central"))
                add(ObsidianDialogs.Option(title = "Compartilhar MP4", subtitle = "Enviar arquivo de vídeo"))
                if (!clip.isSentry) {
                    add(
                        ObsidianDialogs.Option(
                            title = "Proteger clipe",
                            subtitle = "Evita sobrescrita no loop automático",
                            badge = "PROTEGER",
                            badgeColor = ObsidianTokens.SECONDARY
                        )
                    )
                }
                add(
                    ObsidianDialogs.Option(
                        title = "Excluir clipe",
                        subtitle = "Remove permanentemente do armazenamento local",
                        destructive = true
                    )
                )
            }
            ObsidianDialogs.showOptionList(
                context = this,
                title = clip.name,
                subtitle = clip.formattedSize(),
                options = actionOptions,
                cancelText = "Voltar"
            ) { act ->
                val file = java.io.File(clip.path)
                when {
                    act == 0 -> {
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                        val view = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, "video/mp4")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { startActivity(view) }.onFailure {
                            toast("Nenhum player MP4 instalado na central.")
                        }
                    }
                    act == 1 -> {
                        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "video/mp4"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        runCatching { startActivity(Intent.createChooser(share, "Compartilhar clipe")) }.onFailure {
                            toast("Salvo em: ${file.absolutePath}")
                        }
                    }
                    !clip.isSentry && act == 2 -> {
                        val promoted = mgr.promoteClipToSentry(file, label = "protected")
                        toast(if (promoted != null) "Protegido: ${promoted.name}" else "Erro ao proteger clipe.")
                        refreshCameraStatusLine()
                    }
                    else -> {
                        if (mgr.deleteClip(clip.path)) {
                            toast("Clipe excluído.")
                            refreshCameraStatusLine()
                        } else {
                            toast("Erro ao excluir clipe.")
                        }
                    }
                }
            }
        }
    }

    private fun refreshTripsSummary() {
        val t = tripRepo.getTotals()
        val soh = t.lastSohPercent?.let { "${"%.1f".format(it)}%" } ?: "N/D"
        val avgKmL = t.overallKmPerL?.let { "${"%.1f".format(it)} km/L" } ?: "--"
        binding.tvTripsSummary.text =
            "Viagens: ${t.tripCount} (${t.autoTripCount} auto D→P) · ${"%.1f".format(t.totalDistanceKm)} km · Média: $avgKmL · ${"%.1f".format(t.totalFuelLiters)} L / ${"%.1f".format(t.totalElectricKwh)} kWh · Economia: R$ ${"%.2f".format(t.totalSavingsBrl)} · SOH: $soh"
    }

    private fun setupConnectedAndExtrasControls() {
        binding.switchWebServer.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.webServerEnabled = checked
            val svc = companionService ?: return@setOnCheckedChangeListener
            if (checked) {
                val r = svc.webServer.start(prefs.webServerPort)
                toast(if (r.isSuccess) "Web App ativo na porta ${r.getOrNull()}" else "Erro Web: ${r.exceptionOrNull()?.message}")
            } else {
                svc.webServer.stop()
            }
            updateRemoteSyncStatusLabel()
        }
        binding.switchCloudSync.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.cloudSyncEnabled = checked
            if (checked && prefs.cloudSyncUrl.isBlank()) {
                toast("Configure a URL de sincronização em 'Credenciais'.")
            } else if (checked) {
                lifecycleScope.launch {
                    val res = companionService?.syncCloudNow()
                    res?.onSuccess { toast(it) }?.onFailure { toast("Erro sync: ${it.message}") }
                }
            }
            updateRemoteSyncStatusLabel()
        }
        binding.btnSyncCloudNow.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val res = svc.syncCloudNow()
                res.fold(
                    onSuccess = { toast(it) },
                    onFailure = { toast("Erro sync: ${it.message}") }
                )
                updateRemoteSyncStatusLabel()
            }
        }
        binding.btnCopyPairingCode.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val uri = svc.getPairingUri()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Song Plus Pairing", uri))
            toast("Código de pareamento copiado! Cole no app Song Plus Mobile.")
        }
        binding.switchMqtt.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) {
                prefs.mqttEnabled = checked
                refreshConnectivityTiles()
            }
        }
        binding.switchTelegram.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.telegramAlertsEnabled = checked
        }
        binding.switchProximity.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.proximityEnabled = checked
        }

        binding.btnConfigureConnected.setOnClickListener { showConnectedCredentialsDialog() }

        binding.btnDetectCarPlay.setOnClickListener {
            val apps = companionService?.carProjectionHelper?.detectApps().orEmpty()
            val found = apps.filter { it.installed }.map { it.name }
            binding.tvExtrasLog.text = if (found.isEmpty()) {
                "Nenhum receptor CarPlay/AA (DiPlay/DiAuto/CarLink) instalado."
            } else {
                "Instalados: ${found.joinToString(", ")}"
            }
        }
        binding.btnBackupExport.setOnClickListener {
            persistTextFields()
            val file = companionService?.backupManager?.saveBackupFile() ?: return@setOnClickListener
            binding.tvExtrasLog.text = "Backup salvo: ${file.absolutePath}"
            binding.tvFooterStatus.text = "Backup JSON salvo: ${file.name}"
        }
        binding.btnBackupRestore.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val res = svc.backupManager.loadLatestBackupFile().flatMap { svc.backupManager.importAllJson(it) }
            if (res.isSuccess) syncUiFromPrefs()
            binding.tvExtrasLog.text = if (res.isSuccess) "Backup restaurado!" else "Erro: ${res.exceptionOrNull()?.message}"
            binding.tvFooterStatus.text = if (res.isSuccess) "Backup JSON restaurado com sucesso" else "Falha ao restaurar backup"
        }
        binding.btnCheckOta.setOnClickListener {
            OtaUpdateDialog.checkAndShow(this, prefs) { status ->
                binding.tvExtrasLog.text = status
            }
        }
    }

    private fun observeCloudSyncStatus() {
        cloudSyncStatusJob?.cancel()
        val svc = companionService ?: return
        cloudSyncStatusJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.cloudSyncManager.syncStatus.collectLatest {
                    updateRemoteSyncStatusLabel()
                }
            }
        }
    }

    private fun refreshConnectivityTiles() {
        val p = palette()
        val webOn = prefs.webServerEnabled
        binding.tvConnWebBadge.text = if (webOn) "Ativo" else "Inativo"
        binding.tvConnWebBadge.setTextColor(if (webOn) p.mint else p.onSurfaceVariant)

        val mqttOn = prefs.mqttEnabled
        binding.tvConnMqttBadge.text = if (mqttOn) "Conectado" else "Inativo"
        binding.tvConnMqttBadge.setTextColor(if (mqttOn) p.mint else p.onSurfaceVariant)
    }

    private fun updateRemoteSyncStatusLabel() {
        refreshConnectivityTiles()
        val svc = companionService ?: return
        val localUrl = svc.getLocalServerUrl()
        val st = svc.cloudSyncManager.syncStatus.value
        val err = st.lastError?.let { " · $it" }.orEmpty()
        binding.tvRemoteSyncStatus.text =
            "Web: $localUrl · Nuvem: ${st.state} (${st.syncCount} envio(s))$err"
        refreshInitialChecklist()
    }

    private fun isValidOptionalHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return true
        return runCatching {
            val uri = java.net.URI(trimmed)
            val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    private fun showConnectedCredentialsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val pwInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val urlInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        val etCloudUrl = ObsidianDialogs.styledInput(this, "https://...firebaseio.com/songplus", prefs.cloudSyncUrl, urlInputType)
        val etApiToken = ObsidianDialogs.styledInput(this, "Token de API / Secret (opcional, recomendado)", prefs.remoteApiToken, pwInputType)
        val etTunnelUrl = ObsidianDialogs.styledInput(this, "https://carro.trycloudflare.com", prefs.webTunnelUrl, urlInputType)
        val etAllowedOrigins = ObsidianDialogs.styledInput(this, "https://seu-app.vercel.app (opcional, vírgula)", prefs.webAllowedOrigins, urlInputType)
        val etIntervalSec = ObsidianDialogs.styledInput(
            this,
            "Intervalo em segundos (5-300)",
            prefs.cloudSyncIntervalSec.toString(),
            InputType.TYPE_CLASS_NUMBER
        )
        val etTgToken = ObsidianDialogs.styledInput(this, "Telegram Bot Token", prefs.telegramBotToken, pwInputType)
        val etTgChat = ObsidianDialogs.styledInput(this, "Telegram Chat ID", prefs.telegramChatId)
        val etMqttHost = ObsidianDialogs.styledInput(this, "MQTT Broker Host", prefs.mqttHost)
        val etBtMac = ObsidianDialogs.styledInput(this, "MACs BT confiáveis (vírgula)", prefs.proximityTrustedMacs)
        val etHomeSsid = ObsidianDialogs.styledInput(this, "Wi-Fi de casa (backup LAN)", prefs.homeWifiSsid)
        val etLanUrl = ObsidianDialogs.styledInput(this, "URL Backup NAS/LAN", prefs.lanBackupUrl, urlInputType)

        listOf(
            "URL NUVEM / FIREBASE RTDB" to etCloudUrl,
            "TOKEN DE API / SECRET" to etApiToken,
            "URL TÚNEL / CLOUDFLARE / TAILSCALE" to etTunnelUrl,
            "ORIGENS WEB PERMITIDAS (VERCEL / CORS)" to etAllowedOrigins,
            "INTERVALO SYNC NUVEM (SEG)" to etIntervalSec,
            "TELEGRAM BOT TOKEN" to etTgToken,
            "TELEGRAM CHAT ID" to etTgChat,
            "MQTT BROKER HOST" to etMqttHost,
            "MACS BLUETOOTH CONFIÁVEIS" to etBtMac,
            "WI-FI DE CASA (BACKUP LAN)" to etHomeSsid,
            "URL BACKUP NAS / LAN" to etLanUrl
        ).forEach { (label, input) ->
            layout.addView(ObsidianDialogs.styledLabel(this, label))
            layout.addView(input)
        }

        ObsidianDialogs.showCustom(
            context = this,
            title = "Credenciais, Nuvem & App Celular",
            subtitle = "Configurações de sincronização remota, MQTT e Telegram",
            content = layout,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            widthFraction = 0.62f,
            maxWidthDp = 680
        ) {
            val cloud = etCloudUrl.text.toString().trim()
            val tunnel = etTunnelUrl.text.toString().trim()
            val lan = etLanUrl.text.toString().trim()
            if (!isValidOptionalHttpUrl(cloud) || !isValidOptionalHttpUrl(tunnel) || !isValidOptionalHttpUrl(lan)) {
                toast("URL inválida detectada (use http:// ou https://). Campos de URL inválidos foram ignorados.")
            }
            if (isValidOptionalHttpUrl(cloud)) prefs.cloudSyncUrl = cloud
            if (isValidOptionalHttpUrl(tunnel)) prefs.webTunnelUrl = tunnel
            if (isValidOptionalHttpUrl(lan)) prefs.lanBackupUrl = lan
            prefs.webAllowedOrigins = etAllowedOrigins.text.toString().trim()
            prefs.remoteApiToken = etApiToken.text.toString().trim()
            etIntervalSec.text.toString().toIntOrNull()?.let { prefs.cloudSyncIntervalSec = it.coerceIn(5, 300) }
            prefs.telegramBotToken = etTgToken.text.toString().trim()
            prefs.telegramChatId = etTgChat.text.toString().trim()
            prefs.mqttHost = etMqttHost.text.toString().trim()
            prefs.proximityTrustedMacs = etBtMac.text.toString().trim()
            prefs.homeWifiSsid = etHomeSsid.text.toString().trim()
            updateRemoteSyncStatusLabel()
            toast("Configurações salvas!")
        }
    }

    private fun setupAudioControls() {
        binding.switchEqEnabled.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            // Always persist directly first (never depends on service binding)
            prefs.eqEnabled = checked
            if (!checked) eqBypassed = false
            val svc = companionService
            svc?.audioManager?.setBypass(eqBypassed)
            svc?.audioManager?.setEnabled(checked)
            refreshDockEqHighlight()
            refreshPresetPillHighlights()
            binding.tvAudioStatus.text = svc?.audioManager?.lastStatusMessage
                ?: if (checked) "Bass Booster & EQ: ATIVO (aguardando serviço)" else "Bass Booster & EQ: DESATIVADO"

            // Auto-scan active YouTube ReVanced / Spotify AudioFlinger sessions when turning ON
            if (checked && !eqBypassed && svc != null) {
                lifecycleScope.launch {
                    svc.audioManager.scanAndAttachActiveSessions(svc.adbClient, prefs.adbHost, prefs.adbPort)
                    binding.tvAudioStatus.text = svc.audioManager.lastStatusMessage
                }
            }
        }

        binding.seekBassBoost.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvBassLevel.text = "Bass Boost: ${progress / 10}%"
                if (!isSyncingUi && fromUser) {
                    prefs.bassBoostStrength = progress
                    companionService?.audioManager?.setBassStrength(progress)
                    companionService?.audioManager?.let { binding.tvAudioStatus.text = it.lastStatusMessage }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.seekLoudness.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                binding.tvLoudnessLevel.text = "Ganho de Volume (Loudness): ${"%.1f".format(progress / 100.0)} dB"
                if (!isSyncingUi && fromUser) {
                    prefs.loudnessGainMb = progress
                    companionService?.audioManager?.setLoudnessGain(progress)
                    companionService?.audioManager?.let { binding.tvAudioStatus.text = it.lastStatusMessage }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val applyPreset: (String) -> Unit = { name ->
            eqBypassed = false
            val svc = companionService
            if (svc != null) {
                svc.audioManager.setBypass(false)
                svc.audioManager.applyPreset(name)
                binding.tvAudioStatus.text = svc.audioManager.lastStatusMessage
            } else {
                prefs.eqPreset = name
            }
            syncUiFromPrefs()
            refreshPresetPillHighlights()
            rebuildEqBandSliders()
            toast("Preset aplicado: $name")
        }

        binding.btnEqFlat.setOnClickListener { applyPreset("Flat") }
        binding.btnEqBass.setOnClickListener { applyPreset("Bass") }
        binding.btnEqVocal.setOnClickListener { applyPreset("Vocal") }
        binding.btnEqRock.setOnClickListener { applyPreset("Rock") }
        binding.btnEqElectronic.setOnClickListener { applyPreset("Electronic") }
        binding.btnEqPodcast.setOnClickListener { applyPreset("Podcast") }
        binding.btnEqCabine.setOnClickListener { applyPreset("Cabine") }
        binding.btnEqEstrada.setOnClickListener { applyPreset("Estrada") }

        binding.btnEqBypass.setOnClickListener {
            eqBypassed = !eqBypassed
            companionService?.audioManager?.setBypass(eqBypassed)
            binding.tvAudioStatus.text = if (eqBypassed) {
                "A/B Bypass ATIVO · áudio original sem EQ para comparação"
            } else {
                companionService?.audioManager?.lastStatusMessage
                    ?: if (prefs.eqEnabled) "EQ restaurado (${prefs.eqPreset})" else "EQ desativado"
            }
            refreshPresetPillHighlights()
            toast(if (eqBypassed) "A/B Bypass: SEM EQ" else "A/B Bypass: COM EQ")
        }

        binding.btnImportAutoEq.setOnClickListener {
            runCatching {
                autoEqDocumentLauncher.launch(arrayOf("text/plain", "*/*"))
            }.onFailure {
                toast("Seletor de arquivos indisponível nesta central.")
            }
        }

        binding.btnScanAudioSessions.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            binding.tvAudioStatus.text = "Escaneando sessões de áudio ativas (YouTube/Spotify)..."
            lifecycleScope.launch {
                val ids = svc.audioManager.scanAndAttachActiveSessions(svc.adbClient, prefs.adbHost, prefs.adbPort)
                binding.tvAudioStatus.text = svc.audioManager.lastStatusMessage
                toast(
                    if (ids.isEmpty()) "Nenhuma sessão externa ativa (toque música no YouTube/Spotify antes)."
                    else "DSP conectado às sessões: ${ids.joinToString(", ")}"
                )
            }
        }
    }

    private fun importAutoEqFromUri(uri: android.net.Uri) {
        val text = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull().orEmpty()
        if (text.isBlank()) {
            toast("Não foi possível ler o arquivo AutoEq selecionado.")
            return
        }
        val profile = br.com.songplus.companion.audio.AutoEqParser.parse(
            rawText = text,
            profileName = uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.') ?: "AutoEq"
        )
        if (profile == null) {
            toast("Formato AutoEq não reconhecido (esperado GraphicEQ: ou Filter PK/LS/HS).")
            return
        }

        eqBypassed = false
        val svc = companionService
        if (svc != null) {
            svc.audioManager.setBypass(false)
            svc.audioManager.applyAutoEqProfile(profile)
            binding.tvAudioStatus.text = svc.audioManager.lastStatusMessage
        } else {
            profile.toBandMillibels().forEachIndexed { idx, mb -> prefs.setBandLevel(idx, mb) }
            prefs.eqPreset = "Custom"
            binding.tvAudioStatus.text = "AutoEq salvo (${profile.sourceFormat} · preamp ${"%.1f".format(ptBr, profile.preampDb)} dB)"
        }
        refreshPresetPillHighlights()
        rebuildEqBandSliders()
        toast("Curva AutoEq '${profile.name}' aplicada (${profile.sourceFormat}) ✓")
    }

    private fun setupTtsControls() {
        binding.switchTtsEnabled.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.ttsEnabled = checked
            if (checked && prefs.geminiApiKey.isBlank() && !prefs.ttsFallbackAndroid) {
                toast("Cole sua chave da API Gemini ou ative o fallback Android pt-BR.")
            } else if (checked) {
                toast("Confirmação por voz ativada ✓")
            } else {
                companionService?.ttsManager?.stopPlayback()
            }
            refreshTtsStatusLine()
        }

        binding.switchTtsCache.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.ttsCacheEnabled = checked
        }

        binding.switchTtsFallbackAndroid.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.ttsFallbackAndroid = checked
        }

        binding.switchTtsOnlySuccess.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.ttsSpeakOnlyOnSuccess = checked
        }

        binding.btnSaveGeminiKey.setOnClickListener {
            val key = binding.etGeminiApiKey.text?.toString()?.trim().orEmpty()
            prefs.geminiApiKey = key
            refreshTtsStatusLine()
            refreshGeminiLiveMcpStatus()
            toast(if (key.isNotEmpty()) "Chave da API Gemini salva ✓" else "Chave da API Gemini removida.")
        }

        binding.btnClearGeminiKey.setOnClickListener {
            prefs.clearGeminiApiKey()
            binding.etGeminiApiKey.setText("")
            refreshTtsStatusLine()
            refreshGeminiLiveMcpStatus()
            AppToast.show(this, "Chave Gemini antiga removida. Cole a nova chave ou envie pelo celular/Web.")
        }

        binding.btnTtsModel.setOnClickListener {
            val models = br.com.songplus.companion.tts.GeminiTtsClient.AVAILABLE_MODELS
            val currentModel = prefs.geminiTtsModel
            val options = buildList {
                models.forEach { (id, label) ->
                    add(
                        ObsidianDialogs.Option(
                            title = label,
                            subtitle = id,
                            badge = if (currentModel == id) "ATIVO" else null,
                            selected = currentModel == id
                        )
                    )
                }
                add(
                    ObsidianDialogs.Option(
                        title = "Outro modelo (digitar)...",
                        subtitle = "Informar ID customizado do Google AI Studio"
                    )
                )
            }
            ObsidianDialogs.showOptionList(
                context = this,
                title = "Modelo Gemini TTS",
                subtitle = "Selecione o modelo de síntese de voz",
                options = options,
                cancelText = "Fechar"
            ) { which ->
                if (which < models.size) {
                    prefs.geminiTtsModel = models[which].first
                    binding.btnTtsModel.text = "Modelo: ${prefs.geminiTtsModel}"
                    toast("Modelo selecionado: ${prefs.geminiTtsModel}")
                } else {
                    val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                    val input = ObsidianDialogs.styledInput(
                        this,
                        "ex.: gemini-3.8-flash-lite-tts",
                        prefs.geminiTtsModel
                    )
                    container.addView(ObsidianDialogs.styledLabel(this, "ID DO MODELO GEMINI TTS"))
                    container.addView(input)
                    ObsidianDialogs.showCustom(
                        context = this,
                        title = "Informar ID do modelo Gemini TTS",
                        subtitle = "Use o identificador exato da API Gemini",
                        content = container,
                        positiveText = "Salvar",
                        negativeText = "Cancelar",
                        widthFraction = 0.50f,
                        maxWidthDp = 540
                    ) {
                        val chosen = input.text?.toString()?.trim().orEmpty()
                        if (chosen.isNotEmpty()) {
                            prefs.geminiTtsModel = chosen
                            binding.btnTtsModel.text = "Modelo: ${prefs.geminiTtsModel}"
                        }
                    }
                }
            }
        }

        binding.btnTtsVoice.setOnClickListener {
            val voices = br.com.songplus.companion.tts.GeminiTtsClient.AVAILABLE_VOICES
            val currentVoice = prefs.geminiTtsVoice
            val options = voices.map { v ->
                ObsidianDialogs.Option(
                    title = v,
                    subtitle = "Voz neural Gemini (pt-BR)",
                    badge = if (currentVoice == v) "ATIVA" else null,
                    selected = currentVoice == v
                )
            }
            ObsidianDialogs.showOptionList(
                context = this,
                title = "Voz Gemini (pt-BR)",
                subtitle = "Selecione a voz usada nas confirmações do carro",
                options = options,
                cancelText = "Fechar"
            ) { which ->
                prefs.geminiTtsVoice = voices[which]
                binding.btnTtsVoice.text = "Voz: ${prefs.geminiTtsVoice}"
                toast("Voz selecionada: ${prefs.geminiTtsVoice}")
            }
        }

        binding.btnTtsTest.setOnClickListener {
            val typedKey = binding.etGeminiApiKey.text?.toString()?.trim().orEmpty()
            if (typedKey.isNotBlank() && (typedKey != prefs.geminiApiKey || !prefs.hasSavedGeminiApiKey())) {
                prefs.geminiApiKey = typedKey
                refreshTtsStatusLine()
                refreshGeminiLiveMcpStatus()
            }
            val svc = companionService
            if (svc == null) {
                toast("Serviço inicializando...")
                return@setOnClickListener
            }
            svc.ttsManager.speakPreview("Abrindo vidros", forceRefresh = false)
            toast("Testando voz: \"Abrindo vidros\"")
        }

        binding.btnTtsPrewarm.setOnClickListener {
            val typedKey = binding.etGeminiApiKey.text?.toString()?.trim().orEmpty()
            if (typedKey.isNotBlank() && (typedKey != prefs.geminiApiKey || !prefs.hasSavedGeminiApiKey())) {
                prefs.geminiApiKey = typedKey
                refreshTtsStatusLine()
                refreshGeminiLiveMcpStatus()
            }
            val svc = companionService ?: return@setOnClickListener
            if (prefs.geminiApiKey.isBlank()) {
                toast("Cole e salve sua chave da API Gemini antes de pré-gerar.")
                return@setOnClickListener
            }
            binding.btnTtsPrewarm.isEnabled = false
            binding.btnTtsPrewarm.text = "Gerando..."
            svc.ttsManager.prewarmCommonPhrases(
                onProgress = { done, total, phrase, fromCache ->
                    val tag = if (fromCache) "cache" else "ok"
                    binding.tvTtsStatus.text = "Pré-gerando $done/$total ($tag): \"$phrase\""
                },
                onComplete = { ok, failed, lastError ->
                    binding.btnTtsPrewarm.isEnabled = true
                    binding.btnTtsPrewarm.text = "Pré-gerar frases"
                    refreshTtsStatusLine()
                    val msg = if (failed == 0) {
                        "Pré-geração concluída: $ok frases prontas para uso offline ✓"
                    } else {
                        "Concluído: $ok ok, $failed erro(s)${lastError?.let { " · $it" }.orEmpty()}"
                    }
                    toast(msg)
                }
            )
        }

        binding.btnTtsClearCache.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val removed = svc.ttsManager.clearCache()
            refreshTtsStatusLine()
            toast("Cache limpo ($removed arquivo(s)).")
        }
    }

    private fun observeTtsStatus() {
        ttsStatusJob?.cancel()
        val svc = companionService ?: return
        ttsStatusJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.ttsManager.status.collectLatest { status ->
                    refreshTtsStatusLine(status)
                }
            }
        }
    }

    private fun refreshTtsStatusLine(overrideStatus: String? = null) {
        val svc = companionService
        val base = overrideStatus ?: svc?.ttsManager?.lastStatusMessage ?: when {
            !prefs.ttsEnabled -> "Voz Gemini: desativada"
            prefs.geminiApiKey.isBlank() && prefs.ttsFallbackAndroid -> "Sem chave Gemini · usando voz Android pt-BR"
            prefs.geminiApiKey.isBlank() -> "Cole sua chave da API Gemini"
            else -> "Voz Gemini: pronta (${prefs.geminiTtsVoice})"
        }
        val stats = svc?.ttsManager?.getCacheStats()
        val cacheInfo = if (stats != null) {
            val kb = stats.totalBytes / 1024.0
            " · Cache: ${stats.fileCount} frase(s) (${"%.0f".format(kb)} KB)"
        } else {
            ""
        }
        binding.tvTtsStatus.text = "$base$cacheInfo"
    }

    private fun rebuildEqBandSliders() {
        val p = palette()
        val container = binding.eqBandsContainer
        container.removeAllViews()
        val bands = companionService?.audioManager?.getBands().orEmpty()
        val dp: (Int) -> Int = { HmiUiUtils.dp(this, it) }

        if (bands.isEmpty()) {
            val previewFreqs = listOf("31 Hz", "62 Hz", "125 Hz", "250 Hz", "500 Hz", "1 kHz", "2 kHz", "4 kHz", "8 kHz", "16 kHz")
            val grid = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
            }
            val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            previewFreqs.forEachIndexed { idx, freq ->
                val savedMb = prefs.getBandLevel(idx, 0)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                    addView(TextView(this@MainActivity).apply {
                        text = "$freq"
                        setTextColor(p.onSurfaceVariant)
                        typeface = HmiFonts.MONO_MEDIUM
                        textSize = 11.5f
                    }, LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(TextView(this@MainActivity).apply {
                        text = "${"%.1f".format(savedMb / 100.0)} dB"
                        setTextColor(p.cyan)
                        typeface = HmiFonts.MONO_REGULAR
                        fontFeatureSettings = "tnum"
                        textSize = 11f
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = " · aguardando DSP"
                        setTextColor(p.outline)
                        textSize = 10.5f
                    })
                }
                if (idx < 5) leftCol.addView(row) else rightCol.addView(row)
            }
            grid.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(16) })
            grid.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(grid)
            return
        }

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            isBaselineAligned = false
        }
        val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rightCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val splitIdx = (bands.size + 1) / 2

        bands.forEachIndexed { i, band ->
            val range = (band.maxMb - band.minMb).coerceAtLeast(1)
            val freqLabel = if (band.centerFreqHz >= 1000) "${band.centerFreqHz / 1000} kHz" else "${band.centerFreqHz} Hz"
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(2), 0, dp(4))
            }
            val label = TextView(this).apply {
                text = "$freqLabel: ${"%.1f".format(band.currentMb / 100.0)} dB"
                setTextColor(p.onSurface)
                typeface = HmiFonts.MONO_REGULAR
                fontFeatureSettings = "tnum"
                textSize = 11.5f
            }
            val seek = SeekBar(this).apply {
                max = range
                progress = (band.currentMb - band.minMb).coerceIn(0, range)
                minimumHeight = dp(48)
                progressTintList = ColorStateList.valueOf(p.cyan)
                thumbTintList = ColorStateList.valueOf(p.onSurface)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val levelMb = (band.minMb + progress).toShort()
                        label.text = "$freqLabel: ${"%.1f".format(levelMb / 100.0)} dB"
                        if (fromUser) {
                            prefs.setBandLevel(band.index.toInt(), levelMb)
                            prefs.eqPreset = "Custom"
                            refreshPresetPillHighlights()
                            companionService?.audioManager?.setBandLevel(band.index, levelMb)
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            cell.addView(label)
            cell.addView(seek)
            if (i < splitIdx) leftCol.addView(cell) else rightCol.addView(cell)
        }
        grid.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(16) })
        grid.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(grid)
    }

    private fun setupGeminiLiveAndMcpControls() {
        binding.switchGeminiLiveEnabled.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.geminiLiveEnabled = checked
            if (checked && prefs.geminiApiKey.isBlank()) {
                toast("Configure a chave Gemini API em 'Configurar Live' ou na aba Áudio/TTS.")
            }
            refreshGeminiLiveMcpStatus()
        }
        binding.switchGeminiLiveFallbackOffline.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.geminiLiveFallbackOffline = checked
        }
        binding.switchMcpRequireConfirmation.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.mcpRequireSensitiveConfirmation = checked
        }
        binding.switchMcpHttpEnabled.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.mcpHttpEnabled = checked
            if (checked && !prefs.webServerEnabled) {
                prefs.webServerEnabled = true
                companionService?.webServer?.start(prefs.webServerPort)
                binding.switchWebServer.isChecked = true
            }
            refreshGeminiLiveMcpStatus()
        }
        binding.btnConfigureGeminiLive.setOnClickListener { showGeminiLiveConfigDialog() }
        binding.btnCopyMcpUrl.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val mcpUrl = "${svc.getLocalServerUrl().trimEnd('/')}/mcp"
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Song Plus MCP Endpoint", mcpUrl))
            toast("Endpoint MCP copiado: $mcpUrl")
        }
        binding.btnTestMcp.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val req = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"vehicle_get_status","arguments":{}}}"""
                val rawResp = svc.mcpServer.handleJsonRpc(req, source = "ui_test")
                val ok = rawResp != null && !rawResp.contains("\"isError\":true") && !rawResp.contains("\"error\":")
                binding.tvGeminiLiveMcpStatus.text = if (ok) {
                    "MCP OK (${svc.mcpServer.listTools().size} tools · ${svc.mcpServer.listResources().size} resources)"
                } else {
                    "Erro MCP: ${rawResp?.take(140)}"
                }
                toast(if (ok) "Servidor MCP respondendo!" else "Falha ao testar MCP.")
            }
        }
    }

    private fun observeMcpAuditLog() {
        mcpAuditJob?.cancel()
        val svc = companionService ?: return
        mcpAuditJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.mcpServer.auditLog.collectLatest { entries ->
                    if (entries.isEmpty()) {
                        binding.tvMcpAuditLog.text = "Auditoria MCP: nenhuma chamada registrada ainda."
                    } else {
                        val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("pt", "BR"))
                        binding.tvMcpAuditLog.text = entries.take(5).joinToString("\n") { e ->
                            val icon = if (e.success) "✓" else "!"
                            "${fmt.format(java.util.Date(e.timestampMs))} $icon [${e.source}] ${e.toolName} (${e.durationMs}ms) — ${e.resultSummary.take(64)}"
                        }
                    }
                }
            }
        }
    }

    private fun refreshGeminiLiveMcpStatus() {
        val hasKey = prefs.geminiApiKey.isNotBlank()
        val keyTxt = if (hasKey) "API Key OK" else "Sem API Key"
        val searchTxt = if (prefs.geminiLiveGoogleSearchEnabled) "Google Search ON" else "Google Search OFF"
        val timeoutTxt = if (prefs.geminiLiveIdleTimeoutSec == 0) "Contínuo (sem timeout)" else "${prefs.geminiLiveIdleTimeoutSec}s silêncio"
        val bootTxt = if (prefs.geminiLiveBootGreetingEnabled) "Boot ON (${prefs.geminiLiveBootSilenceSec}s)" else "Boot OFF"
        val proactiveTxt = if (prefs.geminiLiveProactiveAutoStart) "Proativo ON (${prefs.geminiLiveProactiveIntervalSec / 60}m)" else "Proativo sob demanda"
        val mcpEndpoint = companionService?.let { "${it.getLocalServerUrl().trimEnd('/')}/mcp" } ?: "http://<IP>:${prefs.webServerPort}/mcp"
        val mcpTxt = if (prefs.mcpHttpEnabled) "MCP HTTP ON ($mcpEndpoint)" else "MCP HTTP OFF (somente in-process)"
        val friendlyModel = prefs.geminiLiveModel.removePrefix("models/")
        binding.tvGeminiLiveMcpStatus.text = "$keyTxt · $friendlyModel · Voz ${prefs.geminiLiveVoice} · $searchTxt · $timeoutTxt · $bootTxt · $proactiveTxt\n$mcpTxt"
    }

    private fun showGeminiLiveConfigDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val etApiKey = ObsidianDialogs.styledInput(
            this,
            "Gemini API Key (compartilhada com TTS)",
            prefs.geminiApiKey,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        val etModel = ObsidianDialogs.styledInput(
            this,
            "models/gemini-live-1 (recomendado) ou models/gemini-4-live",
            prefs.geminiLiveModel
        )
        val etVoice = ObsidianDialogs.styledInput(
            this,
            "Aoede, Kore, Puck, Charon",
            prefs.geminiLiveVoice
        )
        val etTimeout = ObsidianDialogs.styledInput(
            this,
            "0 = nunca fechar",
            prefs.geminiLiveIdleTimeoutSec.toString(),
            InputType.TYPE_CLASS_NUMBER
        )
        val swGoogleSearch = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Pesquisa Google nativa (Web em tempo real)"
            setTextColor(palette().onSurface)
            textSize = 13.5f
            isChecked = prefs.geminiLiveGoogleSearchEnabled
            setPadding(0, HmiUiUtils.dp(this@MainActivity, 8), 0, HmiUiUtils.dp(this@MainActivity, 4))
        }
        val swBootGreeting = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Saudação automática ao ligar o carro"
            setTextColor(palette().onSurface)
            textSize = 13.5f
            isChecked = prefs.geminiLiveBootGreetingEnabled
            setPadding(0, HmiUiUtils.dp(this@MainActivity, 8), 0, HmiUiUtils.dp(this@MainActivity, 4))
        }
        val etDriverName = ObsidianDialogs.styledInput(
            this,
            "Ex.: Luiz",
            prefs.driverDisplayName
        )
        val etBootSilence = ObsidianDialogs.styledInput(
            this,
            "Ex.: 3 segundos",
            prefs.geminiLiveBootSilenceSec.toString(),
            InputType.TYPE_CLASS_NUMBER
        )
        val etWorkDest = ObsidianDialogs.styledInput(
            this,
            "Google Office Vila Olímpia, São Paulo",
            prefs.geminiLiveWorkDestination
        )
        val etHomeDest = ObsidianDialogs.styledInput(
            this,
            "Ex.: Rua ..., São Paulo (retorno à tarde)",
            prefs.geminiLiveHomeDestination
        )
        val swProactiveAuto = androidx.appcompat.widget.SwitchCompat(this).apply {
            text = "Iniciar modo proativo automaticamente (Waze + autonomia)"
            setTextColor(palette().onSurface)
            textSize = 13.5f
            isChecked = prefs.geminiLiveProactiveAutoStart
            setPadding(0, HmiUiUtils.dp(this@MainActivity, 8), 0, HmiUiUtils.dp(this@MainActivity, 4))
        }
        val etProactiveIntervalMin = ObsidianDialogs.styledInput(
            this,
            "Ex.: 5 minutos (1 a 30)",
            (prefs.geminiLiveProactiveIntervalSec / 60).coerceIn(1, 30).toString(),
            InputType.TYPE_CLASS_NUMBER
        )

        listOf(
            "NOME DO CONDUTOR (PREFERÊNCIA / SAUDAÇÃO)" to etDriverName,
            "GEMINI API KEY (COMPARTILHADA COM TTS)" to etApiKey,
            "MODELO GEMINI LIVE" to etModel,
            "VOZ" to etVoice,
            "TIMEOUT DE SILÊNCIO (SEG · 0 = CONTÍNUO)" to etTimeout
        ).forEach { (label, input) ->
            layout.addView(ObsidianDialogs.styledLabel(this, label))
            layout.addView(input)
        }
        layout.addView(swGoogleSearch)
        layout.addView(swBootGreeting)
        listOf(
            "SILÊNCIO PÓS-SAUDAÇÃO (SEG · PADRÃO 3S)" to etBootSilence,
            "ESCRITÓRIO (TER–QUI 06H–07H)" to etWorkDest,
            "ENDEREÇO DE CASA (RETORNO VILA OLÍMPIA)" to etHomeDest
        ).forEach { (label, input) ->
            layout.addView(ObsidianDialogs.styledLabel(this, label))
            layout.addView(input)
        }
        layout.addView(swProactiveAuto)
        layout.addView(ObsidianDialogs.styledLabel(this, "INTERVALO PROATIVO (MIN · PADRÃO 5)"))
        layout.addView(etProactiveIntervalMin)

        val scroll = android.widget.ScrollView(this).apply {
            addView(layout)
        }

        ObsidianDialogs.showCustom(
            context = this,
            title = "Configurar Gemini Live",
            subtitle = "Assistente pessoal do Luiz, Google Search nativo e rotina do carro",
            content = scroll,
            positiveText = "Salvar",
            negativeText = "Cancelar",
            widthFraction = 0.58f,
            maxWidthDp = 640
        ) {
            val cleanDriver = etDriverName.text.toString().trim().ifBlank { "Luiz" }
            prefs.driverDisplayName = cleanDriver
            companionService?.geminiLiveManager?.userMemoryRepo?.updateDriverName(cleanDriver)
            prefs.geminiApiKey = etApiKey.text.toString()
            prefs.geminiLiveModel = etModel.text.toString()
            prefs.geminiLiveVoice = etVoice.text.toString()
            etTimeout.text.toString().toIntOrNull()?.let { prefs.geminiLiveIdleTimeoutSec = it }
            prefs.geminiLiveGoogleSearchEnabled = swGoogleSearch.isChecked
            prefs.geminiLiveBootGreetingEnabled = swBootGreeting.isChecked
            etBootSilence.text.toString().toIntOrNull()?.let { prefs.geminiLiveBootSilenceSec = it }
            prefs.geminiLiveWorkDestination = etWorkDest.text.toString()
            prefs.geminiLiveHomeDestination = etHomeDest.text.toString()
            prefs.geminiLiveProactiveAutoStart = swProactiveAuto.isChecked
            etProactiveIntervalMin.text.toString().toIntOrNull()?.let {
                prefs.geminiLiveProactiveIntervalSec = (it.coerceIn(1, 30)) * 60
            }
            if (binding.etGeminiApiKey.text?.toString() != prefs.geminiApiKey) {
                binding.etGeminiApiKey.setText(prefs.geminiApiKey)
            }
            refreshGeminiLiveMcpStatus()
            refreshTtsStatusLine()
            toast("Configurações Gemini Live salvas!")
        }
    }

    private fun setupDiagnosticsControls() {
        binding.btnRunDiagnostics.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            binding.tvDiagnosticsOutput.text = "Executando leitura na central..."
            lifecycleScope.launch {
                binding.tvDiagnosticsOutput.text = svc.vehicleController.runDiagnostics()
            }
        }

        binding.btnCopyDiagnostics.setOnClickListener {
            val text = binding.tvDiagnosticsOutput.text.toString()
            if (text.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("BYD Diagnostics", text))
                toast("Saída copiada!")
            }
        }

        binding.btnWriteLogSheets.setOnClickListener {
            showWriteLogSheetsDialog()
        }
    }

    private fun showWriteLogSheetsDialog() {
        val svc = companionService ?: return
        val logger = svc.vehicleController.writeLogger
        val p = palette()

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val swEnabled = SwitchMaterial(this).apply {
            text = "Enviar retornos autoservice 6 para Google Sheets"
            isChecked = prefs.debugWriteLogEnabled
            setTextColor(p.onSurface)
            textSize = 14f
        }
        layout.addView(swEnabled)

        val etUrl = ObsidianDialogs.styledInput(
            this,
            "https://script.google.com/macros/s/.../exec",
            prefs.debugSheetUrl,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val etToken = ObsidianDialogs.styledInput(
            this,
            "Token opcional (mesmo definido no Apps Script)",
            prefs.debugSheetToken,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )
        layout.addView(ObsidianDialogs.styledLabel(this, "URL DO WEB APP (GOOGLE APPS SCRIPT)"))
        layout.addView(etUrl)
        layout.addView(ObsidianDialogs.styledLabel(this, "TOKEN SECRETO (OPCIONAL)"))
        layout.addView(etToken)

        val tvStatus = TextView(this).apply {
            text = logger.statusSummary()
            setTextColor(p.onSurfaceVariant)
            textSize = 12f
            setPadding(0, HmiUiUtils.dp(this@MainActivity, 10), 0, HmiUiUtils.dp(this@MainActivity, 6))
        }
        layout.addView(tvStatus)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnTest = ObsidianDialogs.styledButton(this, "Testar Ping", primary = true) {
            prefs.debugWriteLogEnabled = swEnabled.isChecked
            prefs.debugSheetUrl = etUrl.text?.toString().orEmpty()
            prefs.debugSheetToken = etToken.text?.toString().orEmpty()
            tvStatus.text = "Enviando ping para o Google Sheets..."
            lifecycleScope.launch {
                val res = logger.sendTestPing()
                res.fold(
                    onSuccess = { msg ->
                        tvStatus.text = "$msg\n${logger.statusSummary()}"
                        toast(msg)
                    },
                    onFailure = { err ->
                        val msg = "Erro: ${err.message}"
                        tvStatus.text = "$msg\n${logger.statusSummary()}"
                        toast(msg)
                    }
                )
            }
        }
        val btnFlush = ObsidianDialogs.styledButton(this, "Enviar Fila", primary = false) {
            prefs.debugWriteLogEnabled = swEnabled.isChecked
            prefs.debugSheetUrl = etUrl.text?.toString().orEmpty()
            prefs.debugSheetToken = etToken.text?.toString().orEmpty()
            tvStatus.text = "Enviando logs pendentes..."
            lifecycleScope.launch {
                val res = logger.flushPending()
                res.fold(
                    onSuccess = { count ->
                        val msg = if (count > 0) "$count log(s) enviado(s)!" else "Fila vazia."
                        tvStatus.text = "$msg\n${logger.statusSummary()}"
                        toast(msg)
                    },
                    onFailure = { err ->
                        val msg = "Erro: ${err.message}"
                        tvStatus.text = "$msg\n${logger.statusSummary()}"
                        toast(msg)
                    }
                )
            }
        }
        val btnShowLogs = ObsidianDialogs.styledButton(this, "Ver Local", primary = false) {
            binding.tvDiagnosticsOutput.text = buildString {
                appendLine("=== Log de Escritas (autoservice 6) ===")
                appendLine(logger.statusSummary())
                appendLine(logger.formatRecentReport(30))
            }.trim()
            toast("Logs carregados na saída de Diagnóstico.")
        }
        listOf(btnTest, btnFlush, btnShowLogs).forEachIndexed { i, b ->
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                HmiUiUtils.dp(this, 44)
            ).apply {
                if (i > 0) marginStart = HmiUiUtils.dp(this@MainActivity, 8)
            }
            actionsRow.addView(b, lp)
        }
        layout.addView(actionsRow)

        ObsidianDialogs.showCustom(
            context = this,
            title = "Log de Escritas · Google Sheets",
            subtitle = "Envia exitCode, Parcel bruto e read-back via Apps Script",
            content = layout,
            positiveText = "Salvar",
            negativeText = "Fechar",
            widthFraction = 0.62f,
            maxWidthDp = 680
        ) {
            prefs.debugWriteLogEnabled = swEnabled.isChecked
            prefs.debugSheetUrl = etUrl.text?.toString().orEmpty()
            prefs.debugSheetToken = etToken.text?.toString().orEmpty()
            toast(
                if (prefs.debugWriteLogEnabled && prefs.debugSheetUrl.isNotBlank()) {
                    "Log remoto ativado! Clique nos botões do carro para coletar."
                } else {
                    "Preferências de log salvas."
                }
            )
            lifecycleScope.launch {
                if (logger.isRemoteEnabled() && logger.pendingCount() > 0) {
                    logger.flushPending()
                }
            }
        }
    }

    private fun configTabTriples() = listOf(
        Triple(binding.tabConfigDriving, binding.tabPanelDriving, R.drawable.ic_split),
        Triple(binding.tabConfigAudio, binding.tabPanelAudio, R.drawable.ic_equalizer),
        Triple(binding.tabConfigAdvanced, binding.tabPanelAdvanced, R.drawable.ic_cloud_sync),
        Triple(binding.tabConfigDiag, binding.tabPanelDiag, R.drawable.ic_terminal),
        Triple(binding.tabConfigGeneral, binding.tabPanelGeneral, R.drawable.ic_tune)
    )

    private fun selectConfigTab(activeIndex: Int, scrollTop: Boolean = true) {
        activeConfigTabIndex = activeIndex
        val p = palette()
        configTabTriples().forEachIndexed { idx, (tab, panel, _) ->
            val active = idx == activeIndex
            if (p.isOcean) {
                val fg = if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_MUTED
                tab.setBackgroundResource(
                    if (active) R.drawable.bg_ocean_nav_tab_active
                    else R.drawable.bg_ocean_nav_tab_inactive
                )
                tab.setTextColor(fg)
                tab.typeface = HmiFonts.sans(active)
                TextViewCompat.setCompoundDrawableTintList(tab, ColorStateList.valueOf(fg))
            } else {
                val fg = if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
                tab.setBackgroundResource(
                    if (active) R.drawable.bg_seg_active
                    else R.drawable.bg_seg_inactive
                )
                tab.setTextColor(fg)
                tab.typeface = if (active) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
                TextViewCompat.setCompoundDrawableTintList(tab, ColorStateList.valueOf(fg))
            }
            panel.visibility = if (active) View.VISIBLE else View.GONE
        }
        if (scrollTop) {
            binding.configScrollView.post { binding.configScrollView.scrollTo(0, 0) }
        }
    }

    private fun setupConfigTabs() {
        val iconSizePx = HmiUiUtils.dp(this, 18)
        val tabs = configTabTriples()
        tabs.forEach { (tab, _, iconRes) ->
            val icon = ContextCompat.getDrawable(this, iconRes)?.mutate()
            icon?.setBounds(0, 0, iconSizePx, iconSizePx)
            tab.setCompoundDrawablesRelative(icon, null, null, null)
        }
        tabs.forEachIndexed { idx, (tab, _, _) ->
            tab.setOnClickListener { selectConfigTab(idx) }
        }
        selectConfigTab(0, scrollTop = false)
    }

    private fun capturePanelThemeRoles() {
        cachedArticleCards.clear()
        cachedInputSurfaces.clear()
        cachedHairlineDividers.clear()
        cachedSwitches.clear()
        cachedButtons.clear()
        cachedTextRoles.clear()

        val panels = listOf(
            binding.tabPanelDriving,
            binding.tabPanelAudio,
            binding.tabPanelAdvanced,
            binding.tabPanelDiag,
            binding.tabPanelGeneral
        )
        panels.forEach { panel ->
            for (i in 0 until panel.childCount) {
                val child = panel.getChildAt(i)
                if (child is LinearLayout) {
                    if (child.background != null) {
                        cachedArticleCards.add(child)
                    } else {
                        for (j in 0 until child.childCount) {
                            val sub = child.getChildAt(j)
                            if (sub is LinearLayout && sub.background != null) {
                                cachedArticleCards.add(sub)
                            }
                        }
                    }
                }
            }
        }

        cachedInputSurfaces.addAll(
            listOf(
                binding.tileConnWeb,
                binding.tileConnMqtt,
                binding.etGeminiApiKey,
                binding.tvSplitModeStatus,
                binding.tvAudioStatus,
                binding.tvTtsStatus,
                binding.tvRemoteSyncStatus,
                binding.tvGeminiLiveMcpStatus,
                binding.tvMcpAuditLog,
                binding.tvTripsSummary,
                binding.tvCameraStatus,
                binding.tvDiagnosticsOutput,
                binding.tvAdbStatus,
                binding.tvHomeAndNavStatus,
                binding.tvActiveProfileInfo,
                binding.rowCheckAdb,
                binding.rowCheckA11y,
                binding.rowCheckWazeNotif,
                binding.rowCheckAutoStart,
                binding.rowCheckMobilePair
            )
        )

        val mintButtonIds = setOf(
            R.id.btnSplitTestNow,
            R.id.btnTtsTest,
            R.id.btnSyncCloudNow,
            R.id.btnManageClips,
            R.id.btnRunDiagnostics
        )
        val dynamicPillIds = setOf(
            R.id.btnCfgSplitNative, R.id.btnCfgSplitOverlay, R.id.btnCfgSplitFreeform,
            R.id.btnCfgLaneOff, R.id.btnCfgLaneWarn, R.id.btnCfgLaneKeep, R.id.btnCfgLaneNormal, R.id.btnCfgLaneSport,
            R.id.btnCfgBrakeNormal, R.id.btnCfgBrakeSport,
            R.id.btnCfgModeEco, R.id.btnCfgModeNormal, R.id.btnCfgModeSport, R.id.btnCfgModeSnow,
            R.id.btnEqFlat, R.id.btnEqBass, R.id.btnEqVocal, R.id.btnEqRock,
            R.id.btnEqElectronic, R.id.btnEqPodcast, R.id.btnEqCabine, R.id.btnEqEstrada,
            R.id.btnEqBypass,
            R.id.tvCheckAdbStatus, R.id.tvCheckA11yStatus, R.id.tvCheckWazeNotifStatus,
            R.id.tvCheckAutoStartStatus, R.id.tvCheckMobilePairStatus, R.id.tvOtaSecurityInfo,
            R.id.tvActiveThemeBadge, R.id.tvThemeOceanBadge, R.id.tvThemeObsidianBadge,
            R.id.tvSplitEngineBadge
        )

        fun traverse(v: View) {
            when {
                v is MaterialButton -> {
                    val role = when {
                        v.id in mintButtonIds -> SettingsBtnRole.MINT
                        v.currentTextColor == ObsidianTokens.OCEAN_DEEP -> SettingsBtnRole.CYAN
                        else -> SettingsBtnRole.GHOST
                    }
                    cachedButtons.add(v to role)
                }
                v is SwitchMaterial -> cachedSwitches.add(v)
                v is EditText -> { /* handled via cachedInputSurfaces */ }
                v is TextView -> {
                    if (v.id !in dynamicPillIds) {
                        val role = when (v.currentTextColor) {
                            ObsidianTokens.OCEAN_INK -> SettingsTextRole.INK
                            ObsidianTokens.OCEAN_CYAN -> SettingsTextRole.CYAN
                            ObsidianTokens.OCEAN_MINT -> SettingsTextRole.MINT
                            else -> SettingsTextRole.MUTED
                        }
                        cachedTextRoles.add(v to role)
                    }
                }
                v is ViewGroup -> {
                    for (i in 0 until v.childCount) {
                        traverse(v.getChildAt(i))
                    }
                }
                v.background != null -> {
                    cachedHairlineDividers.add(v)
                }
            }
        }

        traverse(binding.settingsPanelsContainer)
    }

    private fun applyCockpitTheme() {
        val p = palette()
        val isOcean = p.isOcean

        binding.settingsRoot.setBackgroundColor(p.stageBg)
        HmiNavigator.applyWindowBackground(this, p.stageBg)
        binding.ivSettingsOceanBg.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.viewSettingsOceanScrim.visibility = if (isOcean) View.VISIBLE else View.GONE

        binding.oceanTopBar.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.oceanBottomDockContainer.visibility = if (isOcean) View.VISIBLE else View.GONE
        binding.obsidianTopBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianTopDivider.visibility = if (isOcean) View.GONE else View.VISIBLE
        binding.obsidianFooterBar.root.visibility = if (isOcean) View.GONE else View.VISIBLE

        val padH = HmiUiUtils.dp(this, if (isOcean) 20 else 16)
        val padV = HmiUiUtils.dp(this, if (isOcean) 14 else 12)
        binding.settingsMainGrid.setPadding(padH, padV, padH, padV)

        binding.settingsCategoryRail.setBackgroundResource(p.cardDrawableRes)
        binding.settingsSystemCapsule.setBackgroundResource(p.inputDrawableRes)
        binding.tvSystemCapsuleEyebrow.setTextColor(if (isOcean) p.cyan else p.primary)

        cachedArticleCards.forEach { it.setBackgroundResource(p.cardDrawableRes) }
        cachedInputSurfaces.forEach { it.setBackgroundResource(p.inputDrawableRes) }
        binding.etGeminiApiKey.setTextColor(p.onSurface)
        binding.etGeminiApiKey.setHintTextColor(p.outline)

        val dividerColor = if (isOcean) ObsidianTokens.OCEAN_BORDER_SUBTLE else ObsidianTokens.OUTLINE_VARIANT
        cachedHairlineDividers.forEach { it.setBackgroundColor(dividerColor) }

        cachedSwitches.forEach { sw ->
            sw.setTextColor(p.onSurface)
            if (isOcean) {
                sw.thumbDrawable = ContextCompat.getDrawable(this, R.drawable.ocean_switch_thumb)?.mutate()
                sw.trackDrawable = ContextCompat.getDrawable(this, R.drawable.ocean_switch_track)?.mutate()
                sw.thumbTintList = null
                sw.trackTintList = null
            } else {
                sw.trackTintList = ContextCompat.getColorStateList(this, R.color.switch_track_obsidian)
                sw.thumbTintList = ContextCompat.getColorStateList(this, R.color.switch_thumb_obsidian)
            }
        }

        cachedButtons.forEach { (btn, role) ->
            btn.backgroundTintList = null
            if (isOcean) {
                when (role) {
                    SettingsBtnRole.CYAN -> {
                        btn.setBackgroundResource(R.drawable.bg_ocean_pill_cyan)
                        btn.setTextColor(ObsidianTokens.OCEAN_DEEP)
                        btn.typeface = HmiFonts.SANS_BOLD
                    }
                    SettingsBtnRole.MINT -> {
                        btn.setBackgroundResource(R.drawable.bg_ocean_pill_mint)
                        btn.setTextColor(ObsidianTokens.OCEAN_DEEP)
                        btn.typeface = HmiFonts.SANS_BOLD
                    }
                    SettingsBtnRole.GHOST -> {
                        btn.setBackgroundResource(R.drawable.bg_ocean_pill_ghost)
                        btn.setTextColor(ObsidianTokens.OCEAN_INK)
                        btn.typeface = HmiFonts.SANS_REGULAR
                    }
                }
            } else {
                when (role) {
                    SettingsBtnRole.CYAN, SettingsBtnRole.MINT -> {
                        btn.setBackgroundResource(R.drawable.bg_btn_primary_obsidian)
                        btn.setTextColor(ObsidianTokens.ON_PRIMARY)
                        btn.typeface = HmiFonts.SANS_BOLD
                    }
                    SettingsBtnRole.GHOST -> {
                        btn.setBackgroundResource(R.drawable.bg_btn_secondary_obsidian)
                        btn.setTextColor(ObsidianTokens.ON_SURFACE)
                        btn.typeface = HmiFonts.SANS_BOLD
                    }
                }
            }
        }
        binding.btnDeleteAllVideos.setTextColor(ObsidianTokens.ERROR)
        binding.btnDeleteAllVideos.typeface = HmiFonts.SANS_BOLD
        binding.btnClearGeminiKey.setTextColor(p.error)
        binding.btnClearGeminiKey.typeface = HmiFonts.SANS_BOLD

        cachedTextRoles.forEach { (tv, role) ->
            val color = when (role) {
                SettingsTextRole.INK -> p.onSurface
                SettingsTextRole.MUTED -> p.onSurfaceVariant
                SettingsTextRole.CYAN -> p.cyan
                SettingsTextRole.MINT -> p.mint
            }
            tv.setTextColor(color)
        }
        binding.tvGeminiKeyLanHint.setTextColor(p.onSurfaceVariant)

        binding.tvSplitEngineBadge.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_badge_mint else R.drawable.bg_badge_glass
        )
        binding.tvSplitEngineBadge.setTextColor(p.mint)

        binding.seekBassBoost.progressTintList = ColorStateList.valueOf(p.mint)
        binding.seekBassBoost.thumbTintList = ColorStateList.valueOf(p.onSurface)
        binding.seekLoudness.progressTintList = ColorStateList.valueOf(p.cyan)
        binding.seekLoudness.thumbTintList = ColorStateList.valueOf(p.onSurface)

        selectConfigTab(activeConfigTabIndex, scrollTop = false)
        refreshThemeSelectionUi()
        refreshPresetPillHighlights()
        refreshConnectivityTiles()
        refreshInitialChecklist()
        binding.tvOtaSecurityInfo.setTextColor(p.mint)
        companionService?.let { svc ->
            renderAdbState(svc.adbClient.connectionState.value)
            rebuildEqBandSliders()
        }
        renderVehicleSnapshot((companionService?.stateStore ?: localFallbackState).current)
    }

    private fun refreshPresetPillHighlights() {
        val p = palette()
        val isOcean = p.isOcean

        fun styleCyanPill(btn: TextView, active: Boolean) {
            if (isOcean) {
                btn.setBackgroundResource(if (active) R.drawable.bg_ocean_pill_cyan else R.drawable.bg_ocean_pill_ghost)
                btn.setTextColor(if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
                btn.typeface = HmiFonts.sans(active)
            } else {
                btn.setBackgroundResource(if (active) R.drawable.bg_seg_active else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                btn.typeface = if (active) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
            }
        }

        fun styleMintPill(btn: TextView, active: Boolean) {
            if (isOcean) {
                btn.setBackgroundResource(if (active) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost)
                btn.setTextColor(if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK)
                btn.typeface = HmiFonts.sans(active)
            } else {
                btn.setBackgroundResource(if (active) R.drawable.bg_seg_active else R.drawable.bg_btn_secondary_obsidian)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                btn.typeface = if (active) HmiFonts.SANS_BOLD else HmiFonts.SANS_MEDIUM
            }
        }

        binding.splitModeSegTrack.setBackgroundResource(
            if (isOcean) R.drawable.bg_ocean_seg_container else R.drawable.bg_seg_container
        )
        fun styleSplitSegPill(btn: TextView, active: Boolean) {
            if (isOcean) {
                if (active) btn.setBackgroundResource(R.drawable.bg_ocean_seg_btn_cyan) else btn.background = null
                btn.setTextColor(if (active) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_MUTED)
                btn.typeface = HmiFonts.sans(active)
            } else {
                btn.setBackgroundResource(if (active) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
                btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                btn.typeface = HmiFonts.SANS_BOLD
            }
        }

        val laneMode = prefs.laneAssistMode
        styleCyanPill(binding.btnCfgLaneOff, laneMode.equals("Off", ignoreCase = true))
        styleCyanPill(binding.btnCfgLaneWarn, laneMode.equals("Avisos", ignoreCase = true))
        styleCyanPill(
            binding.btnCfgLaneKeep,
            laneMode.equals("Manutencao", ignoreCase = true) || laneMode.equals("Manutenção", ignoreCase = true)
        )
        val laneFeel = prefs.laneAssistFeel
        styleCyanPill(binding.btnCfgLaneNormal, !laneFeel.equals("Sport", ignoreCase = true))
        styleCyanPill(binding.btnCfgLaneSport, laneFeel.equals("Sport", ignoreCase = true))

        val brakeFeel = prefs.brakeFeel
        styleCyanPill(binding.btnCfgBrakeNormal, !brakeFeel.equals("Sport", ignoreCase = true))
        styleCyanPill(binding.btnCfgBrakeSport, brakeFeel.equals("Sport", ignoreCase = true))

        val driveMode = prefs.driveMode
        styleCyanPill(binding.btnCfgModeEco, driveMode.equals("Eco", ignoreCase = true))
        styleCyanPill(binding.btnCfgModeNormal, driveMode.equals("Normal", ignoreCase = true))
        styleCyanPill(binding.btnCfgModeSport, driveMode.equals("Sport", ignoreCase = true))
        styleCyanPill(binding.btnCfgModeSnow, driveMode.equals("Neve", ignoreCase = true) || driveMode.equals("Snow", ignoreCase = true))

        val splitMode = prefs.splitMode
        styleSplitSegPill(
            binding.btnCfgSplitNative,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_NATIVE
        )
        styleSplitSegPill(
            binding.btnCfgSplitOverlay,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_OVERLAY
        )
        styleSplitSegPill(
            binding.btnCfgSplitFreeform,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_FREEFORM
        )
        val splitLabel = HmiUiUtils.formatSplitButtonLabel(prefs)
        binding.oceanConfigBottomDock.tvOceanSplit.text = splitLabel
        binding.obsidianFooterBar.btnQuickSplit.text = splitLabel

        val eqPreset = prefs.eqPreset
        listOf(
            binding.btnEqFlat to "Flat",
            binding.btnEqBass to "Bass",
            binding.btnEqVocal to "Vocal",
            binding.btnEqRock to "Rock",
            binding.btnEqElectronic to "Electronic",
            binding.btnEqPodcast to "Podcast",
            binding.btnEqCabine to "Cabine",
            binding.btnEqEstrada to "Estrada"
        ).forEach { (btn, name) ->
            styleMintPill(btn, !eqBypassed && name.equals(eqPreset, ignoreCase = true))
        }
        binding.btnEqBypass.text = if (eqBypassed) "A/B Bypass ON" else "A/B Bypass"
        binding.btnEqBypass.backgroundTintList = null
        styleCyanPill(binding.btnEqBypass, eqBypassed)
    }

    private fun toast(msg: String) {
        AppToast.show(this, msg)
    }
}

private inline fun <T, R> Result<T>.flatMap(transform: (T) -> Result<R>): Result<R> {
    return fold(onSuccess = { transform(it) }, onFailure = { Result.failure(it) })
}
