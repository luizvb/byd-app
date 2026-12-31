package br.com.songplus.mobile.ui

import android.view.HapticFeedbackConstants
import br.com.songplus.mobile.R
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.data.formatAbsKw
import br.com.songplus.mobile.data.formatPsiOrBar
import br.com.songplus.mobile.databinding.TabMobileHomeBinding
import java.util.Locale

class HomeTabController(
    private val binding: TabMobileHomeBinding,
    private val prefs: MobilePrefs,
    private val onCommand: (String) -> Unit,
    private val onUnitsChanged: () -> Unit
) {
    private var currentBundle: CarSyncBundle? = null
    private var busy: Boolean = false

    private val quickTiles by lazy {
        listOf(
            binding.tileQuickLock,
            binding.tileQuickAc,
            binding.tileQuickWindows,
            binding.tileQuickSunroof,
            binding.tileQuickTrunk,
            binding.tileQuickLights
        )
    }

    init {
        binding.tileQuickLock.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val locked = currentBundle?.status?.doorsLocked ?: true
            onCommand(if (locked) "DOORS_UNLOCK" else "DOORS_LOCK")
        }
        binding.tileQuickAc.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val acOn = currentBundle?.status?.acOn ?: false
            onCommand(if (acOn) "AC_OFF" else "AC_ON")
        }
        binding.tileQuickWindows.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val winState = currentBundle?.status?.windowsState.orEmpty()
            onCommand(if (winState == "CLOSED") "WINDOWS_VENT" else "WINDOWS_CLOSE_ALL")
        }
        binding.tileQuickSunroof.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val roofState = currentBundle?.status?.sunroofState.orEmpty()
            onCommand(if (roofState == "CLOSED") "SUNROOF_OPEN" else "SUNROOF_CLOSE")
        }
        binding.tileQuickTrunk.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onCommand("TRUNK_TOGGLE")
        }
        binding.tileQuickLights.setOnClickListener { view ->
            if (busy) return@setOnClickListener
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            onCommand("LIGHTS_FLASH_HORN")
        }
        binding.cardHomeTpms.setOnClickListener { view ->
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            prefs.showTpmsBar = !prefs.showTpmsBar
            onUnitsChanged()
        }
    }

    fun setBusy(isBusy: Boolean) {
        busy = isBusy
        val alpha = if (isBusy) 0.6f else 1f
        quickTiles.forEach {
            it.isEnabled = !isBusy
            it.alpha = alpha
        }
    }

    fun showActionFeedback(message: String, isError: Boolean = false, isPending: Boolean = false) {
        binding.tvHomeLastAction.text = message
        binding.tvHomeLastAction.setTextColor(
            when {
                isError -> ObsidianTokens.ERROR
                isPending -> ObsidianTokens.EV_CYAN
                else -> ObsidianTokens.PRIMARY
            }
        )
    }

    fun render(bundle: CarSyncBundle) {
        currentBundle = bundle
        val s = bundle.status
        val ptBr = Locale("pt", "BR")
        val nominalKwh = bundle.history.parameters.batteryNominalKwh
        val tankLiters = bundle.history.parameters.fuelTankCapacityLiters

        binding.tvHomeTotalRange.text = "${s.totalRangeKm}\u00A0km"
        binding.tvHomeRangeSplit.text = "EV ${s.evRangeKm}\u00A0km · Comb. ${s.fuelRangeKm}\u00A0km"
        binding.tvHomeSocLabel.text = "Bateria Blade · ${s.socPercent}%"
        binding.tvHomeBatteryKwh.text =
            "${"%.1f".format(ptBr, s.remainingBatteryKwh(nominalKwh))} / ${"%.1f".format(ptBr, nominalKwh)}\u00A0kWh · 12V ${"%.1f".format(ptBr, s.battery12vVolts)}\u00A0V"
        binding.progHomeSoc.progress = s.socPercent.coerceIn(0, 100)

        val avgTxt = if (prefs.showKmPerLiter) {
            "${"%.1f".format(ptBr, s.avg50KmPerL)}\u00A0km/L"
        } else {
            val l100 = if (s.avg50KmPerL > 0.1f) 100f / s.avg50KmPerL else 0f
            "${"%.1f".format(ptBr, l100)}\u00A0L/100"
        }
        binding.tvHomeFuelLabel.text = "Tanque · ${s.fuelPercent}%"
        binding.tvHomeFuelLiters.text =
            "${"%.1f".format(ptBr, s.remainingFuelLiters(tankLiters))} / ${"%.0f".format(ptBr, tankLiters)}\u00A0L · $avgTxt"
        binding.progHomeFuel.progress = s.fuelPercent.coerceIn(0, 100)

        binding.chipHomeTemp.text = "${s.outsideTempC}°C"
        binding.chipHomePower.text = if (s.isCharging) "Carga ${"%.1f".format(ptBr, s.chargingPowerKw)}\u00A0kW" else formatAbsKw(s.powerKw)
        binding.chipHomeSpeed.text = "${"%.0f".format(ptBr, s.speedKmh)}\u00A0km/h"
        binding.chipHomeMode.text = "${s.evHevMode} · ${s.driveMode}"

        binding.tileQuickLock.setBackgroundResource(
            if (s.doorsLocked) R.drawable.bg_shortcut_tile_active else R.drawable.bg_shortcut_tile
        )
        binding.tvTileQuickLock.text = if (s.doorsLocked) "Travado" else "Destravado"

        binding.tileQuickAc.setBackgroundResource(
            if (s.acOn) R.drawable.bg_shortcut_tile_active else R.drawable.bg_shortcut_tile
        )
        binding.tvTileQuickAc.text = if (s.acOn) "A/C ${s.acTargetTempC}°C" else "A/C OFF"

        binding.tileQuickWindows.setBackgroundResource(
            if (s.windowsState != "CLOSED") R.drawable.bg_shortcut_tile_active else R.drawable.bg_shortcut_tile
        )
        binding.tvTileQuickWindows.text = if (s.windowsState == "CLOSED") "Fresta 15%" else "Fechar"

        binding.tileQuickSunroof.setBackgroundResource(
            if (s.sunroofState != "CLOSED") R.drawable.bg_shortcut_tile_active else R.drawable.bg_shortcut_tile
        )
        binding.tvTileQuickSunroof.text = if (s.sunroofState == "CLOSED") "Abrir Teto" else "Fechar Teto"

        binding.tileQuickTrunk.setBackgroundResource(
            if (s.trunkOpen) R.drawable.bg_shortcut_tile_active else R.drawable.bg_shortcut_tile
        )
        binding.tvTileQuickTrunk.text = if (s.trunkOpen) "Malas Aberto" else "Porta-Malas"

        binding.tvHomeBodyStatus.text = s.bodySummary()
        binding.tvHomeTpmsUnit.text = if (prefs.showTpmsBar) "bar ⇄ PSI" else "PSI ⇄ bar"
        val t = s.tpmsPsi
        binding.tvTpmsFl.text = "DE\n${formatPsiOrBar(t.getOrElse(0) { 36 }, prefs.showTpmsBar)}"
        binding.tvTpmsFr.text = "DD\n${formatPsiOrBar(t.getOrElse(1) { 36 }, prefs.showTpmsBar)}"
        binding.tvTpmsRl.text = "TE\n${formatPsiOrBar(t.getOrElse(2) { 35 }, prefs.showTpmsBar)}"
        binding.tvTpmsRr.text = "TD\n${formatPsiOrBar(t.getOrElse(3) { 36 }, prefs.showTpmsBar)}"

        val protectedCount = bundle.clips.count { it.isProtected }
        binding.tvHomeSecurityLine.text =
            "Dashcam: ${if (bundle.cameras.dashcamRecording) "Ativa" else "Parada"} · " +
                "${bundle.clips.size} clipe(s) (${protectedCount} protegido(s))"
        if (!busy) {
            binding.tvHomeLastAction.text = s.lastActionStatus
            binding.tvHomeLastAction.setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
        }
    }
}
