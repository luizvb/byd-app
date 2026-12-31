package br.com.songplus.mobile.ui

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import br.com.songplus.mobile.R
import br.com.songplus.mobile.alerts.VehicleAlertNotifier
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.ClipItem
import br.com.songplus.mobile.data.ConnectionHealth
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.DemoDataFactory
import br.com.songplus.mobile.data.MobileCacheRepository
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.PairingConfig
import br.com.songplus.mobile.data.RoutePointItem
import br.com.songplus.mobile.data.RouteSessionItem
import br.com.songplus.mobile.data.VehicleStatus
import br.com.songplus.mobile.data.formatRelativeAgePt
import br.com.songplus.mobile.databinding.ActivityMobileMainBinding
import br.com.songplus.mobile.export.MobileExportManager
import br.com.songplus.mobile.net.CarRemoteClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MobileMainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMobileMainBinding
    private lateinit var prefs: MobilePrefs
    private lateinit var cacheRepo: MobileCacheRepository
    private lateinit var remoteClient: CarRemoteClient
    private lateinit var exportManager: MobileExportManager
    private lateinit var alertNotifier: VehicleAlertNotifier

    private lateinit var homeCtrl: HomeTabController
    private lateinit var batteryCtrl: BatteryAutonomyTabController
    private lateinit var camerasCtrl: CamerasTabController
    private lateinit var controlsCtrl: ControlsTabController
    private lateinit var optionsCtrl: ExportOptionsTabController

    private var currentBundle: CarSyncBundle = emptyOfflineBundle()
    private var lastBundleFromCache: Boolean = false
    private var lastSyncError: String? = null
    private var commandInFlight: Boolean = false
    private var autoSyncJob: Job? = null
    private var camRefreshJob: Job? = null
    private var pendingSaveContent: ByteArray? = null
    private var activeTabId: Int = R.id.nav_home
    private var isSwitchingTab: Boolean = false

    private val saveDocLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        val data = pendingSaveContent
        pendingSaveContent = null
        if (uri != null && data != null) {
            runCatching {
                contentResolver.openOutputStream(uri)?.use { it.write(data) }
            }.onSuccess {
                toast("Arquivo salvo com sucesso!")
            }.onFailure {
                toast("Erro ao salvar: ${it.message}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMobileMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = MobilePrefs(this)
        cacheRepo = MobileCacheRepository(this)
        remoteClient = CarRemoteClient(prefs)
        exportManager = MobileExportManager(this)
        alertNotifier = VehicleAlertNotifier(this, prefs)

        // Never masquerade demo telemetry as real car data outside DEMO mode
        if (prefs.connectionMode == ConnectionMode.DEMO) {
            currentBundle = DemoDataFactory.buildInitialBundle()
            lastBundleFromCache = false
        } else {
            val cached = cacheRepo.loadBundle()
            currentBundle = cached ?: emptyOfflineBundle()
            lastBundleFromCache = cached != null
        }

        setupControllers()
        setupBottomNav()
        binding.btnTopRefresh.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            refreshNow(userInitiated = true)
        }
        binding.tvTopBanner.setOnClickListener { selectTab(R.id.nav_options) }

        handlePairingIntent(intent)
        renderAll(currentBundle, isFromCache = lastBundleFromCache)
        optionsCtrl.setCacheText(cacheRepo.cacheSummary())

        if (prefs.connectionMode != ConnectionMode.DEMO) {
            refreshNow(userInitiated = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        startAutoSyncIfNeeded()
        updateTopHeader(currentBundle, lastBundleFromCache)
        if (activeTabId == R.id.nav_cameras && prefs.cameraAutoRefreshEnabled) {
            startCameraAutoRefresh()
        } else {
            camRefreshJob?.cancel()
        }
    }

    override fun onPause() {
        autoSyncJob?.cancel()
        camRefreshJob?.cancel()
        super.onPause()
    }

    private fun setupControllers() {
        homeCtrl = HomeTabController(
            binding = binding.tabHome,
            prefs = prefs,
            onCommand = { cmd -> dispatchCommand(cmd) },
            onUnitsChanged = {
                optionsCtrl.syncFromPrefs()
                renderAll(currentBundle, isFromCache = false)
            }
        )

        batteryCtrl = BatteryAutonomyTabController(
            binding = binding.tabBattery,
            prefs = prefs,
            onExportAutonomyCsv = { promptExportAutonomyCsv() },
            onExportFullJson = { promptExportFullJson() },
            onExportSummaryTxt = { promptExportSummaryTxt() },
            onOpenRouteDetail = { route -> openRouteDetail(route) }
        )

        camerasCtrl = CamerasTabController(
            binding = binding.tabCameras,
            prefs = prefs,
            onRefreshFrame = { refreshCameraFrame(userInitiated = true) },
            onExportPhoto = { promptExportSnapshotJpg() },
            onToggleAutoRefresh = { enabled ->
                if (enabled && activeTabId == R.id.nav_cameras) startCameraAutoRefresh()
                else camRefreshJob?.cancel()
            },
            onControlCamera = { mode, enabled ->
                lifecycleScope.launch {
                    val res = remoteClient.controlCamera(mode, enabled)
                    res.fold(
                        onSuccess = {
                            toast(it)
                            refreshNow(userInitiated = false)
                        },
                        onFailure = { toast("Erro câmera: ${it.message}") }
                    )
                }
            },
            onSaveEvent = {
                lifecycleScope.launch {
                    remoteClient.saveCameraEvent().fold(
                        onSuccess = {
                            toast(it)
                            refreshNow(userInitiated = false)
                        },
                        onFailure = { toast("Erro: ${it.message}") }
                    )
                }
            },
            onWatchClip = { clip -> downloadAndOpenClip(clip, shareOnly = false) },
            onExportClip = { clip -> downloadAndOpenClip(clip, shareOnly = true) },
            onProtectClip = { clip ->
                lifecycleScope.launch {
                    remoteClient.protectClip(clip.name).fold(
                        onSuccess = {
                            toast(it)
                            refreshNow(userInitiated = false)
                        },
                        onFailure = { toast("Erro: ${it.message}") }
                    )
                }
            },
            onDeleteClip = { clip -> confirmDeleteClip(clip) }
        )

        controlsCtrl = ControlsTabController(
            binding = binding.tabControls,
            onCommand = { cmd -> dispatchCommand(cmd) }
        )

        optionsCtrl = ExportOptionsTabController(
            binding = binding.tabOptions,
            prefs = prefs,
            onModeChanged = {
                lastSyncError = null
                if (prefs.connectionMode == ConnectionMode.DEMO) {
                    currentBundle = DemoDataFactory.buildInitialBundle()
                    lastBundleFromCache = false
                } else {
                    val cached = cacheRepo.loadBundle()
                    currentBundle = cached ?: emptyOfflineBundle()
                    lastBundleFromCache = cached != null
                }
                startAutoSyncIfNeeded()
                renderAll(currentBundle, isFromCache = lastBundleFromCache)
                if (prefs.connectionMode != ConnectionMode.DEMO) {
                    refreshNow(userInitiated = false)
                }
            },
            onTestConnection = {
                optionsCtrl.setStatusText("Testando conexão...")
                lifecycleScope.launch {
                    remoteClient.testConnection().fold(
                        onSuccess = {
                            optionsCtrl.setStatusText("✓ $it")
                            toast(it)
                        },
                        onFailure = {
                            optionsCtrl.setStatusText("✕ ${it.message}")
                            toast("Falha: ${it.message}")
                        }
                    )
                }
            },
            onSaveAndSync = {
                startAutoSyncIfNeeded()
                refreshNow(userInitiated = true)
            },
            onPastePairing = { showPairingDialog() },
            onExportFullJson = { promptExportFullJson() },
            onExportTripsCsv = { promptExportTripsCsv() },
            onExportAutonomyCsv = { promptExportAutonomyCsv() },
            onExportSummaryTxt = { promptExportSummaryTxt() },
            onExportRouteGpx = { promptExportRouteSelection() },
            onExportSnapshotJpg = { promptExportSnapshotJpg() },
            onUnitsChanged = { renderAll(currentBundle, isFromCache = lastBundleFromCache) },
            onClearCache = {
                cacheRepo.clearCache()
                optionsCtrl.setCacheText(cacheRepo.cacheSummary())
                toast("Cache limpo!")
            }
        )
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (!isSwitchingTab) {
                selectTab(item.itemId)
            }
            true
        }
    }

    fun selectTab(menuItemId: Int) {
        if (isSwitchingTab) return
        isSwitchingTab = true
        try {
            activeTabId = menuItemId
            binding.tabHome.root.visibility = if (menuItemId == R.id.nav_home) View.VISIBLE else View.GONE
            binding.tabBattery.root.visibility = if (menuItemId == R.id.nav_battery) View.VISIBLE else View.GONE
            binding.tabCameras.root.visibility = if (menuItemId == R.id.nav_cameras) View.VISIBLE else View.GONE
            binding.tabControls.root.visibility = if (menuItemId == R.id.nav_controls) View.VISIBLE else View.GONE
            binding.tabOptions.root.visibility = if (menuItemId == R.id.nav_options) View.VISIBLE else View.GONE
            if (binding.bottomNav.selectedItemId != menuItemId) {
                binding.bottomNav.selectedItemId = menuItemId
            }
            if (menuItemId == R.id.nav_cameras && prefs.cameraAutoRefreshEnabled) {
                startCameraAutoRefresh()
            } else {
                camRefreshJob?.cancel()
            }
        } finally {
            isSwitchingTab = false
        }
    }

    private fun handlePairingIntent(intent: Intent?) {
        val data = intent?.dataString ?: return
        val cfg = PairingConfig.parse(data)
        if (cfg == null) {
            toast("Link de pareamento inválido ou incompleto.")
            return
        }
        confirmAndApplyPairing(cfg, sourceLabel = "Link externo (songplus://pair)")
    }

    private fun confirmAndApplyPairing(cfg: PairingConfig, sourceLabel: String) {
        val targetUrl = when (cfg.mode) {
            ConnectionMode.CLOUD_RELAY -> cfg.cloudUrl.ifBlank { "(não informada)" }
            ConnectionMode.DIRECT_HTTP -> cfg.directUrl.ifBlank { "(não informada)" }
            ConnectionMode.DEMO -> "Modo Demo local"
        }
        val tokenInfo = if (cfg.token.isNotBlank()) "Presente (mascarado)" else "Nenhum"
        val carName = cfg.vehicleName.ifBlank { "BYD Song Plus DM-i" }
        val msg = buildString {
            appendLine("Origem: $sourceLabel")
            appendLine("Veículo: $carName")
            appendLine("Modo: ${cfg.mode.labelPt}")
            appendLine("Endpoint: $targetUrl")
            appendLine("Token de API: $tokenInfo")
            appendLine()
            append("Isso substituirá as configurações atuais de conexão e token.")
        }
        AlertDialog.Builder(this)
            .setTitle("Confirmar Pareamento?")
            .setMessage(msg)
            .setPositiveButton("Parear e conectar") { _, _ ->
                prefs.applyPairing(cfg)
                lastSyncError = null
                optionsCtrl.syncFromPrefs()
                optionsCtrl.setStatusText("Pareado! Conectando em ${cfg.mode.labelPt}...")
                toast("Carro pareado (${cfg.mode.labelPt})!")
                startAutoSyncIfNeeded()
                refreshNow(userInitiated = true)
            }
            .setNegativeButton("Cancelar") { _, _ ->
                toast("Pareamento cancelado.")
            }
            .show()
    }

    private fun showPairingDialog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
        val input = EditText(this).apply {
            hint = "songplus://pair?... ou http://192.168.0.10:8787"
            if (clipText.startsWith("songplus://", true) || clipText.startsWith("http", true)) {
                setText(clipText)
            }
            setTextColor(ObsidianTokens.ON_SURFACE)
            setHintTextColor(ObsidianTokens.OUTLINE)
        }
        AlertDialog.Builder(this)
            .setTitle("Parear com o Carro")
            .setMessage("No app do carro, toque em 'Parear' e cole o código ou URL abaixo:")
            .setView(input)
            .setPositiveButton("Revisar") { _, _ ->
                val cfg = PairingConfig.parse(input.text.toString())
                if (cfg == null) {
                    toast("Código ou URL inválido.")
                } else {
                    confirmAndApplyPairing(cfg, sourceLabel = "Entrada manual / área de transferência")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun dispatchCommand(cmd: String) {
        if (commandInFlight) {
            toast("Aguarde o comando anterior concluir...")
            return
        }
        val confirmMeta = sensitiveCommandPrompt(cmd)
        if (confirmMeta != null) {
            val (title, message) = confirmMeta
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("Confirmar") { _, _ -> executeRemoteCommandNow(cmd) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        executeRemoteCommandNow(cmd)
    }

    private fun sensitiveCommandPrompt(cmd: String): Pair<String, String>? = when (cmd) {
        "DOORS_UNLOCK" -> "Destravar portas?" to "As portas do veículo serão destravadas remotamente."
        "TRUNK_TOGGLE" -> "Acionar porta-malas?" to "O porta-malas elétrico será aberto ou fechado remotamente."
        "WINDOWS_OPEN_ALL" -> "Abrir todos os vidros?" to "Os 4 vidros serão completamente abertos. Confirme que o veículo está em local seguro."
        "SUNROOF_OPEN" -> "Abrir teto solar?" to "O teto solar panorâmico será aberto remotamente. Verifique clima/chuva."
        else -> null
    }

    private fun executeRemoteCommandNow(cmd: String) {
        commandInFlight = true
        homeCtrl.setBusy(true)
        controlsCtrl.setBusy(true)
        val pendingTxt = "Enviando: $cmd..."
        controlsCtrl.showFeedback(pendingTxt, isPending = true)
        homeCtrl.showActionFeedback(pendingTxt, isPending = true)
        lifecycleScope.launch {
            try {
                remoteClient.sendVehicleCommand(cmd).fold(
                    onSuccess = { msg ->
                        val hConst = if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
                        window.decorView.performHapticFeedback(hConst)
                        controlsCtrl.showFeedback("✓ $msg")
                        homeCtrl.showActionFeedback("✓ $msg")
                        toast(msg)
                        refreshNow(userInitiated = false)
                    },
                    onFailure = { err ->
                        val hConst = if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS
                        window.decorView.performHapticFeedback(hConst)
                        val txt = "Erro ao enviar $cmd: ${err.message}"
                        controlsCtrl.showFeedback("✕ $txt", isError = true)
                        homeCtrl.showActionFeedback("✕ $txt", isError = true)
                        toast(txt)
                    }
                )
            } finally {
                commandInFlight = false
                homeCtrl.setBusy(false)
                controlsCtrl.setBusy(false)
            }
        }
    }

    private fun refreshNow(userInitiated: Boolean) {
        lifecycleScope.launch {
            val prev = currentBundle
            remoteClient.fetchSyncBundle(includeSnapshot = true).fold(
                onSuccess = { bundle ->
                    val merged = if (bundle.latestSnapshotJpeg == null && prev.latestSnapshotJpeg != null && prefs.connectionMode != ConnectionMode.DEMO) {
                        bundle.copy(latestSnapshotJpeg = prev.latestSnapshotJpeg)
                    } else {
                        bundle
                    }
                    currentBundle = merged
                    lastBundleFromCache = false
                    lastSyncError = null
                    prefs.lastSyncTimestampMs = System.currentTimeMillis()
                    if (prefs.connectionMode != ConnectionMode.DEMO) {
                        cacheRepo.saveBundle(merged)
                        alertNotifier.checkAndNotify(prev, merged)
                    }
                    renderAll(merged, isFromCache = false)
                    optionsCtrl.setStatusText("✓ Sincronizado (${prefs.connectionMode.labelPt})")
                    optionsCtrl.setCacheText(cacheRepo.cacheSummary())
                    if (userInitiated) toast("Dados atualizados!")
                },
                onFailure = { err ->
                    lastSyncError = err.message ?: "sem resposta"
                    updateTopHeader(currentBundle, isFromCache = true)
                    optionsCtrl.setStatusText("✕ Offline: ${err.message}")
                    if (userInitiated) toast("Falha ao sincronizar: ${err.message}")
                }
            )
        }
    }

    private fun refreshCameraFrame(userInitiated: Boolean) {
        lifecycleScope.launch {
            remoteClient.fetchLiveCameraSnapshot().fold(
                onSuccess = { jpeg ->
                    val now = System.currentTimeMillis()
                    currentBundle = currentBundle.copy(
                        latestSnapshotJpeg = jpeg,
                        cameras = currentBundle.cameras.copy(hasLiveSnapshot = true, snapshotTimestampMs = now)
                    )
                    if (prefs.connectionMode != ConnectionMode.DEMO) {
                        cacheRepo.saveSnapshot(jpeg)
                    }
                    camerasCtrl.renderSnapshot(jpeg, now, currentBundle.cameras.cameraStatus)
                    if (userInitiated) toast("Frame atualizado!")
                },
                onFailure = { err ->
                    if (userInitiated) toast("Câmera: ${err.message}")
                }
            )
        }
    }

    private fun startAutoSyncIfNeeded() {
        autoSyncJob?.cancel()
        if (prefs.connectionMode == ConnectionMode.DEMO || prefs.autoRefreshIntervalSec <= 0) return
        val intervalMs = (prefs.autoRefreshIntervalSec * 1000L).coerceAtLeast(5_000L)
        autoSyncJob = lifecycleScope.launch {
            while (isActive) {
                delay(intervalMs)
                refreshNow(userInitiated = false)
            }
        }
    }

    private fun startCameraAutoRefresh() {
        camRefreshJob?.cancel()
        if (!prefs.cameraAutoRefreshEnabled || prefs.connectionMode == ConnectionMode.DEMO) return
        camRefreshJob = lifecycleScope.launch {
            while (isActive && prefs.cameraAutoRefreshEnabled) {
                delay(5_000L)
                refreshCameraFrame(userInitiated = false)
            }
        }
    }

    private fun renderAll(bundle: CarSyncBundle, isFromCache: Boolean) {
        updateTopHeader(bundle, isFromCache)
        homeCtrl.render(bundle)
        batteryCtrl.render(bundle)
        camerasCtrl.render(bundle)
        controlsCtrl.render(bundle)
    }

    private fun computeConnectionHealth(bundle: CarSyncBundle, isFromCache: Boolean): ConnectionHealth {
        if (prefs.connectionMode == ConnectionMode.DEMO) return ConnectionHealth.DEMO
        if (isFromCache || lastSyncError != null || bundle.syncedAtMs <= 0L) return ConnectionHealth.OFFLINE
        val ageMs = System.currentTimeMillis() - bundle.syncedAtMs
        return if (ageMs > STALE_THRESHOLD_MS) ConnectionHealth.STALE else ConnectionHealth.LIVE
    }

    private fun updateTopHeader(bundle: CarSyncBundle, isFromCache: Boolean) {
        binding.tvTopVehicleName.text = prefs.vehicleNameOverride.ifBlank { bundle.vehicleName }
        val timeFmt = SimpleDateFormat("HH:mm", Locale("pt", "BR"))
        val ageLabel = formatRelativeAgePt(bundle.syncedAtMs)
        val syncLabel = if (bundle.syncedAtMs > 0L) "${timeFmt.format(Date(bundle.syncedAtMs))} ($ageLabel)" else "aguardando"
        binding.tvTopGearMeta.text = "Marcha ${bundle.status.gear} · $syncLabel"

        when (val health = computeConnectionHealth(bundle, isFromCache)) {
            ConnectionHealth.DEMO -> {
                binding.tvConnectionBadge.text = health.badgePt
                binding.tvConnectionBadge.setBackgroundResource(R.drawable.bg_status_demo)
                binding.tvConnectionBadge.setTextColor(ObsidianTokens.SECONDARY)
                binding.tvTopBanner.visibility = View.VISIBLE
                binding.tvTopBanner.text = "MODO DEMO · Toque aqui para parear com o carro"
            }
            ConnectionHealth.OFFLINE -> {
                binding.tvConnectionBadge.text = health.badgePt
                binding.tvConnectionBadge.setBackgroundResource(R.drawable.bg_status_offline)
                binding.tvConnectionBadge.setTextColor(ObsidianTokens.ERROR)
                binding.tvTopBanner.visibility = View.VISIBLE
                binding.tvTopBanner.text = if (bundle.syncedAtMs > 0L) {
                    "OFFLINE · Exibindo cache de $ageLabel · Toque para revisar conexão"
                } else {
                    "OFFLINE · Sem dados salvos ainda · Toque para parear ou usar Demo"
                }
            }
            ConnectionHealth.STALE -> {
                binding.tvConnectionBadge.text = health.badgePt
                binding.tvConnectionBadge.setBackgroundResource(R.drawable.bg_status_demo)
                binding.tvConnectionBadge.setTextColor(ObsidianTokens.WARNING)
                binding.tvTopBanner.visibility = View.VISIBLE
                binding.tvTopBanner.text = "DESATUALIZADO · Última leitura $ageLabel"
            }
            ConnectionHealth.LIVE -> {
                val modeTag = if (prefs.connectionMode == ConnectionMode.CLOUD_RELAY) "Nuvem" else "Direto"
                binding.tvConnectionBadge.text = "${health.badgePt} · $modeTag"
                binding.tvConnectionBadge.setBackgroundResource(R.drawable.bg_status_online)
                binding.tvConnectionBadge.setTextColor(ObsidianTokens.PRIMARY)
                binding.tvTopBanner.visibility = View.GONE
            }
        }
    }

    private fun openRouteDetail(route: RouteSessionItem) {
        val intent = Intent(this, MobileRouteDetailActivity::class.java).apply {
            putExtra(MobileRouteDetailActivity.EXTRA_ROUTE_ID, route.id)
            putExtra(MobileRouteDetailActivity.EXTRA_ROUTE_NAME, route.name)
        }
        startActivity(intent)
    }

    private fun downloadAndOpenClip(clip: ClipItem, shareOnly: Boolean) {
        val dest = cacheRepo.clipCacheFile(clip.name)
        val hasCachedFile = dest.exists() && dest.length() > 0L
        if (!hasCachedFile && prefs.connectionMode != ConnectionMode.DIRECT_HTTP) {
            toast("Download de MP4 requer conexão Direta/Túnel com o carro.")
            return
        }
        lifecycleScope.launch {
            if (!hasCachedFile) {
                toast("Baixando ${clip.name}...")
                val res = remoteClient.downloadClip(clip.name, dest)
                if (res.isFailure) {
                    toast("Falha no download: ${res.exceptionOrNull()?.message}")
                    return@launch
                }
            }
            if (shareOnly) {
                exportManager.shareFile(this@MobileMainActivity, dest, "video/mp4", "Exportar vídeo MP4")
            } else {
                val intent = Intent(this@MobileMainActivity, ClipPlayerActivity::class.java).apply {
                    putExtra(ClipPlayerActivity.EXTRA_CLIP_PATH, dest.absolutePath)
                    putExtra(ClipPlayerActivity.EXTRA_CLIP_NAME, clip.name)
                }
                startActivity(intent)
            }
            optionsCtrl.setCacheText(cacheRepo.cacheSummary())
        }
    }

    private fun confirmDeleteClip(clip: ClipItem) {
        AlertDialog.Builder(this)
            .setTitle("Excluir clipe?")
            .setMessage("Deseja remover ${clip.name} do carro?")
            .setPositiveButton("Excluir") { _, _ ->
                lifecycleScope.launch {
                    remoteClient.deleteClip(clip.name).fold(
                        onSuccess = {
                            toast(it)
                            refreshNow(userInitiated = false)
                        },
                        onFailure = { toast("Erro: ${it.message}") }
                    )
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // --- Export Actions (Share via FileProvider OR Save via SAF) ---
    private fun showExportChoice(fileName: String, mimeType: String, bytes: ByteArray) {
        AlertDialog.Builder(this)
            .setTitle("Exportar $fileName")
            .setItems(arrayOf("Compartilhar (WhatsApp, E-mail, Drive)", "Salvar arquivo no celular")) { _, which ->
                if (which == 0) {
                    val file = exportManager.exportBinaryFile(fileName, bytes)
                    runCatching {
                        exportManager.shareFile(this, file, mimeType, "Compartilhar $fileName")
                    }.onFailure {
                        toast("Salvo em ${file.absolutePath}")
                    }
                } else {
                    pendingSaveContent = bytes
                    saveDocLauncher.launch(fileName)
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun promptExportFullJson() {
        val json = exportManager.buildFullJson(currentBundle)
        showExportChoice("song_plus_relatorio.json", "application/json", json.toByteArray(Charsets.UTF_8))
    }

    private fun promptExportTripsCsv() {
        val csv = exportManager.buildTripsAndChargesCsv(currentBundle)
        showExportChoice("song_plus_viagens_recargas.csv", "text/csv", csv.toByteArray(Charsets.UTF_8))
    }

    private fun promptExportAutonomyCsv() {
        val csv = exportManager.buildAutonomyHistoryCsv(currentBundle)
        showExportChoice("song_plus_autonomia.csv", "text/csv", csv.toByteArray(Charsets.UTF_8))
    }

    private fun promptExportSummaryTxt() {
        val txt = exportManager.buildExecutiveSummaryTxt(currentBundle, prefs.showKmPerLiter, prefs.showTpmsBar)
        showExportChoice("song_plus_resumo.txt", "text/plain", txt.toByteArray(Charsets.UTF_8))
    }

    private fun promptExportSnapshotJpg() {
        val jpeg = currentBundle.latestSnapshotJpeg
        if (jpeg == null || jpeg.isEmpty()) {
            toast("Nenhuma foto de câmera disponível ainda.")
            return
        }
        showExportChoice("song_plus_camera.jpg", "image/jpeg", jpeg)
    }

    private fun promptExportRouteSelection() {
        val routes = currentBundle.routes
        if (routes.isEmpty()) {
            toast("Nenhuma rota GPS disponível.")
            return
        }
        val names = routes.map { "${it.name} (${"%.1f".format(it.distanceKm)} km)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Escolher rota para exportar")
            .setItems(names) { _, which ->
                val route = routes[which]
                lifecycleScope.launch {
                    val detail = remoteClient.fetchRouteDetail(route.id)
                    detail.fold(
                        onSuccess = { (session, pts) ->
                            val gpx = RoutePointItem.exportToGpx(session, pts)
                            showExportChoice("rota_${session.id.take(8)}.gpx", "application/gpx+xml", gpx.toByteArray(Charsets.UTF_8))
                        },
                        onFailure = { toast("Erro ao baixar rota: ${it.message}") }
                    )
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun emptyOfflineBundle(): CarSyncBundle = CarSyncBundle(
        vehicleName = "BYD Song Plus DM-i 2024",
        syncedAtMs = 0L,
        status = VehicleStatus(
            socPercent = 0,
            socExactPercent = 0f,
            evRangeKm = 0,
            fuelRangeKm = 0,
            fuelPercent = 0,
            totalRangeKm = 0,
            battery12vVolts = 0f,
            telemetryLive = false,
            lastActionStatus = "Aguardando primeira sincronização com o carro."
        )
    )

    companion object {
        private const val STALE_THRESHOLD_MS = 120_000L
    }
}
