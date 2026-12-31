package br.com.songplus.mobile.ui

import android.view.View
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.isSafeHttpUrl
import br.com.songplus.mobile.databinding.TabMobileOptionsBinding
import br.com.songplus.mobile.net.CarRemoteClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ExportOptionsTabController(
    private val binding: TabMobileOptionsBinding,
    private val prefs: MobilePrefs,
    private val onModeChanged: () -> Unit,
    private val onTestConnection: () -> Unit,
    private val onSaveAndSync: () -> Unit,
    private val onPastePairing: () -> Unit,
    private val onExportFullJson: () -> Unit,
    private val onExportTripsCsv: () -> Unit,
    private val onExportAutonomyCsv: () -> Unit,
    private val onExportSummaryTxt: () -> Unit,
    private val onExportRouteGpx: () -> Unit,
    private val onExportSnapshotJpg: () -> Unit,
    private val onUnitsChanged: () -> Unit,
    private val onClearCache: () -> Unit,
    private val client: CarRemoteClient = CarRemoteClient(prefs)
) {
    private var syncingUi = false
    private var geminiBusy = false
    private var lastGeminiStatusKey: String = ""
    private var lastGeminiStatusFetchMs: Long = 0L
    private var fallbackScope: CoroutineScope? = null

    init {
        binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                fallbackScope?.cancel()
                fallbackScope = null
            }
        })

        binding.pillModeDirect.setOnClickListener { selectMode(ConnectionMode.DIRECT_HTTP) }
        binding.pillModeCloud.setOnClickListener { selectMode(ConnectionMode.CLOUD_RELAY) }
        binding.pillModeDemo.setOnClickListener { selectMode(ConnectionMode.DEMO) }

        listOf(
            binding.pillInt0 to 0,
            binding.pillInt5 to 5,
            binding.pillInt10 to 10,
            binding.pillInt30 to 30,
            binding.pillInt60 to 60
        ).forEach { (pill, sec) ->
            pill.setOnClickListener {
                prefs.autoRefreshIntervalSec = sec
                updateIntervalPills()
                onModeChanged()
            }
        }

        binding.btnOptTestConn.setOnClickListener {
            persistFields()
            if (validateCurrentModeInputs()) {
                onTestConnection()
            }
        }
        binding.btnOptSyncNow.setOnClickListener {
            persistFields()
            if (validateCurrentModeInputs()) {
                onSaveAndSync()
            }
        }
        binding.btnOptPastePairing.setOnClickListener { onPastePairing() }

        binding.btnMobileSendGeminiKey.setOnClickListener { sendGeminiKeyToCar() }
        binding.btnMobileClearGeminiKey.setOnClickListener { clearGeminiKeyOnCar() }

        binding.btnExpFullJson.setOnClickListener { onExportFullJson() }
        binding.btnExpTripsCsv.setOnClickListener { onExportTripsCsv() }
        binding.btnExpAutonomyCsv.setOnClickListener { onExportAutonomyCsv() }
        binding.btnExpSummaryTxt.setOnClickListener { onExportSummaryTxt() }
        binding.btnExpRouteGpx.setOnClickListener { onExportRouteGpx() }
        binding.btnExpSnapshotJpg.setOnClickListener { onExportSnapshotJpg() }

        binding.switchUnitKmL.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) {
                prefs.showKmPerLiter = checked
                onUnitsChanged()
            }
        }
        binding.switchUnitTpmsBar.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) {
                prefs.showTpmsBar = checked
                onUnitsChanged()
            }
        }
        binding.switchAlertLowBat.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) prefs.alertLowBatteryEnabled = checked
        }
        // Sentry retired in v3.2.5 (commit 625b738): keep switch hidden to avoid dead UX
        binding.switchAlertSentry.visibility = View.GONE
        binding.switchAlertSentry.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) prefs.alertSentryEnabled = checked
        }
        binding.switchAlertChargeDone.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) prefs.alertChargeCompleteEnabled = checked
        }
        binding.btnClearCache.setOnClickListener { onClearCache() }

        syncFromPrefs()
    }

    private fun resolveScope(): CoroutineScope {
        val owner = binding.root.findViewTreeLifecycleOwner()
            ?: (binding.root.context as? LifecycleOwner)
        if (owner != null) return owner.lifecycleScope
        return fallbackScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Main).also {
            fallbackScope = it
        }
    }

    private fun sendGeminiKeyToCar() {
        if (geminiBusy) return
        persistFields()
        if (prefs.connectionMode == ConnectionMode.DIRECT_HTTP && !validateCurrentModeInputs()) {
            return
        }
        val key = binding.etMobileGeminiApiKey.text?.toString()?.trim().orEmpty()
        if (key.length < 10) {
            binding.etMobileGeminiApiKey.error = "Chave muito curta (mín. 10 caracteres)"
            Toast.makeText(binding.root.context, "Cole uma chave Gemini válida.", Toast.LENGTH_SHORT).show()
            return
        }
        binding.etMobileGeminiApiKey.error = null
        setGeminiBusy(true)
        binding.tvMobileGeminiKeyStatus.text = "Status: enviando chave para o carro..."
        resolveScope().launch {
            try {
                client.updateGeminiApiKey(key).fold(
                    onSuccess = { msg ->
                        binding.etMobileGeminiApiKey.text?.clear()
                        Toast.makeText(binding.root.context, msg, Toast.LENGTH_SHORT).show()
                        refreshGeminiKeyStatus(force = true)
                    },
                    onFailure = { err ->
                        val errMsg = err.message ?: "Falha ao atualizar chave Gemini"
                        binding.tvMobileGeminiKeyStatus.text = "Status: $errMsg"
                        Toast.makeText(binding.root.context, errMsg, Toast.LENGTH_LONG).show()
                    }
                )
            } finally {
                setGeminiBusy(false)
            }
        }
    }

    private fun clearGeminiKeyOnCar() {
        if (geminiBusy) return
        persistFields()
        if (prefs.connectionMode == ConnectionMode.DIRECT_HTTP && !validateCurrentModeInputs()) {
            return
        }
        setGeminiBusy(true)
        binding.tvMobileGeminiKeyStatus.text = "Status: removendo chave antiga..."
        resolveScope().launch {
            try {
                client.clearGeminiApiKey().fold(
                    onSuccess = { msg ->
                        binding.etMobileGeminiApiKey.text?.clear()
                        Toast.makeText(binding.root.context, msg, Toast.LENGTH_SHORT).show()
                        refreshGeminiKeyStatus(force = true)
                    },
                    onFailure = { err ->
                        val errMsg = err.message ?: "Falha ao limpar chave Gemini"
                        binding.tvMobileGeminiKeyStatus.text = "Status: $errMsg"
                        Toast.makeText(binding.root.context, errMsg, Toast.LENGTH_LONG).show()
                    }
                )
            } finally {
                setGeminiBusy(false)
            }
        }
    }

    fun refreshGeminiKeyStatus(force: Boolean = false) {
        val mode = prefs.connectionMode
        if (mode == ConnectionMode.CLOUD_RELAY) {
            binding.tvMobileGeminiKeyStatus.text = "Status: disponível apenas em Direto/Wi-Fi"
            return
        }
        if (mode == ConnectionMode.DIRECT_HTTP && !isSafeHttpUrl(prefs.directCarUrl)) {
            binding.tvMobileGeminiKeyStatus.text = "Status: configure a URL direta acima"
            return
        }
        val cacheKey = "${mode.name}|${prefs.directCarUrl.trim()}"
        val now = System.currentTimeMillis()
        if (!force && cacheKey == lastGeminiStatusKey && now - lastGeminiStatusFetchMs < 15_000L) {
            return
        }
        lastGeminiStatusKey = cacheKey
        lastGeminiStatusFetchMs = now
        resolveScope().launch {
            client.fetchGeminiKeyStatus().fold(
                onSuccess = { status ->
                    val label = if (status.configured) status.masked else "Não configurada"
                    binding.tvMobileGeminiKeyStatus.text = "Status: $label"
                },
                onFailure = {
                    if (mode == ConnectionMode.DIRECT_HTTP) {
                        binding.tvMobileGeminiKeyStatus.text = "Status: aguardando conexão com o carro"
                    }
                }
            )
        }
    }

    private fun setGeminiBusy(busy: Boolean) {
        geminiBusy = busy
        updateGeminiControlsState()
    }

    private fun updateGeminiControlsState() {
        val canUse = prefs.connectionMode != ConnectionMode.CLOUD_RELAY && !geminiBusy
        binding.etMobileGeminiApiKey.isEnabled = canUse
        binding.etMobileGeminiApiKey.alpha = if (canUse) 1f else 0.55f
        binding.btnMobileSendGeminiKey.isEnabled = canUse
        binding.btnMobileSendGeminiKey.alpha = if (canUse) 1f else 0.55f
        binding.btnMobileClearGeminiKey.isEnabled = canUse
        binding.btnMobileClearGeminiKey.alpha = if (canUse) 1f else 0.55f
    }

    private fun validateCurrentModeInputs(): Boolean {
        return when (prefs.connectionMode) {
            ConnectionMode.DEMO -> true
            ConnectionMode.DIRECT_HTTP -> {
                if (!isSafeHttpUrl(prefs.directCarUrl)) {
                    setStatusText("✕ Informe uma URL Direta válida (http:// ou https://).")
                    binding.etDirectCarUrl.error = "URL inválida"
                    false
                } else {
                    binding.etDirectCarUrl.error = null
                    true
                }
            }
            ConnectionMode.CLOUD_RELAY -> {
                if (!isSafeHttpUrl(prefs.cloudRelayUrl)) {
                    setStatusText("✕ Informe uma URL de Nuvem válida (http:// ou https://).")
                    binding.etCloudRelayUrl.error = "URL inválida"
                    false
                } else {
                    binding.etCloudRelayUrl.error = null
                    true
                }
            }
        }
    }

    private fun selectMode(mode: ConnectionMode) {
        persistFields()
        prefs.connectionMode = mode
        updateModePills()
        updateModeFieldVisibility()
        refreshGeminiKeyStatus(force = true)
        onModeChanged()
    }

    private fun updateModeFieldVisibility() {
        val m = prefs.connectionMode
        binding.etDirectCarUrl.visibility = if (m == ConnectionMode.DIRECT_HTTP) View.VISIBLE else View.GONE
        binding.etCloudRelayUrl.visibility = if (m == ConnectionMode.CLOUD_RELAY) View.VISIBLE else View.GONE
        binding.etApiToken.visibility = if (m == ConnectionMode.DEMO) View.GONE else View.VISIBLE
        binding.btnOptTestConn.isEnabled = m != ConnectionMode.DEMO
        binding.btnOptTestConn.alpha = if (m != ConnectionMode.DEMO) 1f else 0.5f
        updateGeminiControlsState()
    }

    fun persistFields() {
        prefs.directCarUrl = binding.etDirectCarUrl.text?.toString().orEmpty()
        prefs.cloudRelayUrl = binding.etCloudRelayUrl.text?.toString().orEmpty()
        prefs.apiToken = binding.etApiToken.text?.toString().orEmpty()
    }

    fun syncFromPrefs() {
        syncingUi = true
        try {
            binding.etDirectCarUrl.setText(prefs.directCarUrl)
            binding.etCloudRelayUrl.setText(prefs.cloudRelayUrl)
            binding.etApiToken.setText(prefs.apiToken)
            binding.switchUnitKmL.isChecked = prefs.showKmPerLiter
            binding.switchUnitTpmsBar.isChecked = prefs.showTpmsBar
            binding.switchAlertLowBat.isChecked = prefs.alertLowBatteryEnabled
            binding.switchAlertLowBat.text = "Alerta de bateria baixa (≤ ${prefs.alertLowBatteryThreshold}%)"
            binding.switchAlertSentry.visibility = View.GONE
            binding.switchAlertSentry.isChecked = false
            binding.switchAlertChargeDone.isChecked = prefs.alertChargeCompleteEnabled
            updateModePills()
            updateModeFieldVisibility()
            updateIntervalPills()
            refreshGeminiKeyStatus(force = false)
        } finally {
            syncingUi = false
        }
    }

    fun setStatusText(text: String) {
        binding.tvOptConnStatus.text = text
        if (text.startsWith("✓")) {
            refreshGeminiKeyStatus(force = false)
        }
    }

    fun setCacheText(text: String) {
        binding.tvCacheSummary.text = "Cache local: $text"
    }

    private fun updateModePills() {
        val m = prefs.connectionMode
        MobileUiUtils.stylePill(binding.pillModeDirect, m == ConnectionMode.DIRECT_HTTP)
        MobileUiUtils.stylePill(binding.pillModeCloud, m == ConnectionMode.CLOUD_RELAY)
        MobileUiUtils.stylePill(binding.pillModeDemo, m == ConnectionMode.DEMO)
    }

    private fun updateIntervalPills() {
        val i = prefs.autoRefreshIntervalSec
        MobileUiUtils.stylePill(binding.pillInt0, i == 0)
        MobileUiUtils.stylePill(binding.pillInt5, i == 5)
        MobileUiUtils.stylePill(binding.pillInt10, i == 10)
        MobileUiUtils.stylePill(binding.pillInt30, i == 30)
        MobileUiUtils.stylePill(binding.pillInt60, i == 60)
    }
}
