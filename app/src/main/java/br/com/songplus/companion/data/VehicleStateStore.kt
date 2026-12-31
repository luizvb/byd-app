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
    val lastActionStatus: String = "Pronto · Song Plus DM-i 2024",
    val hasRealData: Boolean = false,
    val lastTelemetrySyncMs: Long = 0L,
    val odometerKm: Float? = null,
    val sohRealPercent: Float? = null,
    val batteryTempAvgC: Float? = null,
    val chargingRestMinutes: Int? = null,
    val pm25In: Int? = null,
    val pm25Out: Int? = null,
    val epbState: Int? = null,
    val powerLevel: Int? = null,
    val tripElectricKwhNet: Float = 0.0f,
    val evTripDistanceKm: Float = 0.0f,
    val hevTripDistanceKm: Float = 0.0f
) {
    companion object {
        /** Gasoline C E30 (Brazil standard since Aug 2025): ~29.07 MJ/L ≈ 8.08 kWh/L. */
        const val FUEL_ENERGY_E30_KWH_PER_L = 8.08f
        /** Gasoline C E32 (Brazil temporary Resolution CNPE 9/2026): ≈ 7.95 kWh/L. */
        const val FUEL_ENERGY_E32_KWH_PER_L = 7.95f
        /** Default Song Plus DM-i Blade LFP usable fraction (~16.1 kWh of 18.3 kWh nominal). */
        const val DEFAULT_LFP_USABLE_RATIO = 0.88f
        /** Typical AC On-Board Charger efficiency (3.3–6.6 kW wallbox). */
        const val DEFAULT_AC_OBC_EFFICIENCY = 0.90f
    }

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

    /** Current trip HEV-only fuel economy when distance split is available. */
    val tripHevKmPerL: Float?
        get() = if (hevTripDistanceKm >= 0.2f && tripFuelLiters >= 0.01f) {
            (hevTripDistanceKm / tripFuelLiters).coerceAtMost(99.9f)
        } else {
            null
        }

    /** Current trip equivalent combined economy (BR E30 default: 8.08 kWh/L, signed net electric energy). */
    val tripCombinedKmPerLEquiv: Float?
        get() = tripCombinedKmPerLEquiv(FUEL_ENERGY_E30_KWH_PER_L)

    fun tripCombinedKmPerLEquiv(fuelEnergyKwhPerL: Float): Float? {
        val safeFactor = fuelEnergyKwhPerL.coerceIn(5.0f, 11.0f)
        val netKwh = if (tripElectricKwhNet != 0f) tripElectricKwhNet else tripElectricKwh
        val equivLiters = tripFuelLiters + (netKwh / safeFactor)
        return if (tripDistanceKm >= 0.2f && equivLiters >= 0.01f) {
            (tripDistanceKm / equivLiters).coerceAtMost(199.9f)
        } else {
            null
        }
    }

    /** Returns true if telemetry has never been synced or is older than [maxAgeMs]. */
    fun isStale(nowMs: Long = System.currentTimeMillis(), maxAgeMs: Long = 30_000L): Boolean =
        !telemetryLive || lastTelemetrySyncMs <= 0L || (nowMs - lastTelemetrySyncMs > maxAgeMs)

    /** Remaining fuel in liters for Song Plus DM-i 2024 (60L tank). */
    fun remainingFuelLiters(tankCapacityLiters: Float = 60f): Float =
        (tankCapacityLiters * (fuelPercent.coerceIn(0, 100) / 100f))

    /** Remaining battery energy in kWh (18.3 kWh Blade battery). */
    fun remainingBatteryKwh(nominalKwh: Float = 18.3f): Float =
        (nominalKwh * (socExactPercent.coerceIn(0f, 100f) / 100f))

    /** Estimated usable battery capacity (kWh) after LFP bottom reserve buffer. */
    fun usableBatteryKwh(nominalKwh: Float = 18.3f, usableRatio: Float = DEFAULT_LFP_USABLE_RATIO): Float =
        nominalKwh.coerceAtLeast(1f) * usableRatio.coerceIn(0.70f, 1.0f)

    /**
     * Estimated running cost per km in BRL (blended electric + fuel in HEV mode).
     * Applies AC OBC efficiency factor (~90% at 3.3–6.6 kW) so grid cost reflects real wall draw.
     */
    fun estimatedCostPerKmBrl(
        gasPriceBrl: Float,
        kwhTariffBrl: Float,
        obcEfficiency: Float = DEFAULT_AC_OBC_EFFICIENCY
    ): Float {
        val eta = obcEfficiency.coerceIn(0.75f, 1.0f)
        val effectiveTariff = kwhTariffBrl / eta
        val fuelCost = if (instantFuelLPer100Km > 0.1f) (instantFuelLPer100Km / 100f) * gasPriceBrl else 0f
        val elecKwhPer100 = when {
            speedKmh >= 5f && powerKw != 0f -> ((powerKw / speedKmh) * 100f).coerceIn(-60f, 120f)
            consumptionKwhPer100 > 0.1f -> consumptionKwhPer100
            else -> 0f
        }
        val elecCost = (elecKwhPer100 / 100f) * effectiveTariff
        return when {
            evHevMode.equals("EV", ignoreCase = true) && fuelCost <= 0.001f -> elecCost.coerceAtLeast(0f)
            fuelCost > 0f && elecKwhPer100 != 0f -> (fuelCost + elecCost).coerceAtLeast(0f)
            fuelCost > 0f -> fuelCost
            else -> elecCost.coerceAtLeast(0f)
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
        put("tripElectricKwhNet", tripElectricKwhNet.toDouble())
        put("evTripDistanceKm", evTripDistanceKm.toDouble())
        put("hevTripDistanceKm", hevTripDistanceKm.toDouble())
        put("tripActive", tripActive)
        put("chargingPowerKw", chargingPowerKw.toDouble())
        put("chargeEtaMin", chargeEtaMin)
        chargingRestMinutes?.let { put("chargingRestMinutes", it) }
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
        put("hasRealData", hasRealData)
        put("lastTelemetrySyncMs", lastTelemetrySyncMs)
        odometerKm?.let { put("odometerKm", it.toDouble()) }
        sohRealPercent?.let { put("sohRealPercent", it.toDouble()) }
        batteryTempAvgC?.let { put("batteryTempAvgC", it.toDouble()) }
        pm25In?.let { put("pm25In", it) }
        pm25Out?.let { put("pm25Out", it) }
        epbState?.let { put("epbState", it) }
        powerLevel?.let { put("powerLevel", it) }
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
        else -> "Desligados"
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
