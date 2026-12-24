package br.com.songplus.companion.data

import br.com.songplus.companion.automation.AcCycleMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class WindowState(val labelPt: String) {
    CLOSED("Fechados"),
    VENTED("Fresta 15%"),
    OPEN("Abertos")
}

enum class SunroofState(val labelPt: String) {
    CLOSED("Fechado"),
    TILTED("Basculado"),
    OPEN("Aberto")
}

enum class LayoutContext(val labelPt: String) {
    PARKED("Estacionado"),
    DRIVING("Dirigindo"),
    CHARGING("Carregando");

    companion object {
        fun fromName(name: String?): LayoutContext {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PARKED
        }
    }
}

data class VehicleSnapshot(
    val gear: String = "P",
    val isCharging: Boolean = false,
    val speedKmh: Float = 0f,
    val socPercent: Int = 18,
    val socExactPercent: Float = 18.5f,
    val evRangeKm: Int = 6,
    val fuelRangeKm: Int = 881,
    val fuelPercent: Int = 92,
    val totalRangeKm: Int = 887,
    val battery12vVolts: Float = 13.7f,
    val powerKw: Float = 0.0f,
    val consumptionKwhPer100: Float = 14.2f,
    val instantFuelLPer100Km: Float = 5.2f,
    val avgFuel50KmLPer100Km: Float = 4.9f,
    val tripDistanceKm: Float = 0.0f,
    val tripFuelLiters: Float = 0.0f,
    val tripElectricKwh: Float = 0.0f,
    val tripStartedAtMs: Long = System.currentTimeMillis(),
    val tripActive: Boolean = false,
    val consumptionHistory: List<Float> = listOf(18.5f, 19.2f, 20.4f, 19.8f, 18.9f, 20.1f, 21.0f, 19.2f),
    val chargingPowerKw: Float = 0.0f,
    val chargeEtaMin: Int = 0,
    val outsideTempC: Int = 31,
    val cabinTempC: Int = 22,
    val tpmsPsi: List<Int> = listOf(36, 36, 35, 36),
    val tpmsBar: List<Float> = listOf(2.47f, 2.47f, 2.45f, 2.47f),
    val doorsLocked: Boolean = true,
    val windowsState: WindowState = WindowState.CLOSED,
    val windowLevels: Map<String, Int> = mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0),
    val sunroofState: SunroofState = SunroofState.CLOSED,
    val sunshadeOpen: Boolean = false,
    val trunkOpen: Boolean = false,
    val acOn: Boolean = true,
    val acAutoMode: Boolean = true,
    val acCompressorOn: Boolean = true,
    val acMaxCool: Boolean = false,
    val acDualZone: Boolean = false,
    val acTargetTempC: Int = 22,
    val acPassengerTempC: Int = 22,
    val acFanLevel: Int = 2, // 0..7
    val acCycleMode: AcCycleMode = AcCycleMode.INTERNAL,
    val acFrontDefrost: Boolean = false,
    val acRearDefrost: Boolean = false,
    val acAirPurifier: Boolean = false,
    val seatVentLevel: Int = 0, // Driver 0..2
    val seatHeatLevel: Int = 0, // Driver 0..2
    val seatPassVentLevel: Int = 0, // Passenger 0..2
    val seatPassHeatLevel: Int = 0, // Passenger 0..2
    val lightsFlashing: Boolean = false,
    val driveMode: String = "Eco",
    val highRegen: Boolean = true,
    val evHevMode: String = "HEV",
    val steeringFeel: String = "Comfort",
    val brakeFeel: String = "Comfort",
    val laneAssistMode: String = "Off", // "Off", "Avisos", "Manutencao", "Ambos"
    val laneAssistFeel: String = "Normal", // "Normal", "Sport"
    val socTargetPercent: Int = 0, // 0 = Desligado, 30, 50, 70
    val sentryArmed: Boolean = false,
    val dashcamRecording: Boolean = false,
    val telemetryLive: Boolean = false,
    val routeRecording: Boolean = false,
    val routePointsCount: Int = 0,
    val routeDistanceKm: Float = 0f,
    val routeSlopePercent: Float? = null,
    val routeAltitudeM: Double? = null,
    val lastActionStatus: String = "Pronto · Song Plus DM-i 2024"
) {
    /** Instant fuel economy in km/L (converted from L/100km). */
    val instantKmPerL: Float
        get() = if (instantFuelLPer100Km > 0.1f) (100f / instantFuelLPer100Km).coerceAtMost(99.9f) else 0f

    /** BYD rolling 50 km average in km/L. */
    val avg50KmPerL: Float
        get() = if (avgFuel50KmLPer100Km > 0.1f) (100f / avgFuel50KmLPer100Km).coerceAtMost(99.9f) else 0f

    /** Current trip fuel economy in km/L (returns null if no fuel burned yet). */
    val tripKmPerL: Float?
        get() = if (tripDistanceKm >= 0.2f && tripFuelLiters >= 0.01f) {
            (tripDistanceKm / tripFuelLiters).coerceAtMost(99.9f)
        } else {
            null
        }

    /** Current trip equivalent combined economy (electric kWh converted at 8.9 kWh/L gas equiv). */
    val tripCombinedKmPerLEquiv: Float?
        get() {
            val equivLiters = tripFuelLiters + (tripElectricKwh / 8.9f)
            return if (tripDistanceKm >= 0.2f && equivLiters >= 0.01f) {
                (tripDistanceKm / equivLiters).coerceAtMost(199.9f)
            } else {
                null
            }
        }

    /** Remaining fuel in liters for Song Plus DM-i 2024 (60L tank). */
    fun remainingFuelLiters(tankCapacityLiters: Float = 60f): Float =
        (tankCapacityLiters * (fuelPercent.coerceIn(0, 100) / 100f))

    /** Remaining battery energy in kWh (18.3 kWh Blade battery). */
    fun remainingBatteryKwh(nominalKwh: Float = 18.3f): Float =
        (nominalKwh * (socExactPercent.coerceIn(0f, 100f) / 100f))

    /** Estimated running cost per km in BRL based on current mode & consumption. */
    fun estimatedCostPerKmBrl(gasPriceBrl: Float, kwhTariffBrl: Float): Float {
        return if (evHevMode.equals("EV", ignoreCase = true) || instantFuelLPer100Km <= 0.1f) {
            (consumptionKwhPer100 / 100f) * kwhTariffBrl
        } else {
            (instantFuelLPer100Km / 100f) * gasPriceBrl
        }
    }

    fun battery12vHealthLabel(): String = when {
        battery12vVolts >= 12.6f -> "Saudável"
        battery12vVolts >= 12.1f -> "Normal"
        battery12vVolts > 0f -> "Atenção"
        else -> "N/D"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("gear", gear)
        put("isCharging", isCharging)
        put("speedKmh", speedKmh.toDouble())
        put("socPercent", socPercent)
        put("socExactPercent", socExactPercent.toDouble())
        put("evRangeKm", evRangeKm)
        put("fuelRangeKm", fuelRangeKm)
        put("fuelPercent", fuelPercent)
        put("totalRangeKm", totalRangeKm)
        put("battery12vVolts", battery12vVolts.toDouble())
        put("powerKw", powerKw.toDouble())
        put("consumptionKwhPer100", consumptionKwhPer100.toDouble())
        put("instantFuelLPer100Km", instantFuelLPer100Km.toDouble())
        put("instantKmPerL", instantKmPerL.toDouble())
        put("avg50KmPerL", avg50KmPerL.toDouble())
        put("tripDistanceKm", tripDistanceKm.toDouble())
        put("tripFuelLiters", tripFuelLiters.toDouble())
        put("tripElectricKwh", tripElectricKwh.toDouble())
        put("tripActive", tripActive)
        put("chargingPowerKw", chargingPowerKw.toDouble())
        put("chargeEtaMin", chargeEtaMin)
        put("outsideTempC", outsideTempC)
        put("cabinTempC", cabinTempC)
        put("doorsLocked", doorsLocked)
        put("windowsState", windowsState.name)
        put("sunroofState", sunroofState.name)
        put("sunshadeOpen", sunshadeOpen)
        put("trunkOpen", trunkOpen)
        put("acOn", acOn)
        put("acAutoMode", acAutoMode)
        put("acCompressorOn", acCompressorOn)
        put("acMaxCool", acMaxCool)
        put("acDualZone", acDualZone)
        put("acTargetTempC", acTargetTempC)
        put("acPassengerTempC", acPassengerTempC)
        put("acFanLevel", acFanLevel)
        put("acCycleMode", acCycleMode.name)
        put("acFrontDefrost", acFrontDefrost)
        put("acRearDefrost", acRearDefrost)
        put("acAirPurifier", acAirPurifier)
        put("seatVentLevel", seatVentLevel)
        put("seatHeatLevel", seatHeatLevel)
        put("seatPassVentLevel", seatPassVentLevel)
        put("seatPassHeatLevel", seatPassHeatLevel)
        put("lightsFlashing", lightsFlashing)
        put("driveMode", driveMode)
        put("highRegen", highRegen)
        put("evHevMode", evHevMode)
        put("steeringFeel", steeringFeel)
        put("brakeFeel", brakeFeel)
        put("laneAssistMode", laneAssistMode)
        put("laneAssistFeel", laneAssistFeel)
        put("socTargetPercent", socTargetPercent)
        put("sentryArmed", sentryArmed)
        put("dashcamRecording", dashcamRecording)
        put("telemetryLive", telemetryLive)
        put("routeRecording", routeRecording)
        put("routePointsCount", routePointsCount)
        put("routeDistanceKm", routeDistanceKm.toDouble())
        routeSlopePercent?.let { put("routeSlopePercent", it.toDouble()) }
        routeAltitudeM?.let { put("routeAltitudeM", it) }
        put("lastActionStatus", lastActionStatus)
        put("windowLevels", JSONObject(windowLevels))
        put("tpmsPsi", JSONArray(tpmsPsi))
    }

    fun hasAnySeatActive(): Boolean =
        seatVentLevel > 0 || seatHeatLevel > 0 ||
            seatPassVentLevel > 0 || seatPassHeatLevel > 0

    fun seatShortLabel(): String = when {
        seatVentLevel > 0 && seatPassVentLevel > 0 -> "V$seatVentLevel·V$seatPassVentLevel"
        seatHeatLevel > 0 && seatPassHeatLevel > 0 -> "A$seatHeatLevel·A$seatPassHeatLevel"
        seatVentLevel > 0 -> "Vent $seatVentLevel"
        seatHeatLevel > 0 -> "Aq. $seatHeatLevel"
        seatPassVentLevel > 0 -> "P:V$seatPassVentLevel"
        seatPassHeatLevel > 0 -> "P:A$seatPassHeatLevel"
        else -> "Bancos"
    }

    fun climateShortLabel(): String = when {
        !acOn -> "A/C OFF"
        acMaxCool -> "MAX 17°"
        acDualZone -> "${acTargetTempC}°|${acPassengerTempC}°"
        else -> "${acTargetTempC}°C · V$acFanLevel"
    }

    fun bodyStatusLine(): String {
        val lockTxt = if (doorsLocked) "Fechadas" else "Abertas"
        val trunkTxt = if (trunkOpen) " · Malas: Aberto" else ""
        return "Travas: $lockTxt · Vidros: ${windowsState.labelPt} · Teto: ${sunroofState.labelPt}$trunkTxt"
    }
}

class VehicleStateStore(initial: VehicleSnapshot = VehicleSnapshot()) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<VehicleSnapshot> = _state.asStateFlow()

    val current: VehicleSnapshot
        get() = _state.value

    fun update(transform: (VehicleSnapshot) -> VehicleSnapshot) {
        _state.value = transform(_state.value)
    }

    fun toJson(): JSONObject = _state.value.toJson()
}
