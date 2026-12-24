package br.com.songplus.companion.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.adb.AdbConnectionState
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.databinding.ActivityMainBinding
import br.com.songplus.companion.extras.OtaUpdateChecker
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.service.SongPlusAccessibilityService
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
    private var adbStateJob: Job? = null
    private var tripSummaryJob: Job? = null
    private var cameraStatusJob: Job? = null
    private var cloudSyncStatusJob: Job? = null
    private var ttsStatusJob: Job? = null
    private var mcpAuditJob: Job? = null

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

        binding.tvHeaderTitle.text = "Configurações · v${BuildConfig.VERSION_NAME}"
        binding.tvExtrasLog.text = "Versão atual: ${BuildConfig.VERSION_NAME} · Song Plus DM-i DiLink 3.0"

        setupConfigTabs()

        val svcIntent = Intent(this, CompanionService::class.java).apply {
            action = CompanionService.ACTION_START
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        binding.btnOpenLauncher.setOnClickListener {
            persistTextFields()
            startActivity(Intent(this, LauncherActivity::class.java))
        }

        setupAdbAndHomeControls()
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
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        SystemNavBarController.applyActivityBottomBarInsets(this, binding.root, prefs)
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

    private fun renderAdbState(state: AdbConnectionState) {
        when (state) {
            is AdbConnectionState.Connected -> {
                binding.tvAdbStatus.text = "● Conectado (${state.host}:${state.port})"
                binding.tvAdbStatus.setTextColor(ObsidianTokens.PRIMARY)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Reconectar"
            }
            is AdbConnectionState.Connecting -> {
                binding.tvAdbStatus.text = "◌ Conectando (${state.host}:${state.port})..."
                binding.tvAdbStatus.setTextColor(ObsidianTokens.EV_CYAN)
                binding.btnConnectAdb.isEnabled = false
                binding.btnConnectAdb.text = "Conectando..."
            }
            is AdbConnectionState.Error -> {
                binding.tvAdbStatus.text = "● Erro (${state.host}:${state.port}): ${state.message}"
                binding.tvAdbStatus.setTextColor(ObsidianTokens.WARNING)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Conectar agora"
            }
            is AdbConnectionState.Disconnected -> {
                val suffix = state.reason?.let { " · $it" }.orEmpty()
                binding.tvAdbStatus.text = "○ Desconectado (${state.host}:${state.port})$suffix"
                binding.tvAdbStatus.setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                binding.btnConnectAdb.isEnabled = true
                binding.btnConnectAdb.text = "Conectar agora"
            }
        }
        refreshSplitModeStatus()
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
            binding.btnEnableHomeAdb.text = if (a11yActive) "Casa Ativa ✓" else "Ativar Casa (1 toque)"

            binding.switchCustomNavBar.isChecked = prefs.customNavBarEnabled
            binding.switchHideSystemNavBar.isChecked = prefs.hideSystemNavBarViaAdb
            refreshHomeAndNavStatus()

            binding.switchAutoContext.isChecked = prefs.autoSwitchContext
            binding.switchEco.isChecked = prefs.ecoModeEnabled
            binding.switchHighRegen.isChecked = prefs.highRegenEnabled
            binding.switchOnlyPark.isChecked = prefs.applyOnlyInPark
            binding.switchAutoBoot.isChecked = prefs.autoApplyOnBoot
            binding.switchSplitResizeHandle.isChecked = prefs.splitResizeHandleEnabled
            binding.switchSplitAutoBoot.isChecked = prefs.autoLaunchSplitOnBoot

            binding.switchHotDayStart.isChecked = prefs.hotDayStartEnabled
            binding.switchSeatAuto.isChecked = prefs.seatAutoTempEnabled
            binding.switchKeepWifiOn.isChecked = prefs.keepWifiOn

            binding.switchAutoTripTracking.isChecked = prefs.autoTripTrackingEnabled
            binding.switchShowTripSummaryOnPark.isChecked = prefs.showTripSummaryOnPark
            binding.switchRouteTracking.isChecked = prefs.routeTrackingEnabled

            binding.switchDashcam.isChecked = prefs.dashcamEnabled
            binding.switchSentry.isChecked = prefs.sentryEnabled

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
            refreshPresetPillHighlights()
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

        binding.switchCustomNavBar.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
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
        binding.tvHomeAndNavStatus.text = "Home: $homeLabel · Acessibilidade: $a11yLabel\nBarra inferior: $barLabel (${prefs.systemNavBarHideMode})"
    }

    private fun openAccessibilitySettingsFallback() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            toast("Abra Configurações > Acessibilidade e ative 'Song Plus Companion'.")
        }
    }

    private fun showEditCommandsDialog() {
        val actions = listOf("PARK_CHECK" to "Verificar marcha P (Park)") +
            VehicleAction.entries.map { it.key to it.label }
        val labels = actions.map { (k, label) ->
            val saved = if (prefs.getCommand(k).isNotBlank()) " ✓" else ""
            "$label ($k)$saved"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Calibrar Comandos (13.1.32.2608)")
            .setItems(labels) { _, which ->
                val (key, label) = actions[which]
                val input = EditText(this).apply {
                    hint = "Ex: settings put system ... ou service call ..."
                    setText(prefs.getCommand(key))
                }
                AlertDialog.Builder(this)
                    .setTitle(label)
                    .setView(input)
                    .setPositiveButton("Salvar") { _, _ ->
                        prefs.setCommand(key, input.text.toString())
                        toast("Comando '$key' salvo!")
                    }
                    .setNegativeButton("Cancelar", null)
                    .show()
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun setupProfileAndOverlayControls() {
        binding.switchAutoContext.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoSwitchContext = checked
        }

        binding.btnSwitchProfile.setOnClickListener {
            val profiles = profileRepo.loadAll()
            val labels = profiles.map { "${it.name} (${it.driveMode})" }.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Trocar Perfil de Motorista")
                .setItems(labels) { _, which ->
                    profileRepo.setActive(profiles[which].id, prefs)
                    syncUiFromPrefs()
                    toast("Perfil ativo: ${profiles[which].name}")
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        binding.btnManageOverlays.setOnClickListener {
            val labels = arrayOf(
                "Quick Button Flutuante: ${if (prefs.floatingQuickButtonEnabled) "ON" else "OFF"}",
                "Mini-Janela de Telemetria: ${if (prefs.floatingTelemetryEnabled) "ON" else "OFF"}",
                "Alça de Redimensionamento do Split: ${if (prefs.splitResizeHandleEnabled) "ON" else "OFF"}"
            )
            AlertDialog.Builder(this)
                .setTitle("Overlays Flutuantes")
                .setItems(labels) { _, which ->
                    when (which) {
                        0 -> prefs.floatingQuickButtonEnabled = !prefs.floatingQuickButtonEnabled
                        1 -> prefs.floatingTelemetryEnabled = !prefs.floatingTelemetryEnabled
                        2 -> prefs.splitResizeHandleEnabled = !prefs.splitResizeHandleEnabled
                    }
                    companionService?.syncOverlays()
                    syncUiFromPrefs()
                    toast("Overlays atualizados.")
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun refreshProfileInfo() {
        val active = profileRepo.getActive(prefs)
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

        binding.btnSplitTestNow.setOnClickListener {
            val svc = companionService
            if (svc == null) {
                toast("Serviço ainda inicializando...")
                return@setOnClickListener
            }
            val modeLabel = br.com.songplus.companion.split.FreeformSplitManager.splitModeShortLabel(prefs.splitMode)
            binding.tvSplitLog.text = "Abrindo $modeLabel..."
            lifecycleScope.launch {
                val res = svc.splitManager.launchCustomSplit()
                binding.tvSplitLog.text = res.message
                toast(res.message.lines().firstOrNull().orEmpty().ifBlank { "Split concluído." })
            }
        }

        binding.btnSplitConfigureApps.setOnClickListener {
            val repo = companionService?.splitPresetRepo ?: br.com.songplus.companion.data.SplitPresetRepository(this)
            SplitDialogs.showSplitComposerDialog(
                context = this,
                prefs = prefs,
                splitPresetRepo = repo
            ) { pkg1, pkg2, ratio, orientation ->
                prefs.app1Package = pkg1
                prefs.app2Package = pkg2
                prefs.splitRatioPercent = ratio
                prefs.splitOrientation = orientation
                refreshSplitModeStatus()
                refreshPresetPillHighlights()
                val svc = companionService ?: return@showSplitComposerDialog
                binding.tvSplitLog.text = "Abrindo Split..."
                lifecycleScope.launch {
                    val res = svc.splitManager.launchCustomSplit(
                        app1Pkg = pkg1,
                        app2Pkg = pkg2,
                        ratioPercent = ratio,
                        orientation = orientation
                    )
                    binding.tvSplitLog.text = res.message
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
                    startActivity(Intent(this, RouteMapActivity::class.java))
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
            startActivity(Intent(this, RouteMapActivity::class.java))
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
            companionService?.stateStore?.update { it.copy(dashcamRecording = checked) }
            reconcileCameraEngine()
        }
        binding.switchSentry.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.sentryEnabled = checked
            companionService?.stateStore?.update { it.copy(sentryArmed = checked) }
            reconcileCameraEngine()
        }

        binding.btnProbeCameras.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val descs = svc.dashcamManager.describeCameras()
            if (descs.isEmpty()) {
                binding.tvCameraStatus.text =
                    "Câmeras Camera2: nenhuma ID padrão exposta (verifique HAL BYD no Diagnóstico)."
                return@setOnClickListener
            }
            val labels = (listOf("Automático (Externa → Traseira → Frontal)") + descs.map { it.displayLabel() }).toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Selecionar Câmera (Dashcam/Sentinela)")
                .setItems(labels) { _, which ->
                    prefs.dashcamCameraId = if (which == 0) "" else descs[which - 1].id
                    val chosen = svc.dashcamManager.resolvePreferredCamera(descs)
                    binding.tvCameraStatus.text = chosen?.let { "Selecionada: ${it.displayLabel()}" } ?: "Auto"
                    if (prefs.dashcamEnabled || prefs.sentryEnabled) {
                        reconcileCameraEngine()
                    }
                    toast(if (which == 0) "Seleção automática de câmera ativada." else "Câmera ${descs[which - 1].id} selecionada.")
                }
                .setNegativeButton("Fechar", null)
                .show()
        }

        binding.btnSaveCameraEvent.setOnClickListener {
            val saved = companionService?.dashcamEngine?.saveManualEventClip()
            if (saved != null) {
                toast("Evento protegido em Sentinela: ${saved.name}")
            } else {
                toast("Nenhum clipe gravado ainda para proteger.")
            }
        }

        binding.btnManageClips.setOnClickListener {
            showSavedClipsDialog()
        }
    }

    private fun observeCameraStatus() {
        cameraStatusJob?.cancel()
        val svc = companionService ?: return
        cameraStatusJob = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                svc.dashcamEngine.status.collectLatest { status ->
                    val count = svc.dashcamManager.listClips().size
                    val mb = svc.dashcamManager.totalStorageBytes() / (1024.0 * 1024.0)
                    binding.tvCameraStatus.text = "$status · $count clipe(s) (${"%.1f".format(mb)} MB)"
                }
            }
        }
    }

    private fun reconcileCameraEngine() {
        val svc = companionService ?: return
        if ((prefs.dashcamEnabled || prefs.sentryEnabled) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        val (_, msg) = svc.dashcamEngine.syncFromPrefs()
        binding.tvCameraStatus.text = msg
        toast(msg)
    }

    private fun showSavedClipsDialog() {
        val mgr = companionService?.dashcamManager ?: return
        val clips = mgr.listClips()
        if (clips.isEmpty()) {
            toast("Nenhum clipe MP4 salvo ainda.")
            return
        }
        val labels = clips.map { c ->
            val tag = if (c.isSentry) "🔒 SENTINELA" else "LOOP"
            val date = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale("pt", "BR"))
                .format(java.util.Date(c.timestampMs))
            "$tag · $date · ${c.formattedSize()}\n${c.name}"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Clipes salvos (${clips.size})")
            .setItems(labels) { _, which ->
                val clip = clips[which]
                val actions = if (clip.isSentry) {
                    arrayOf("Reproduzir vídeo", "Compartilhar MP4", "Excluir clipe")
                } else {
                    arrayOf("Reproduzir vídeo", "Compartilhar MP4", "Proteger (Sentinela)", "Excluir clipe")
                }
                AlertDialog.Builder(this)
                    .setTitle(clip.name)
                    .setItems(actions) { _, act ->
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
                            }
                            else -> {
                                if (mgr.deleteClip(clip.path)) toast("Clipe excluído.")
                                else toast("Erro ao excluir clipe.")
                            }
                        }
                    }
                    .setNegativeButton("Voltar", null)
                    .show()
            }
            .setNegativeButton("Fechar", null)
            .show()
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
            if (!isSyncingUi) prefs.mqttEnabled = checked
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
        }
        binding.btnBackupRestore.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            val res = svc.backupManager.loadLatestBackupFile().flatMap { svc.backupManager.importAllJson(it) }
            if (res.isSuccess) syncUiFromPrefs()
            binding.tvExtrasLog.text = if (res.isSuccess) "Backup restaurado!" else "Erro: ${res.exceptionOrNull()?.message}"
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

    private fun updateRemoteSyncStatusLabel() {
        val svc = companionService ?: return
        val localUrl = svc.getLocalServerUrl()
        val st = svc.cloudSyncManager.syncStatus.value
        val err = st.lastError?.let { " · $it" }.orEmpty()
        binding.tvRemoteSyncStatus.text =
            "Web: $localUrl · Nuvem: ${st.state} (${st.syncCount} envio(s))$err"
    }

    private fun showConnectedCredentialsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }
        val etCloudUrl = EditText(this).apply { hint = "URL Nuvem / Firebase RTDB (ex: https://...firebaseio.com/songplus)"; setText(prefs.cloudSyncUrl) }
        val etApiToken = EditText(this).apply { hint = "Token de API / Secret (opcional, recomendado)"; setText(prefs.remoteApiToken) }
        val etTunnelUrl = EditText(this).apply { hint = "URL Túnel/Cloudflare/Tailscale (ex: https://carro.trycloudflare.com)"; setText(prefs.webTunnelUrl) }
        val etIntervalSec = EditText(this).apply {
            hint = "Intervalo sync nuvem em seg (5-300)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.cloudSyncIntervalSec.toString())
        }
        val etTgToken = EditText(this).apply { hint = "Telegram Bot Token"; setText(prefs.telegramBotToken) }
        val etTgChat = EditText(this).apply { hint = "Telegram Chat ID"; setText(prefs.telegramChatId) }
        val etMqttHost = EditText(this).apply { hint = "MQTT Broker Host"; setText(prefs.mqttHost) }
        val etBtMac = EditText(this).apply { hint = "MACs BT confiáveis (vírgula)"; setText(prefs.proximityTrustedMacs) }
        val etHomeSsid = EditText(this).apply { hint = "Wi-Fi de casa (backup LAN)"; setText(prefs.homeWifiSsid) }
        val etLanUrl = EditText(this).apply { hint = "URL Backup NAS/LAN"; setText(prefs.lanBackupUrl) }
        listOf(
            etCloudUrl, etApiToken, etTunnelUrl, etIntervalSec,
            etTgToken, etTgChat, etMqttHost, etBtMac, etHomeSsid, etLanUrl
        ).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Credenciais, Nuvem & App Celular")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("Salvar") { _, _ ->
                prefs.cloudSyncUrl = etCloudUrl.text.toString()
                prefs.remoteApiToken = etApiToken.text.toString()
                prefs.webTunnelUrl = etTunnelUrl.text.toString()
                etIntervalSec.text.toString().toIntOrNull()?.let { prefs.cloudSyncIntervalSec = it }
                prefs.telegramBotToken = etTgToken.text.toString()
                prefs.telegramChatId = etTgChat.text.toString()
                prefs.mqttHost = etMqttHost.text.toString()
                prefs.proximityTrustedMacs = etBtMac.text.toString()
                prefs.homeWifiSsid = etHomeSsid.text.toString()
                prefs.lanBackupUrl = etLanUrl.text.toString()
                updateRemoteSyncStatusLabel()
                toast("Configurações salvas!")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun setupAudioControls() {
        binding.switchEqEnabled.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            // Always persist directly first (never depends on service binding)
            prefs.eqEnabled = checked
            val svc = companionService
            svc?.audioManager?.setEnabled(checked)
            binding.tvAudioStatus.text = svc?.audioManager?.lastStatusMessage
                ?: if (checked) "Bass Booster & EQ: ATIVO (aguardando serviço)" else "Bass Booster & EQ: DESATIVADO"

            // Auto-scan active YouTube ReVanced / Spotify AudioFlinger sessions when turning ON
            if (checked && svc != null) {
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
            val svc = companionService
            if (svc != null) {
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
            toast(if (key.isNotEmpty()) "Chave da API Gemini salva ✓" else "Chave da API Gemini removida.")
        }

        binding.btnTtsModel.setOnClickListener {
            val models = br.com.songplus.companion.tts.GeminiTtsClient.AVAILABLE_MODELS
            val labels = (models.map { it.second } + "Outro modelo (digitar)...").toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Modelo Gemini TTS")
                .setItems(labels) { _, which ->
                    if (which < models.size) {
                        prefs.geminiTtsModel = models[which].first
                        binding.btnTtsModel.text = "Modelo: ${prefs.geminiTtsModel}"
                        toast("Modelo selecionado: ${prefs.geminiTtsModel}")
                    } else {
                        val input = EditText(this).apply {
                            setText(prefs.geminiTtsModel)
                            hint = "ex.: gemini-3.8-flash-lite-tts"
                        }
                        AlertDialog.Builder(this)
                            .setTitle("Informar ID do modelo Gemini TTS")
                            .setView(input)
                            .setPositiveButton("Salvar") { _, _ ->
                                val chosen = input.text?.toString()?.trim().orEmpty()
                                if (chosen.isNotEmpty()) {
                                    prefs.geminiTtsModel = chosen
                                    binding.btnTtsModel.text = "Modelo: ${prefs.geminiTtsModel}"
                                }
                            }
                            .setNegativeButton("Cancelar", null)
                            .show()
                    }
                }
                .setNegativeButton("Fechar", null)
                .show()
        }

        binding.btnTtsVoice.setOnClickListener {
            val voices = br.com.songplus.companion.tts.GeminiTtsClient.AVAILABLE_VOICES.toTypedArray()
            AlertDialog.Builder(this)
                .setTitle("Voz Gemini (pt-BR)")
                .setItems(voices) { _, which ->
                    prefs.geminiTtsVoice = voices[which]
                    binding.btnTtsVoice.text = "Voz: ${prefs.geminiTtsVoice}"
                    toast("Voz selecionada: ${prefs.geminiTtsVoice}")
                }
                .setNegativeButton("Fechar", null)
                .show()
        }

        binding.btnTtsTest.setOnClickListener {
            val typedKey = binding.etGeminiApiKey.text?.toString()?.trim().orEmpty()
            if (typedKey != prefs.geminiApiKey) {
                prefs.geminiApiKey = typedKey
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
            if (typedKey != prefs.geminiApiKey) {
                prefs.geminiApiKey = typedKey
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
        val container = binding.eqBandsContainer
        container.removeAllViews()
        val bands = companionService?.audioManager?.getBands().orEmpty()
        if (bands.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "Equalizador aguardando serviço de áudio..."
                textSize = 12f
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
            })
            return
        }

        for (band in bands) {
            val range = (band.maxMb - band.minMb).coerceAtLeast(1)
            val freqLabel = if (band.centerFreqHz >= 1000) "${band.centerFreqHz / 1000} kHz" else "${band.centerFreqHz} Hz"
            val label = TextView(this).apply {
                text = "$freqLabel: ${"%.1f".format(band.currentMb / 100.0)} dB"
                setTextColor(ObsidianTokens.ON_SURFACE)
                textSize = 12f
            }

            val seek = SeekBar(this).apply {
                max = range
                progress = (band.currentMb - band.minMb).coerceIn(0, range)
                progressTintList = android.content.res.ColorStateList.valueOf(ObsidianTokens.PRIMARY)
                thumbTintList = android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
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

            container.addView(label)
            container.addView(seek)
        }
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
        val timeoutTxt = if (prefs.geminiLiveIdleTimeoutSec == 0) "Contínuo (sem timeout)" else "${prefs.geminiLiveIdleTimeoutSec}s silêncio"
        val mcpEndpoint = companionService?.let { "${it.getLocalServerUrl().trimEnd('/')}/mcp" } ?: "http://<IP>:${prefs.webServerPort}/mcp"
        val mcpTxt = if (prefs.mcpHttpEnabled) "MCP HTTP ON ($mcpEndpoint)" else "MCP HTTP OFF (somente in-process)"
        binding.tvGeminiLiveMcpStatus.text = "$keyTxt · ${prefs.geminiLiveModel} · Voz ${prefs.geminiLiveVoice} · $timeoutTxt\n$mcpTxt"
    }

    private fun showGeminiLiveConfigDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }
        val etApiKey = EditText(this).apply {
            hint = "Gemini API Key (compartilhada com TTS)"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.geminiApiKey)
        }
        val etModel = EditText(this).apply {
            hint = "Modelo Live (ex: models/gemini-live-1)"
            setText(prefs.geminiLiveModel)
        }
        val etVoice = EditText(this).apply {
            hint = "Voz (ex: Aoede, Kore, Puck, Charon)"
            setText(prefs.geminiLiveVoice)
        }
        val etTimeout = EditText(this).apply {
            hint = "Timeout silêncio em seg (0 = nunca fechar)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(prefs.geminiLiveIdleTimeoutSec.toString())
        }
        listOf(etApiKey, etModel, etVoice, etTimeout).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Configurar Gemini Live")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("Salvar") { _, _ ->
                prefs.geminiApiKey = etApiKey.text.toString()
                prefs.geminiLiveModel = etModel.text.toString()
                prefs.geminiLiveVoice = etVoice.text.toString()
                etTimeout.text.toString().toIntOrNull()?.let { prefs.geminiLiveIdleTimeoutSec = it }
                if (binding.etGeminiApiKey.text?.toString() != prefs.geminiApiKey) {
                    binding.etGeminiApiKey.setText(prefs.geminiApiKey)
                }
                refreshGeminiLiveMcpStatus()
                refreshTtsStatusLine()
                toast("Configurações Gemini Live salvas!")
            }
            .setNegativeButton("Cancelar", null)
            .show()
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
    }

    private fun setupConfigTabs() {
        val tabs = listOf(
            binding.tabConfigGeneral to binding.tabPanelGeneral,
            binding.tabConfigDriving to binding.tabPanelDriving,
            binding.tabConfigAudio to binding.tabPanelAudio,
            binding.tabConfigAdvanced to binding.tabPanelAdvanced
        )

        fun selectTab(activeIndex: Int) {
            tabs.forEachIndexed { idx, (tab, panel) ->
                val active = idx == activeIndex
                tab.setBackgroundResource(
                    if (active) br.com.songplus.companion.R.drawable.bg_seg_active
                    else br.com.songplus.companion.R.drawable.bg_seg_inactive
                )
                tab.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT)
                panel.visibility = if (active) android.view.View.VISIBLE else android.view.View.GONE
            }
            binding.configScrollView.post { binding.configScrollView.scrollTo(0, 0) }
        }

        tabs.forEachIndexed { idx, (tab, _) ->
            tab.setOnClickListener { selectTab(idx) }
        }
        selectTab(0)
    }

    private fun refreshPresetPillHighlights() {
        fun stylePill(btn: TextView, active: Boolean) {
            btn.setBackgroundResource(
                if (active) br.com.songplus.companion.R.drawable.bg_btn_primary_obsidian
                else br.com.songplus.companion.R.drawable.bg_btn_secondary_obsidian
            )
            btn.setTextColor(if (active) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE)
        }

        val laneMode = prefs.laneAssistMode
        stylePill(binding.btnCfgLaneOff, laneMode.equals("Off", ignoreCase = true))
        stylePill(binding.btnCfgLaneWarn, laneMode.equals("Avisos", ignoreCase = true))
        stylePill(
            binding.btnCfgLaneKeep,
            laneMode.equals("Manutencao", ignoreCase = true) || laneMode.equals("Manutenção", ignoreCase = true)
        )
        val laneFeel = prefs.laneAssistFeel
        stylePill(binding.btnCfgLaneNormal, !laneFeel.equals("Sport", ignoreCase = true))
        stylePill(binding.btnCfgLaneSport, laneFeel.equals("Sport", ignoreCase = true))

        val brakeFeel = prefs.brakeFeel
        stylePill(binding.btnCfgBrakeNormal, !brakeFeel.equals("Sport", ignoreCase = true))
        stylePill(binding.btnCfgBrakeSport, brakeFeel.equals("Sport", ignoreCase = true))

        val driveMode = prefs.driveMode
        stylePill(binding.btnCfgModeEco, driveMode.equals("Eco", ignoreCase = true))
        stylePill(binding.btnCfgModeNormal, driveMode.equals("Normal", ignoreCase = true))
        stylePill(binding.btnCfgModeSport, driveMode.equals("Sport", ignoreCase = true))

        val splitMode = prefs.splitMode
        stylePill(
            binding.btnCfgSplitNative,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_NATIVE
        )
        stylePill(
            binding.btnCfgSplitOverlay,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_OVERLAY
        )
        stylePill(
            binding.btnCfgSplitFreeform,
            splitMode == br.com.songplus.companion.split.FreeformSplitManager.MODE_FREEFORM
        )

        val eqPreset = prefs.eqPreset
        listOf(
            binding.btnEqFlat to "Flat",
            binding.btnEqBass to "Bass",
            binding.btnEqVocal to "Vocal",
            binding.btnEqRock to "Rock"
        ).forEach { (btn, name) ->
            stylePill(btn, name.equals(eqPreset, ignoreCase = true))
        }
    }

    private fun toast(msg: String) {
        AppToast.show(this, msg)
    }
}

private inline fun <T, R> Result<T>.flatMap(transform: (T) -> Result<R>): Result<R> {
    return fold(onSuccess = { transform(it) }, onFailure = { Result.failure(it) })
}
