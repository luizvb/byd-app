package br.com.songplus.companion.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.BuildConfig
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.SplitPreset
import br.com.songplus.companion.data.SplitPresetRepository
import br.com.songplus.companion.data.TripAndBatteryRepository
import br.com.songplus.companion.databinding.ActivityMainBinding
import br.com.songplus.companion.extras.OtaUpdateChecker
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.service.SongPlusAccessibilityService
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: AppPrefs
    private lateinit var profileRepo: DriverProfileRepository
    private lateinit var splitPresetRepo: SplitPresetRepository
    private lateinit var tripRepo: TripAndBatteryRepository

    private var companionService: CompanionService? = null
    private var bound = false
    private var isSyncingUi = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? CompanionService.LocalBinder ?: return
            companionService = binder.getService()
            bound = true
            binding.tvAudioStatus.text = companionService?.audioManager?.lastStatusMessage
            rebuildEqBandSliders()
            refreshTripsSummary()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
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
        splitPresetRepo = SplitPresetRepository(this)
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
        setupClimateControls()
        setupSplitScreenControls()
        setupTripsAndCameraControls()
        setupConnectedAndExtrasControls()
        setupAudioControls()
        setupDiagnosticsControls()

        syncUiFromPrefs()
        refreshPresetPillHighlights()
    }

    override fun onResume() {
        super.onResume()
        syncUiFromPrefs()
        refreshPresetPillHighlights()
        companionService?.audioManager?.let {
            binding.tvAudioStatus.text = it.lastStatusMessage
            rebuildEqBandSliders()
        }
    }

    override fun onPause() {
        persistTextFields()
        super.onPause()
    }

    override fun onDestroy() {
        persistTextFields()
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun persistTextFields() {
        if (!::binding.isInitialized || !::prefs.isInitialized) return
        val pkg1 = binding.etApp1.text?.toString()?.trim().orEmpty()
        val pkg2 = binding.etApp2.text?.toString()?.trim().orEmpty()
        if (pkg1.isNotBlank()) prefs.app1Package = pkg1
        if (pkg2.isNotBlank()) prefs.app2Package = pkg2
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

            binding.switchAutoContext.isChecked = prefs.autoSwitchContext
            binding.switchEco.isChecked = prefs.ecoModeEnabled
            binding.switchHighRegen.isChecked = prefs.highRegenEnabled
            binding.switchOnlyPark.isChecked = prefs.applyOnlyInPark
            binding.switchAutoBoot.isChecked = prefs.autoApplyOnBoot

            binding.switchHotDayStart.isChecked = prefs.hotDayStartEnabled
            binding.switchSeatAuto.isChecked = prefs.seatAutoTempEnabled
            binding.switchKeepWifiOn.isChecked = prefs.keepWifiOn

            if (binding.etApp1.text.toString().trim() != prefs.app1Package) {
                binding.etApp1.setText(prefs.app1Package)
            }
            val resolvedApp2 = if (prefs.app2Package == "com.google.android.youtube") {
                FreeformSplitManager.resolveBestYouTubePackage(this).also { best ->
                    if (best != prefs.app2Package) prefs.app2Package = best
                }
            } else {
                prefs.app2Package
            }
            if (binding.etApp2.text.toString().trim() != resolvedApp2) {
                binding.etApp2.setText(resolvedApp2)
            }

            binding.seekSplitRatio.progress = (prefs.splitRatioPercent - 30).coerceIn(0, 50)
            binding.tvSplitRatio.text =
                "Proporção: ${prefs.splitRatioPercent}% App 1 / ${100 - prefs.splitRatioPercent}% App 2"
            binding.switchAutoSplitBoot.isChecked = prefs.autoLaunchSplitOnBoot

            binding.switchDashcam.isChecked = prefs.dashcamEnabled
            binding.switchSentry.isChecked = prefs.sentryEnabled

            binding.switchWebServer.isChecked = prefs.webServerEnabled
            binding.switchMqtt.isChecked = prefs.mqttEnabled
            binding.switchTelegram.isChecked = prefs.telegramAlertsEnabled
            binding.switchProximity.isChecked = prefs.proximityEnabled

            binding.switchEqEnabled.isChecked = prefs.eqEnabled
            binding.seekBassBoost.progress = prefs.bassBoostStrength
            binding.seekLoudness.progress = prefs.loudnessGainMb
            binding.tvBassLevel.text = "Bass Boost: ${prefs.bassBoostStrength / 10}%"
            binding.tvLoudnessLevel.text =
                "Ganho de Volume (Loudness): ${"%.1f".format(prefs.loudnessGainMb / 100.0)} dB"

            refreshProfileInfo()
            refreshTripsSummary()
        } finally {
            isSyncingUi = false
        }
    }

    private fun setupAdbAndHomeControls() {
        binding.btnConnectAdb.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            binding.tvAdbStatus.text = "Conectando em ${prefs.adbHost}:${prefs.adbPort}..."
            lifecycleScope.launch {
                val res = svc.adbClient.connect(prefs.adbHost, prefs.adbPort)
                binding.tvAdbStatus.text = if (res.isSuccess) {
                    "Status: conectado (${prefs.adbHost}:${prefs.adbPort})"
                } else {
                    "Erro ADB: ${res.exceptionOrNull()?.message}"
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
            binding.tvAdbStatus.text = "Habilitando botão Casa via Acessibilidade ADB..."
            lifecycleScope.launch {
                val (ok, msg) = svc.enableHomeAccessibilityViaAdb()
                binding.tvAdbStatus.text = msg
                syncUiFromPrefs()
                toast(msg)
                if (!ok) {
                    openAccessibilitySettingsFallback()
                }
            }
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
            val labels = profiles.map { "M${it.seatMemorySlot} · ${it.name} (${it.driveMode})" }.toTypedArray()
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
                "Mini-Janela de Telemetria: ${if (prefs.floatingTelemetryEnabled) "ON" else "OFF"}"
            )
            AlertDialog.Builder(this)
                .setTitle("Overlays Flutuantes")
                .setItems(labels) { _, which ->
                    if (which == 0) prefs.floatingQuickButtonEnabled = !prefs.floatingQuickButtonEnabled
                    if (which == 1) prefs.floatingTelemetryEnabled = !prefs.floatingTelemetryEnabled
                    companionService?.syncOverlays()
                    toast("Overlays atualizados.")
                }
                .setNegativeButton("Fechar", null)
                .show()
        }
    }

    private fun refreshProfileInfo() {
        val active = profileRepo.getActive(prefs)
        binding.tvActiveProfileInfo.text =
            "Ativo: ${active.name} (${active.driveMode} · ${if (active.highRegen) "Regen Alto" else "Regen Padrão"} · Banco M${active.seatMemorySlot})"
    }

    private fun setupAutomationControls() {
        binding.switchEco.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.ecoModeEnabled = checked
            if (checked) prefs.driveMode = "Eco"
            companionService?.stateStore?.update { it.copy(driveMode = prefs.driveMode) }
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

        binding.btnApplyAutomation.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            binding.tvAutomationLog.text = "Aplicando automações..."
            lifecycleScope.launch {
                val report = svc.vehicleController.applyStartupAutomations()
                binding.tvAutomationLog.text = report.summary
            }
        }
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

    private fun setupSplitScreenControls() {
        binding.etApp1.addTextChangedListener(simpleTextSaver { prefs.app1Package = it })
        binding.etApp2.addTextChangedListener(simpleTextSaver { prefs.app2Package = it })

        binding.btnPickApp1.setOnClickListener {
            showInstalledAppPicker("Escolher App 1 (Esquerda)") { pkg ->
                prefs.app1Package = pkg
                binding.etApp1.setText(pkg)
                toast("App 1 salvo: $pkg")
            }
        }
        binding.btnPickApp2.setOnClickListener {
            showInstalledAppPicker("Escolher App 2 (Direita)") { pkg ->
                prefs.app2Package = pkg
                binding.etApp2.setText(pkg)
                toast("App 2 salvo: $pkg")
            }
        }

        fun updateRatioLabel(ratio: Int) {
            binding.tvSplitRatio.text = "Proporção: ${ratio}% App 1 / ${100 - ratio}% App 2"
        }

        binding.seekSplitRatio.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val ratio = progress + 30
                updateRatioLabel(ratio)
                if (!isSyncingUi) {
                    prefs.splitRatioPercent = ratio
                    refreshPresetPillHighlights()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val setPreset: (Int) -> Unit = { ratio ->
            prefs.splitRatioPercent = ratio
            binding.seekSplitRatio.progress = (ratio - 30).coerceIn(0, 50)
            updateRatioLabel(ratio)
            refreshPresetPillHighlights()
        }

        binding.btnPreset50.setOnClickListener { setPreset(50) }
        binding.btnPreset60.setOnClickListener { setPreset(60) }
        binding.btnPreset65.setOnClickListener { setPreset(65) }
        binding.btnPreset70.setOnClickListener { setPreset(70) }
        binding.btnPreset80.setOnClickListener { setPreset(80) }

        binding.btnSaveSplitPreset.setOnClickListener {
            persistTextFields()
            val pkg1 = prefs.app1Package
            val pkg2 = prefs.app2Package
            val input = EditText(this).apply { hint = "Nome do preset (ex: Estrada 70/30)" }
            AlertDialog.Builder(this)
                .setTitle("Salvar Preset de Split")
                .setView(input)
                .setPositiveButton("Salvar") { _, _ ->
                    val name = input.text.toString().trim().ifBlank { "Split ${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent}" }
                    splitPresetRepo.addOrUpdate(
                        SplitPreset(
                            name = name,
                            app1Pkg = pkg1,
                            app2Pkg = pkg2,
                            ratioPercent = prefs.splitRatioPercent
                        )
                    )
                    toast("Preset '$name' salvo!")
                }
                .setNegativeButton("Cancelar", null)
                .show()
        }

        binding.switchAutoSplitBoot.setOnCheckedChangeListener { _, checked ->
            if (!isSyncingUi) prefs.autoLaunchSplitOnBoot = checked
        }

        binding.btnLaunchSplit.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            persistTextFields()
            val pkg1 = prefs.app1Package
            val pkg2 = prefs.app2Package

            binding.tvSplitLog.text = "Abrindo tela dividida (${prefs.splitRatioPercent}/${100 - prefs.splitRatioPercent})..."
            lifecycleScope.launch {
                val res = svc.splitManager.launchCustomSplit(pkg1, pkg2, prefs.splitRatioPercent)
                binding.tvSplitLog.text = res.message
            }
        }
    }

    private fun simpleTextSaver(onSave: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            if (isSyncingUi) return
            val value = s?.toString()?.trim().orEmpty()
            if (value.isNotBlank()) onSave(value)
        }
    }

    private fun setupTripsAndCameraControls() {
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
        }
        binding.switchSentry.setOnCheckedChangeListener { _, checked ->
            if (isSyncingUi) return@setOnCheckedChangeListener
            prefs.sentryEnabled = checked
            companionService?.stateStore?.update { it.copy(sentryArmed = checked) }
        }

        binding.btnProbeCameras.setOnClickListener {
            val cams = companionService?.dashcamManager?.probeCameras().orEmpty()
            binding.tvCameraStatus.text = if (cams.isEmpty()) {
                "Câmeras Camera2: nenhuma ID padrão exposta (verifique HAL BYD no Diagnóstico)."
            } else {
                "Câmeras detectadas: ${cams.joinToString(", ")}"
            }
        }
    }

    private fun refreshTripsSummary() {
        val t = tripRepo.getTotals()
        val soh = t.lastSohPercent?.let { "${"%.1f".format(it)}%" } ?: "N/D"
        binding.tvTripsSummary.text =
            "Viagens: ${t.tripCount} (${"%.0f".format(t.totalDistanceKm)} km) · Economia vs gas.: R$ ${"%.2f".format(t.totalSavingsBrl)} · Recargas: ${t.chargeCount} · SOH: $soh"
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

        binding.btnDetectCluster.setOnClickListener {
            val svc = companionService ?: return@setOnClickListener
            lifecycleScope.launch {
                val info = svc.clusterManager.detectClusterViaAdb()
                binding.tvExtrasLog.text = info.summary
            }
        }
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
            lifecycleScope.launch {
                val url = "https://api.github.com/repos/${prefs.otaRepoSlug}/releases/latest"
                val res = OtaUpdateChecker.checkLatest(url, BuildConfig.VERSION_NAME)
                binding.tvExtrasLog.text = res.fold(
                    onSuccess = {
                        if (it.hasUpdate) "Nova versão ${it.latestVersion} disponível!" else "Atualizado (${it.currentVersion})."
                    },
                    onFailure = { "OTA offline: ${it.message}" }
                )
            }
        }
    }

    private fun showConnectedCredentialsDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 12)
        }
        val etTgToken = EditText(this).apply { hint = "Telegram Bot Token"; setText(prefs.telegramBotToken) }
        val etTgChat = EditText(this).apply { hint = "Telegram Chat ID"; setText(prefs.telegramChatId) }
        val etMqttHost = EditText(this).apply { hint = "MQTT Broker Host"; setText(prefs.mqttHost) }
        val etBtMac = EditText(this).apply { hint = "MACs BT confiáveis (vírgula)"; setText(prefs.proximityTrustedMacs) }
        val etHomeSsid = EditText(this).apply { hint = "Wi-Fi de casa (backup LAN)"; setText(prefs.homeWifiSsid) }
        val etLanUrl = EditText(this).apply { hint = "URL Backup NAS/LAN"; setText(prefs.lanBackupUrl) }
        listOf(etTgToken, etTgChat, etMqttHost, etBtMac, etHomeSsid, etLanUrl).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Credenciais & Rede")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("Salvar") { _, _ ->
                prefs.telegramBotToken = etTgToken.text.toString()
                prefs.telegramChatId = etTgChat.text.toString()
                prefs.mqttHost = etMqttHost.text.toString()
                prefs.proximityTrustedMacs = etBtMac.text.toString()
                prefs.homeWifiSsid = etHomeSsid.text.toString()
                prefs.lanBackupUrl = etLanUrl.text.toString()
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

    private fun rebuildEqBandSliders() {
        val container = binding.eqBandsContainer
        container.removeAllViews()
        val bands = companionService?.audioManager?.getBands().orEmpty()
        if (bands.isEmpty()) {
            container.addView(TextView(this).apply {
                text = "Equalizador aguardando serviço de áudio..."
                textSize = 12f
                setTextColor(0xFF94A3B8.toInt())
            })
            return
        }

        for (band in bands) {
            val range = (band.maxMb - band.minMb).coerceAtLeast(1)
            val freqLabel = if (band.centerFreqHz >= 1000) "${band.centerFreqHz / 1000} kHz" else "${band.centerFreqHz} Hz"
            val label = TextView(this).apply {
                text = "$freqLabel: ${"%.1f".format(band.currentMb / 100.0)} dB"
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 12f
            }

            val seek = SeekBar(this).apply {
                max = range
                progress = (band.currentMb - band.minMb).coerceIn(0, range)
                progressTintList = android.content.res.ColorStateList.valueOf(0xFFECEFF4.toInt())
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

    private fun showInstalledAppPicker(title: String, onSelected: (String) -> Unit) {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(mainIntent, 0)
            .sortedBy { it.loadLabel(pm).toString().lowercase() }
        val labels = apps.map { "${it.loadLabel(pm)} (${it.activityInfo.packageName})" }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                onSelected(apps[which].activityInfo.packageName)
            }
            .setNegativeButton("Cancelar", null)
            .show()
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
                tab.setTextColor(if (active) 0xFF0B0F17.toInt() else 0xFFCBD5E1.toInt())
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
        val splitRatio = prefs.splitRatioPercent
        listOf(
            binding.btnPreset50 to 50,
            binding.btnPreset60 to 60,
            binding.btnPreset65 to 65,
            binding.btnPreset70 to 70,
            binding.btnPreset80 to 80
        ).forEach { (btn, ratio) ->
            val active = ratio == splitRatio
            btn.setBackgroundResource(
                if (active) br.com.songplus.companion.R.drawable.bg_btn_primary_obsidian
                else br.com.songplus.companion.R.drawable.bg_btn_secondary_obsidian
            )
            btn.setTextColor(if (active) 0xFF0B0F17.toInt() else 0xFFE2E8F0.toInt())
        }

        val eqPreset = prefs.eqPreset
        listOf(
            binding.btnEqFlat to "Flat",
            binding.btnEqBass to "Bass",
            binding.btnEqVocal to "Vocal",
            binding.btnEqRock to "Rock"
        ).forEach { (btn, name) ->
            val active = name.equals(eqPreset, ignoreCase = true)
            btn.setBackgroundResource(
                if (active) br.com.songplus.companion.R.drawable.bg_btn_primary_obsidian
                else br.com.songplus.companion.R.drawable.bg_btn_secondary_obsidian
            )
            btn.setTextColor(if (active) 0xFF0B0F17.toInt() else 0xFFE2E8F0.toInt())
        }
    }

    private fun toast(msg: String) {
        AppToast.show(this, msg)
    }
}

private inline fun <T, R> Result<T>.flatMap(transform: (T) -> Result<R>): Result<R> {
    return fold(onSuccess = { transform(it) }, onFailure = { Result.failure(it) })
}
