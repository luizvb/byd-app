package br.com.songplus.mobile.ui

import android.view.View
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.isSafeHttpUrl
import br.com.songplus.mobile.databinding.TabMobileOptionsBinding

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
    private val onClearCache: () -> Unit
) {
    private var syncingUi = false

    init {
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
        onModeChanged()
    }

    private fun updateModeFieldVisibility() {
        val m = prefs.connectionMode
        binding.etDirectCarUrl.visibility = if (m == ConnectionMode.DIRECT_HTTP) View.VISIBLE else View.GONE
        binding.etCloudRelayUrl.visibility = if (m == ConnectionMode.CLOUD_RELAY) View.VISIBLE else View.GONE
        binding.etApiToken.visibility = if (m == ConnectionMode.DEMO) View.GONE else View.VISIBLE
        binding.btnOptTestConn.isEnabled = m != ConnectionMode.DEMO
        binding.btnOptTestConn.alpha = if (m != ConnectionMode.DEMO) 1f else 0.5f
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
        } finally {
            syncingUi = false
        }
    }

    fun setStatusText(text: String) {
        binding.tvOptConnStatus.text = text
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
