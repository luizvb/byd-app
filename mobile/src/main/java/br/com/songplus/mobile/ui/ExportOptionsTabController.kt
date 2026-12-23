package br.com.songplus.mobile.ui

import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.MobilePrefs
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
            onTestConnection()
        }
        binding.btnOptSyncNow.setOnClickListener {
            persistFields()
            onSaveAndSync()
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
        binding.switchAlertSentry.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) prefs.alertSentryEnabled = checked
        }
        binding.switchAlertChargeDone.setOnCheckedChangeListener { _, checked ->
            if (!syncingUi) prefs.alertChargeCompleteEnabled = checked
        }
        binding.btnClearCache.setOnClickListener { onClearCache() }

        syncFromPrefs()
    }

    private fun selectMode(mode: ConnectionMode) {
        persistFields()
        prefs.connectionMode = mode
        updateModePills()
        onModeChanged()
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
            binding.switchAlertSentry.isChecked = prefs.alertSentryEnabled
            binding.switchAlertChargeDone.isChecked = prefs.alertChargeCompleteEnabled
            updateModePills()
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
