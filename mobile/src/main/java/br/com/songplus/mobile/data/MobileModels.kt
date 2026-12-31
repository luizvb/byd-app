package br.com.songplus.mobile.data

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

enum class ConnectionMode(val labelPt: String) {
    DIRECT_HTTP("Direto / Túnel"),
    CLOUD_RELAY("Nuvem / Internet"),
    DEMO("Modo Demo");

    companion object {
        fun fromName(name: String?): ConnectionMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: DEMO
    }
}

enum class ConnectionHealth(val badgePt: String) {
    LIVE("● AO VIVO"),
    STALE("● DESATUALIZADO"),
    OFFLINE("● OFFLINE"),
    DEMO("● DEMO")
}

enum class AutonomyMetric(val labelPt: String, val unit: String, val colorHex: String) {
    SOC("SoC %", "%", "#38BDF8"),
    TOTAL_RANGE("Total km", "km", "#22C55E"),
    EV_RANGE("EV km", "km", "#38BDF8"),
    CONSUMPTION_KML("km/L", "km/L", "#F59E0B"),
    BATTERY_12V("12V", "V", "#A855F7")
}

enum class TimeRangeFilter(val labelPt: String, val windowMs: Long?) {
    H24("24h", 24L * 60 * 60 * 1000),
    D7("7d", 7L * 24 * 60 * 60 * 1000),
    D30("30d", 30L * 24 * 60 * 60 * 1000),
    ALL("Tudo", null)
}

enum class RouteColorMetric(
    val labelPt: String,
    val legendLow: String,
    val legendHigh: String
) {
    CONSUMPTION("Consumo", "Regen / Eficiente", "Alto consumo"),
    SLOPE("Inclinação", "Descida", "Subida"),
    POWER_KW("Potência", "Regen (-kW)", "Alta (+kW)"),
    SPEED("Velocidade", "0–40 km/h", "100+ km/h"),
    SOC("SoC %", "Baixa", "Cheia")
}

data class VehicleStatus(
    val gear: String = "P",
    val isCharging: Boolean = false,
    val speedKmh: Float = 0f,
    val socPercent: Int = 76,
    val socExactPercent: Float = 76.4f,
    val evRangeKm: Int = 52,
    val fuelRangeKm: Int = 815,
    val fuelPercent: Int = 88,
    val totalRangeKm: Int = 867,
    val battery12vVolts: Float = 13.8f,
    val powerKw: Float = 0.0f,
    val consumptionKwhPer100: Float = 13.9f,
    val instantFuelLPer100Km: Float = 4.9f,
    val instantKmPerL: Float = 20.4f,
    val avg50KmPerL: Float = 21.1f,
    val tripDistanceKm: Float = 0f,
    val tripFuelLiters: Float = 0f,
    val tripElectricKwh: Float = 0f,
    val tripActive: Boolean = false,
    val chargingPowerKw: Float = 0f,
    val chargeEtaMin: Int = 0,
    val outsideTempC: Int = 27,
    val cabinTempC: Int = 22,
    val tpmsPsi: List<Int> = listOf(36, 36, 35, 36),
    val doorsLocked: Boolean = true,
    val windowsState: String = "CLOSED",
    val windowLevels: Map<String, Int> = mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0),
    val sunroofState: String = "CLOSED",
    val sunshadeOpen: Boolean = false,
    val trunkOpen: Boolean = false,
    val acOn: Boolean = false,
    val acAutoMode: Boolean = true,
    val acMaxCool: Boolean = false,
    val acDualZone: Boolean = false,
    val acTargetTempC: Int = 22,
    val acPassengerTempC: Int = 22,
    val acFanLevel: Int = 2,
    val acCycleMode: String = "INTERNAL",
    val acFrontDefrost: Boolean = false,
    val acRearDefrost: Boolean = false,
    val acAirPurifier: Boolean = false,
    val seatVentLevel: Int = 0,
    val seatHeatLevel: Int = 0,
    val seatPassVentLevel: Int = 0,
    val seatPassHeatLevel: Int = 0,
    val driveMode: String = "Eco",
    val highRegen: Boolean = true,
    val evHevMode: String = "EV",
    val steeringFeel: String = "Comfort",
    val brakeFeel: String = "Comfort",
    val laneAssistMode: String = "Manutencao",
    val laneAssistFeel: String = "Normal",
    val socTargetPercent: Int = 0,
    val sentryArmed: Boolean = false,
    val dashcamRecording: Boolean = false,
    val telemetryLive: Boolean = false,
    val clipsCount: Int = 0,
    val lastActionStatus: String = "Pronto"
) {
    fun remainingFuelLiters(tankLiters: Float = 60f): Float =
        tankLiters * (fuelPercent.coerceIn(0, 100) / 100f)

    fun remainingBatteryKwh(nominalKwh: Float = 18.3f): Float =
        nominalKwh * (socExactPercent.coerceIn(0f, 100f) / 100f)

    fun battery12vHealthLabel(): String = when {
        battery12vVolts >= 12.6f -> "Saudável"
        battery12vVolts >= 12.1f -> "Normal"
        battery12vVolts > 0f -> "Atenção"
        else -> "N/D"
    }

    fun windowsLabelPt(): String = when (windowsState.uppercase()) {
        "VENTED" -> "Fresta 15%"
        "OPEN" -> "Abertos"
        else -> "Fechados"
    }

    fun sunroofLabelPt(): String = when (sunroofState.uppercase()) {
        "TILTED" -> "Basculado"
        "OPEN" -> "Aberto"
        else -> "Fechado"
    }

    fun climateSummary(): String = when {
        !acOn -> "A/C Desligado · Cabine ${cabinTempC}°C"
        acMaxCool -> "MAX COOL 17°C · Vent. 7"
        acDualZone -> "ON · Mot ${acTargetTempC}°C | Pass ${acPassengerTempC}°C · V$acFanLevel"
        else -> "ON · ${acTargetTempC}°C · Vent. $acFanLevel"
    }

    fun bodySummary(): String {
        val lockTxt = if (doorsLocked) "Travadas" else "Destravadas"
        val trunkTxt = if (trunkOpen) "Aberto" else "Fechado"
        return "Portas: $lockTxt · Vidros: ${windowsLabelPt()} · Teto: ${sunroofLabelPt()} · Porta-malas: $trunkTxt"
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
        put("tpmsPsi", JSONArray(tpmsPsi))
        put("doorsLocked", doorsLocked)
        put("windowsState", windowsState)
        put("windowLevels", JSONObject(windowLevels))
        put("sunroofState", sunroofState)
        put("sunshadeOpen", sunshadeOpen)
        put("trunkOpen", trunkOpen)
        put("acOn", acOn)
        put("acAutoMode", acAutoMode)
        put("acMaxCool", acMaxCool)
        put("acDualZone", acDualZone)
        put("acTargetTempC", acTargetTempC)
        put("acPassengerTempC", acPassengerTempC)
        put("acFanLevel", acFanLevel)
        put("acCycleMode", acCycleMode)
        put("acFrontDefrost", acFrontDefrost)
        put("acRearDefrost", acRearDefrost)
        put("acAirPurifier", acAirPurifier)
        put("seatVentLevel", seatVentLevel)
        put("seatHeatLevel", seatHeatLevel)
        put("seatPassVentLevel", seatPassVentLevel)
        put("seatPassHeatLevel", seatPassHeatLevel)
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
        put("clipsCount", clipsCount)
        put("lastActionStatus", lastActionStatus)
    }

    companion object {
        fun fromJson(obj: JSONObject): VehicleStatus {
            val tpmsArr = obj.optJSONArray("tpmsPsi")
            val tpms = if (tpmsArr != null && tpmsArr.length() == 4) {
                List(4) { tpmsArr.optInt(it, 36) }
            } else {
                listOf(36, 36, 35, 36)
            }
            val winObj = obj.optJSONObject("windowLevels")
            val winMap = mutableMapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0)
            if (winObj != null) {
                winMap.keys.forEach { k -> winMap[k] = winObj.optInt(k, 0) }
            }
            val instantL100 = obj.optDouble("instantFuelLPer100Km", 5.0).toFloat()
            val instantKmL = obj.optDouble(
                "instantKmPerL",
                if (instantL100 > 0.1f) (100f / instantL100).toDouble() else 0.0
            ).toFloat()
            return VehicleStatus(
                gear = obj.optString("gear", "P"),
                isCharging = obj.optBoolean("isCharging", false),
                speedKmh = obj.optDouble("speedKmh", 0.0).toFloat(),
                socPercent = obj.optInt("socPercent", 0),
                socExactPercent = obj.optDouble("socExactPercent", obj.optInt("socPercent", 0).toDouble()).toFloat(),
                evRangeKm = obj.optInt("evRangeKm", 0),
                fuelRangeKm = obj.optInt("fuelRangeKm", 0),
                fuelPercent = obj.optInt("fuelPercent", 0),
                totalRangeKm = obj.optInt("totalRangeKm", 0),
                battery12vVolts = obj.optDouble("battery12vVolts", 12.6).toFloat(),
                powerKw = obj.optDouble("powerKw", 0.0).toFloat(),
                consumptionKwhPer100 = obj.optDouble("consumptionKwhPer100", 14.0).toFloat(),
                instantFuelLPer100Km = instantL100,
                instantKmPerL = instantKmL,
                avg50KmPerL = obj.optDouble("avg50KmPerL", 0.0).toFloat(),
                tripDistanceKm = obj.optDouble("tripDistanceKm", 0.0).toFloat(),
                tripFuelLiters = obj.optDouble("tripFuelLiters", 0.0).toFloat(),
                tripElectricKwh = obj.optDouble("tripElectricKwh", 0.0).toFloat(),
                tripActive = obj.optBoolean("tripActive", false),
                chargingPowerKw = obj.optDouble("chargingPowerKw", 0.0).toFloat(),
                chargeEtaMin = obj.optInt("chargeEtaMin", 0),
                outsideTempC = obj.optInt("outsideTempC", 25),
                cabinTempC = obj.optInt("cabinTempC", 22),
                tpmsPsi = tpms,
                doorsLocked = obj.optBoolean("doorsLocked", true),
                windowsState = obj.optString("windowsState", "CLOSED"),
                windowLevels = winMap,
                sunroofState = obj.optString("sunroofState", "CLOSED"),
                sunshadeOpen = obj.optBoolean("sunshadeOpen", false),
                trunkOpen = obj.optBoolean("trunkOpen", false),
                acOn = obj.optBoolean("acOn", false),
                acAutoMode = obj.optBoolean("acAutoMode", true),
                acMaxCool = obj.optBoolean("acMaxCool", false),
                acDualZone = obj.optBoolean("acDualZone", false),
                acTargetTempC = obj.optInt("acTargetTempC", 22),
                acPassengerTempC = obj.optInt("acPassengerTempC", 22),
                acFanLevel = obj.optInt("acFanLevel", 2),
                acCycleMode = obj.optString("acCycleMode", "INTERNAL"),
                acFrontDefrost = obj.optBoolean("acFrontDefrost", false),
                acRearDefrost = obj.optBoolean("acRearDefrost", false),
                acAirPurifier = obj.optBoolean("acAirPurifier", false),
                seatVentLevel = obj.optInt("seatVentLevel", 0),
                seatHeatLevel = obj.optInt("seatHeatLevel", 0),
                seatPassVentLevel = obj.optInt("seatPassVentLevel", 0),
                seatPassHeatLevel = obj.optInt("seatPassHeatLevel", 0),
                driveMode = obj.optString("driveMode", "Eco"),
                highRegen = obj.optBoolean("highRegen", true),
                evHevMode = obj.optString("evHevMode", "HEV"),
                steeringFeel = obj.optString("steeringFeel", "Comfort"),
                brakeFeel = obj.optString("brakeFeel", "Comfort"),
                laneAssistMode = obj.optString("laneAssistMode", "Off"),
                laneAssistFeel = obj.optString("laneAssistFeel", "Normal"),
                socTargetPercent = obj.optInt("socTargetPercent", 0),
                sentryArmed = obj.optBoolean("sentryArmed", false),
                dashcamRecording = obj.optBoolean("dashcamRecording", false),
                telemetryLive = obj.optBoolean("telemetryLive", false),
                clipsCount = obj.optInt("clipsCount", 0),
                lastActionStatus = obj.optString("lastActionStatus", "Pronto")
            )
        }
    }
}

data class AutonomySample(
    val timestampMs: Long,
    val socPercent: Int,
    val socExactPercent: Float,
    val evRangeKm: Int,
    val fuelRangeKm: Int,
    val fuelPercent: Int,
    val totalRangeKm: Int,
    val battery12vVolts: Float,
    val powerKw: Float,
    val instantKmPerL: Float,
    val avg50KmPerL: Float,
    val consumptionKwhPer100: Float,
    val outsideTempC: Int,
    val gear: String,
    val isCharging: Boolean,
    val chargingPowerKw: Float,
    val evHevMode: String,
    val driveMode: String
) {
    fun valueFor(metric: AutonomyMetric): Float = when (metric) {
        AutonomyMetric.SOC -> socExactPercent
        AutonomyMetric.TOTAL_RANGE -> totalRangeKm.toFloat()
        AutonomyMetric.EV_RANGE -> evRangeKm.toFloat()
        AutonomyMetric.CONSUMPTION_KML -> if (avg50KmPerL > 0.1f) avg50KmPerL else instantKmPerL
        AutonomyMetric.BATTERY_12V -> battery12vVolts
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("timestampMs", timestampMs)
        put("socPercent", socPercent)
        put("socExactPercent", socExactPercent.toDouble())
        put("evRangeKm", evRangeKm)
        put("fuelRangeKm", fuelRangeKm)
        put("fuelPercent", fuelPercent)
        put("totalRangeKm", totalRangeKm)
        put("battery12vVolts", battery12vVolts.toDouble())
        put("powerKw", powerKw.toDouble())
        put("instantKmPerL", instantKmPerL.toDouble())
        put("avg50KmPerL", avg50KmPerL.toDouble())
        put("consumptionKwhPer100", consumptionKwhPer100.toDouble())
        put("outsideTempC", outsideTempC)
        put("gear", gear)
        put("isCharging", isCharging)
        put("chargingPowerKw", chargingPowerKw.toDouble())
        put("evHevMode", evHevMode)
        put("driveMode", driveMode)
    }

    companion object {
        fun fromJson(obj: JSONObject): AutonomySample = AutonomySample(
            timestampMs = obj.optLong("timestampMs", 0L),
            socPercent = obj.optInt("socPercent", 0),
            socExactPercent = obj.optDouble("socExactPercent", obj.optInt("socPercent", 0).toDouble()).toFloat(),
            evRangeKm = obj.optInt("evRangeKm", 0),
            fuelRangeKm = obj.optInt("fuelRangeKm", 0),
            fuelPercent = obj.optInt("fuelPercent", 0),
            totalRangeKm = obj.optInt("totalRangeKm", 0),
            battery12vVolts = obj.optDouble("battery12vVolts", 12.6).toFloat(),
            powerKw = obj.optDouble("powerKw", 0.0).toFloat(),
            instantKmPerL = obj.optDouble("instantKmPerL", 0.0).toFloat(),
            avg50KmPerL = obj.optDouble("avg50KmPerL", 0.0).toFloat(),
            consumptionKwhPer100 = obj.optDouble("consumptionKwhPer100", 0.0).toFloat(),
            outsideTempC = obj.optInt("outsideTempC", 25),
            gear = obj.optString("gear", "P"),
            isCharging = obj.optBoolean("isCharging", false),
            chargingPowerKw = obj.optDouble("chargingPowerKw", 0.0).toFloat(),
            evHevMode = obj.optString("evHevMode", "HEV"),
            driveMode = obj.optString("driveMode", "Eco")
        )
    }
}

data class TripItem(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val distanceKm: Float,
    val durationMin: Int,
    val electricKwh: Float,
    val fuelLiters: Float,
    val electricCostBrl: Float,
    val fuelCostBrl: Float,
    val savingsVsGasBrl: Float,
    val source: String,
    val startSocPercent: Int?,
    val endSocPercent: Int?,
    val avgFuelKmPerL: Float?,
    val driveMode: String?,
    val evHevMode: String?
) {
    val totalCostBrl: Float get() = electricCostBrl + fuelCostBrl

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("distanceKm", distanceKm.toDouble())
        put("durationMin", durationMin)
        put("electricKwh", electricKwh.toDouble())
        put("fuelLiters", fuelLiters.toDouble())
        put("electricCostBrl", electricCostBrl.toDouble())
        put("fuelCostBrl", fuelCostBrl.toDouble())
        put("totalCostBrl", totalCostBrl.toDouble())
        put("savingsVsGasBrl", savingsVsGasBrl.toDouble())
        put("source", source)
        startSocPercent?.let { put("startSocPercent", it) }
        endSocPercent?.let { put("endSocPercent", it) }
        avgFuelKmPerL?.let { put("avgFuelKmPerL", it.toDouble()) }
        driveMode?.let { put("driveMode", it) }
        evHevMode?.let { put("evHevMode", it) }
    }

    companion object {
        fun fromJson(obj: JSONObject): TripItem = TripItem(
            id = obj.optString("id", ""),
            startedAtMs = obj.optLong("startedAtMs", obj.optLong("timestampMs", 0L)),
            endedAtMs = obj.optLong("endedAtMs", obj.optLong("timestampMs", 0L)),
            distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
            durationMin = obj.optInt("durationMin", 0),
            electricKwh = obj.optDouble("electricKwh", 0.0).toFloat(),
            fuelLiters = obj.optDouble("fuelLiters", 0.0).toFloat(),
            electricCostBrl = obj.optDouble("electricCostBrl", 0.0).toFloat(),
            fuelCostBrl = obj.optDouble("fuelCostBrl", 0.0).toFloat(),
            savingsVsGasBrl = obj.optDouble("savingsVsGasBrl", 0.0).toFloat(),
            source = obj.optString("source", "MANUAL"),
            startSocPercent = if (obj.has("startSocPercent") && !obj.isNull("startSocPercent")) obj.optInt("startSocPercent") else null,
            endSocPercent = if (obj.has("endSocPercent") && !obj.isNull("endSocPercent")) obj.optInt("endSocPercent") else null,
            avgFuelKmPerL = if (obj.has("avgFuelKmPerL") && !obj.isNull("avgFuelKmPerL")) obj.optDouble("avgFuelKmPerL").toFloat() else null,
            driveMode = obj.optString("driveMode").takeIf { it.isNotBlank() },
            evHevMode = obj.optString("evHevMode").takeIf { it.isNotBlank() }
        )
    }
}

data class ChargeItem(
    val id: String,
    val timestampMs: Long,
    val type: String,
    val startSoc: Int,
    val endSoc: Int,
    val kwhAdded: Float,
    val costBrl: Float
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("type", type)
        put("startSoc", startSoc)
        put("endSoc", endSoc)
        put("kwhAdded", kwhAdded.toDouble())
        put("costBrl", costBrl.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject): ChargeItem = ChargeItem(
            id = obj.optString("id", ""),
            timestampMs = obj.optLong("timestampMs", 0L),
            type = obj.optString("type", "AC"),
            startSoc = obj.optInt("startSoc", 0),
            endSoc = obj.optInt("endSoc", 100),
            kwhAdded = obj.optDouble("kwhAdded", 0.0).toFloat(),
            costBrl = obj.optDouble("costBrl", 0.0).toFloat()
        )
    }
}

data class HistoryTotals(
    val tripCount: Int = 0,
    val chargeCount: Int = 0,
    val totalDistanceKm: Float = 0f,
    val totalElectricKwh: Float = 0f,
    val totalFuelLiters: Float = 0f,
    val totalSavingsBrl: Float = 0f,
    val totalChargeCostBrl: Float = 0f,
    val totalChargeKwh: Float = 0f,
    val overallKmPerL: Float? = null,
    val lastSohPercent: Float? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("tripCount", tripCount)
        put("chargeCount", chargeCount)
        put("totalDistanceKm", totalDistanceKm.toDouble())
        put("totalElectricKwh", totalElectricKwh.toDouble())
        put("totalFuelLiters", totalFuelLiters.toDouble())
        put("totalSavingsBrl", totalSavingsBrl.toDouble())
        put("totalChargeCostBrl", totalChargeCostBrl.toDouble())
        put("totalChargeKwh", totalChargeKwh.toDouble())
        overallKmPerL?.let { put("overallKmPerL", it.toDouble()) }
        lastSohPercent?.let { put("lastSohPercent", it.toDouble()) }
    }

    companion object {
        fun fromJson(obj: JSONObject): HistoryTotals = HistoryTotals(
            tripCount = obj.optInt("tripCount", 0),
            chargeCount = obj.optInt("chargeCount", 0),
            totalDistanceKm = obj.optDouble("totalDistanceKm", 0.0).toFloat(),
            totalElectricKwh = obj.optDouble("totalElectricKwh", 0.0).toFloat(),
            totalFuelLiters = obj.optDouble("totalFuelLiters", 0.0).toFloat(),
            totalSavingsBrl = obj.optDouble("totalSavingsBrl", 0.0).toFloat(),
            totalChargeCostBrl = obj.optDouble("totalChargeCostBrl", 0.0).toFloat(),
            totalChargeKwh = obj.optDouble("totalChargeKwh", 0.0).toFloat(),
            overallKmPerL = if (obj.has("overallKmPerL") && !obj.isNull("overallKmPerL")) obj.optDouble("overallKmPerL").toFloat() else null,
            lastSohPercent = if (obj.has("lastSohPercent") && !obj.isNull("lastSohPercent")) obj.optDouble("lastSohPercent").toFloat() else null
        )
    }
}

data class HistoryParameters(
    val batteryNominalKwh: Float = 18.3f,
    val fuelTankCapacityLiters: Float = 60f,
    val gasPriceBrl: Float = 6.10f,
    val acTariffBrl: Float = 0.85f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("batteryNominalKwh", batteryNominalKwh.toDouble())
        put("fuelTankCapacityLiters", fuelTankCapacityLiters.toDouble())
        put("gasPriceBrl", gasPriceBrl.toDouble())
        put("acTariffBrl", acTariffBrl.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject): HistoryParameters = HistoryParameters(
            batteryNominalKwh = obj.optDouble("batteryNominalKwh", 18.3).toFloat(),
            fuelTankCapacityLiters = obj.optDouble("fuelTankCapacityLiters", 60.0).toFloat(),
            gasPriceBrl = obj.optDouble("gasPriceBrl", 6.10).toFloat(),
            acTariffBrl = obj.optDouble("acTariffBrl", 0.85).toFloat()
        )
    }
}

data class ConsumptionHistoryBundle(
    val parameters: HistoryParameters = HistoryParameters(),
    val totals: HistoryTotals = HistoryTotals(),
    val trips: List<TripItem> = emptyList(),
    val charges: List<ChargeItem> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("parameters", parameters.toJson())
        put("totals", totals.toJson())
        put("trips", JSONArray().apply { trips.forEach { put(it.toJson()) } })
        put("charges", JSONArray().apply { charges.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): ConsumptionHistoryBundle {
            val tripsArr = obj.optJSONArray("trips")
            val chargesArr = obj.optJSONArray("charges")
            return ConsumptionHistoryBundle(
                parameters = obj.optJSONObject("parameters")?.let { HistoryParameters.fromJson(it) } ?: HistoryParameters(),
                totals = obj.optJSONObject("totals")?.let { HistoryTotals.fromJson(it) } ?: HistoryTotals(),
                trips = if (tripsArr != null) List(tripsArr.length()) { TripItem.fromJson(tripsArr.getJSONObject(it)) } else emptyList(),
                charges = if (chargesArr != null) List(chargesArr.length()) { ChargeItem.fromJson(chargesArr.getJSONObject(it)) } else emptyList()
            )
        }
    }
}

data class RouteSessionItem(
    val id: String,
    val name: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val pointCount: Int,
    val distanceKm: Float,
    val durationSec: Int,
    val elevationGainM: Float,
    val maxUphillSlopePercent: Float?,
    val avgSpeedKmh: Float,
    val avgKmPerL: Float?,
    val avgKwhPer100Km: Float?
) {
    fun formattedDuration(): String {
        val total = durationSec.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        return if (h > 0) "${h}h ${m}m" else "${m} min"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("startedAtMs", startedAtMs)
        endedAtMs?.let { put("endedAtMs", it) }
        put("pointCount", pointCount)
        put("distanceKm", distanceKm.toDouble())
        put("durationSec", durationSec)
        put("elevationGainM", elevationGainM.toDouble())
        maxUphillSlopePercent?.let { put("maxUphillSlopePercent", it.toDouble()) }
        put("avgSpeedKmh", avgSpeedKmh.toDouble())
        avgKmPerL?.let { put("avgKmPerL", it.toDouble()) }
        avgKwhPer100Km?.let { put("avgKwhPer100Km", it.toDouble()) }
    }

    companion object {
        fun fromJson(obj: JSONObject): RouteSessionItem = RouteSessionItem(
            id = obj.optString("id", ""),
            name = obj.optString("name", "Rota"),
            startedAtMs = obj.optLong("startedAtMs", 0L),
            endedAtMs = if (obj.has("endedAtMs") && !obj.isNull("endedAtMs")) obj.optLong("endedAtMs") else null,
            pointCount = obj.optInt("pointCount", 0),
            distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
            durationSec = obj.optInt("durationSec", 0),
            elevationGainM = obj.optDouble("elevationGainM", 0.0).toFloat(),
            maxUphillSlopePercent = if (obj.has("maxUphillSlopePercent") && !obj.isNull("maxUphillSlopePercent")) obj.optDouble("maxUphillSlopePercent").toFloat() else null,
            avgSpeedKmh = obj.optDouble("avgSpeedKmh", 0.0).toFloat(),
            avgKmPerL = if (obj.has("avgKmPerL") && !obj.isNull("avgKmPerL")) obj.optDouble("avgKmPerL").toFloat() else null,
            avgKwhPer100Km = if (obj.has("avgKwhPer100Km") && !obj.isNull("avgKwhPer100Km")) obj.optDouble("avgKwhPer100Km").toFloat() else null
        )
    }
}

data class RoutePointItem(
    val timestampMs: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Double? = null,
    val speedKmh: Float = 0f,
    val slopePercent: Float? = null,
    val powerKw: Float? = null,
    val socExactPercent: Float? = null,
    val kmPerL: Float? = null,
    val elecKwhPer100Km: Float? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ts", timestampMs)
        put("lat", latitude)
        put("lon", longitude)
        altitudeM?.let { put("alt", it) }
        put("spd", speedKmh.toDouble())
        slopePercent?.let { put("slpPct", it.toDouble()) }
        powerKw?.let { put("kw", it.toDouble()) }
        socExactPercent?.let { put("soc", it.toDouble()) }
        kmPerL?.let { put("kmL", it.toDouble()) }
        elecKwhPer100Km?.let { put("kwh100", it.toDouble()) }
    }

    companion object {
        fun fromJson(obj: JSONObject): RoutePointItem = RoutePointItem(
            timestampMs = obj.optLong("ts", 0L),
            latitude = obj.optDouble("lat", 0.0),
            longitude = obj.optDouble("lon", 0.0),
            altitudeM = if (obj.has("alt") && !obj.isNull("alt")) obj.optDouble("alt") else null,
            speedKmh = obj.optDouble("spd", 0.0).toFloat(),
            slopePercent = if (obj.has("slpPct") && !obj.isNull("slpPct")) obj.optDouble("slpPct").toFloat() else null,
            powerKw = if (obj.has("kw") && !obj.isNull("kw")) obj.optDouble("kw").toFloat() else null,
            socExactPercent = if (obj.has("soc") && !obj.isNull("soc")) obj.optDouble("soc").toFloat() else null,
            kmPerL = if (obj.has("kmL") && !obj.isNull("kmL")) obj.optDouble("kmL").toFloat() else null,
            elecKwhPer100Km = if (obj.has("kwh100") && !obj.isNull("kwh100")) obj.optDouble("kwh100").toFloat() else null
        )

        fun colorForPoint(p: RoutePointItem, metric: RouteColorMetric): Int = when (metric) {
            RouteColorMetric.CONSUMPTION -> when {
                (p.powerKw != null && p.powerKw < -1.5f) -> Color.parseColor("#38BDF8")
                p.kmPerL != null && p.kmPerL >= 20f -> Color.parseColor("#22C55E")
                p.kmPerL != null && p.kmPerL >= 14f -> Color.parseColor("#84CC16")
                p.kmPerL != null && p.kmPerL >= 10f -> Color.parseColor("#F59E0B")
                p.kmPerL != null -> Color.parseColor("#F43F5E")
                else -> Color.parseColor("#38BDF8")
            }
            RouteColorMetric.SLOPE -> {
                val s = p.slopePercent ?: 0f
                when {
                    s <= -5f -> Color.parseColor("#38BDF8")
                    s <= -1.5f -> Color.parseColor("#38BDF8")
                    s < 2f -> Color.parseColor("#22C55E")
                    s < 5f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }
            RouteColorMetric.POWER_KW -> {
                val kw = p.powerKw ?: 0f
                when {
                    kw < -2f -> Color.parseColor("#38BDF8")
                    kw <= 15f -> Color.parseColor("#22C55E")
                    kw <= 40f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }
            RouteColorMetric.SPEED -> when {
                p.speedKmh < 30f -> Color.parseColor("#38BDF8")
                p.speedKmh < 65f -> Color.parseColor("#22C55E")
                p.speedKmh < 95f -> Color.parseColor("#F59E0B")
                else -> Color.parseColor("#F43F5E")
            }
            RouteColorMetric.SOC -> {
                val soc = p.socExactPercent ?: 50f
                when {
                    soc >= 60f -> Color.parseColor("#22C55E")
                    soc >= 35f -> Color.parseColor("#84CC16")
                    soc >= 20f -> Color.parseColor("#F59E0B")
                    else -> Color.parseColor("#F43F5E")
                }
            }
        }

        fun exportToGpx(session: RouteSessionItem, points: List<RoutePointItem>): String {
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val sb = StringBuilder()
            sb.appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            sb.appendLine("""<gpx version="1.1" creator="Song Plus Mobile" xmlns="http://www.topografix.com/GPX/1/1" xmlns:byd="http://songplus.local/gpx/1">""")
            sb.appendLine("  <metadata><name>${xmlEscape(session.name)}</name></metadata>")
            sb.appendLine("  <trk><name>${xmlEscape(session.name)}</name><trkseg>")
            for (p in points) {
                sb.appendLine("""    <trkpt lat="${String.format(Locale.US, "%.7f", p.latitude)}" lon="${String.format(Locale.US, "%.7f", p.longitude)}">""")
                p.altitudeM?.let { sb.appendLine("      <ele>${String.format(Locale.US, "%.2f", it)}</ele>") }
                sb.appendLine("      <time>${iso.format(Date(p.timestampMs))}</time>")
                sb.appendLine("      <extensions>")
                sb.appendLine("        <byd:speedKmh>${String.format(Locale.US, "%.1f", p.speedKmh)}</byd:speedKmh>")
                p.slopePercent?.let { sb.appendLine("        <byd:slopePercent>${String.format(Locale.US, "%.2f", it)}</byd:slopePercent>") }
                p.powerKw?.let { sb.appendLine("        <byd:powerKw>${String.format(Locale.US, "%.1f", it)}</byd:powerKw>") }
                p.socExactPercent?.let { sb.appendLine("        <byd:socPercent>${String.format(Locale.US, "%.1f", it)}</byd:socPercent>") }
                p.kmPerL?.let { sb.appendLine("        <byd:kmPerL>${String.format(Locale.US, "%.2f", it)}</byd:kmPerL>") }
                sb.appendLine("      </extensions>")
                sb.appendLine("    </trkpt>")
            }
            sb.appendLine("  </trkseg></trk></gpx>")
            return sb.toString()
        }

        fun exportToJson(session: RouteSessionItem, points: List<RoutePointItem>): String {
            val arr = JSONArray()
            points.forEach { arr.put(it.toJson()) }
            return JSONObject().apply {
                put("schemaVersion", 1)
                put("session", session.toJson())
                put("points", arr)
            }.toString(2)
        }

        private fun xmlEscape(raw: String): String =
            raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }
}

data class CameraDescriptorItem(
    val id: String,
    val facingLabel: String,
    val bestVideoWidth: Int,
    val bestVideoHeight: Int
) {
    fun displayLabel(): String = "Câm $id · $facingLabel (${bestVideoWidth}×${bestVideoHeight})"

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("facingLabel", facingLabel)
        put("bestVideoWidth", bestVideoWidth)
        put("bestVideoHeight", bestVideoHeight)
    }

    companion object {
        fun fromJson(obj: JSONObject): CameraDescriptorItem = CameraDescriptorItem(
            id = obj.optString("id", "0"),
            facingLabel = obj.optString("facingLabel", "Externa"),
            bestVideoWidth = obj.optInt("bestVideoWidth", 1280),
            bestVideoHeight = obj.optInt("bestVideoHeight", 720)
        )
    }
}

data class CameraOverview(
    val cameras: List<CameraDescriptorItem> = emptyList(),
    val dashcamRecording: Boolean = false,
    val sentryArmed: Boolean = false,
    val cameraStatus: String = "Câmera parada",
    val clipsCount: Int = 0,
    val storageUsedBytes: Long = 0L,
    val hasLiveSnapshot: Boolean = false,
    val snapshotTimestampMs: Long = 0L,
    val snapshotCameraId: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("cameras", JSONArray().apply { cameras.forEach { put(it.toJson()) } })
        put("dashcamRecording", dashcamRecording)
        put("sentryArmed", sentryArmed)
        put("cameraStatus", cameraStatus)
        put("clipsCount", clipsCount)
        put("storageUsedBytes", storageUsedBytes)
        put("hasLiveSnapshot", hasLiveSnapshot)
        put("snapshotTimestampMs", snapshotTimestampMs)
        put("snapshotCameraId", snapshotCameraId)
    }

    companion object {
        fun fromJson(obj: JSONObject): CameraOverview {
            val arr = obj.optJSONArray("cameras")
            val list = if (arr != null) List(arr.length()) { CameraDescriptorItem.fromJson(arr.getJSONObject(it)) } else emptyList()
            return CameraOverview(
                cameras = list,
                dashcamRecording = obj.optBoolean("dashcamRecording", false),
                sentryArmed = obj.optBoolean("sentryArmed", false),
                cameraStatus = obj.optString("cameraStatus", "Câmera parada"),
                clipsCount = obj.optInt("clipsCount", 0),
                storageUsedBytes = obj.optLong("storageUsedBytes", 0L),
                hasLiveSnapshot = obj.optBoolean("hasLiveSnapshot", false),
                snapshotTimestampMs = obj.optLong("snapshotTimestampMs", 0L),
                snapshotCameraId = obj.optString("snapshotCameraId", "")
            )
        }
    }
}

data class ClipItem(
    val name: String,
    val path: String = "",
    val sizeBytes: Long,
    val timestampMs: Long,
    val isSentry: Boolean
) {
    /** Canonical semantic alias after retiring Sentry mode in v3.2.5 (commit 625b738). */
    val isProtected: Boolean
        get() = isSentry

    fun formattedSize(): String = when {
        sizeBytes >= 1024L * 1024L -> "${"%.1f".format(Locale("pt", "BR"), sizeBytes / (1024.0 * 1024.0))} MB"
        sizeBytes >= 1024L -> "${sizeBytes / 1024L} KB"
        else -> "$sizeBytes B"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("path", path)
        put("sizeBytes", sizeBytes)
        put("timestampMs", timestampMs)
        put("isSentry", isSentry)
    }

    companion object {
        fun fromJson(obj: JSONObject): ClipItem = ClipItem(
            name = obj.optString("name", ""),
            path = obj.optString("path", ""),
            sizeBytes = obj.optLong("sizeBytes", 0L),
            timestampMs = obj.optLong("timestampMs", 0L),
            isSentry = obj.optBoolean("isSentry", false)
        )
    }
}

data class CarSyncBundle(
    val vehicleName: String = "BYD Song Plus DM-i 2024",
    val syncedAtMs: Long = System.currentTimeMillis(),
    val status: VehicleStatus = VehicleStatus(),
    val autonomySamples: List<AutonomySample> = emptyList(),
    val history: ConsumptionHistoryBundle = ConsumptionHistoryBundle(),
    val routes: List<RouteSessionItem> = emptyList(),
    val cameras: CameraOverview = CameraOverview(),
    val clips: List<ClipItem> = emptyList(),
    val latestSnapshotJpeg: ByteArray? = null
) {
    fun toJson(includeSnapshotBase64: Boolean = true): JSONObject = JSONObject().apply {
        put("schemaVersion", 1)
        put("syncedAtMs", syncedAtMs)
        put("vehicleName", vehicleName)
        put("status", status.toJson())
        put(
            "autonomyHistory",
            JSONObject().apply {
                put("schemaVersion", 1)
                put("sampleCount", autonomySamples.size)
                put("samples", JSONArray().apply { autonomySamples.forEach { put(it.toJson()) } })
            }
        )
        put("history", history.toJson())
        put("routes", JSONArray().apply { routes.forEach { put(it.toJson()) } })
        put("cameras", cameras.toJson())
        put("clips", JSONArray().apply { clips.forEach { put(it.toJson()) } })
        if (includeSnapshotBase64 && latestSnapshotJpeg != null && latestSnapshotJpeg.isNotEmpty()) {
            put("latestSnapshotBase64", Base64.getEncoder().encodeToString(latestSnapshotJpeg))
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CarSyncBundle) return false
        return vehicleName == other.vehicleName &&
            syncedAtMs == other.syncedAtMs &&
            status == other.status &&
            autonomySamples == other.autonomySamples &&
            history == other.history &&
            routes == other.routes &&
            cameras == other.cameras &&
            clips == other.clips &&
            (latestSnapshotJpeg contentEquals other.latestSnapshotJpeg)
    }

    override fun hashCode(): Int {
        var result = vehicleName.hashCode()
        result = 31 * result + syncedAtMs.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + (latestSnapshotJpeg?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        fun fromJson(obj: JSONObject): CarSyncBundle {
            val autoObj = obj.optJSONObject("autonomyHistory")
            val autoArr = autoObj?.optJSONArray("samples") ?: obj.optJSONArray("autonomySamples")
            val autoList = if (autoArr != null) {
                List(autoArr.length()) { AutonomySample.fromJson(autoArr.getJSONObject(it)) }
                    .sortedBy { it.timestampMs }
            } else {
                emptyList()
            }

            val routesArr = obj.optJSONArray("routes")
            val routesList = if (routesArr != null) {
                List(routesArr.length()) { RouteSessionItem.fromJson(routesArr.getJSONObject(it)) }
            } else {
                emptyList()
            }

            val clipsArr = obj.optJSONArray("clips")
            val clipsList = if (clipsArr != null) {
                List(clipsArr.length()) { ClipItem.fromJson(clipsArr.getJSONObject(it)) }
            } else {
                emptyList()
            }

            val snapB64 = obj.optString("latestSnapshotBase64", "").trim()
            val snapBytes = if (snapB64.isNotEmpty()) {
                runCatching { Base64.getDecoder().decode(snapB64) }.getOrNull()
            } else {
                null
            }

            val statusObj = obj.optJSONObject("status") ?: JSONObject()
            val historyObj = obj.optJSONObject("history")
            val camerasObj = obj.optJSONObject("cameras")

            return CarSyncBundle(
                vehicleName = obj.optString("vehicleName", "BYD Song Plus DM-i 2024"),
                syncedAtMs = obj.optLong("syncedAtMs", System.currentTimeMillis()),
                status = VehicleStatus.fromJson(statusObj),
                autonomySamples = autoList,
                history = if (historyObj != null) ConsumptionHistoryBundle.fromJson(historyObj) else ConsumptionHistoryBundle(),
                routes = routesList,
                cameras = if (camerasObj != null) CameraOverview.fromJson(camerasObj) else CameraOverview(),
                clips = clipsList,
                latestSnapshotJpeg = snapBytes
            )
        }
    }
}

data class PairingConfig(
    val mode: ConnectionMode,
    val directUrl: String = "",
    val cloudUrl: String = "",
    val token: String = "",
    val vehicleName: String = ""
) {
    companion object {
        fun parse(raw: String): PairingConfig? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("songplus://pair", ignoreCase = true)) {
                val query = trimmed.substringAfter("?", "")
                if (query.isBlank()) return null
                val params = query.split("&").mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    if (idx <= 0) null else {
                        val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                        val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                        k to v
                    }
                }.toMap()
                val direct = params["directUrl"].orEmpty().trim()
                val cloud = params["cloudUrl"].orEmpty().trim()
                val mode = when (params["mode"]?.uppercase()) {
                    "CLOUD_RELAY" -> ConnectionMode.CLOUD_RELAY
                    "DIRECT_HTTP" -> ConnectionMode.DIRECT_HTTP
                    else -> if (cloud.isNotBlank()) ConnectionMode.CLOUD_RELAY else ConnectionMode.DIRECT_HTTP
                }
                return PairingConfig(
                    mode = mode,
                    directUrl = direct,
                    cloudUrl = cloud,
                    token = params["token"].orEmpty().trim(),
                    vehicleName = params["name"].orEmpty().trim()
                )
            }
            if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                val isCloud = trimmed.contains("firebaseio.com", ignoreCase = true) ||
                    trimmed.contains("firebasedatabase.app", ignoreCase = true)
                return if (isCloud) {
                    PairingConfig(mode = ConnectionMode.CLOUD_RELAY, cloudUrl = trimmed)
                } else {
                    PairingConfig(mode = ConnectionMode.DIRECT_HTTP, directUrl = trimmed)
                }
            }
            return null
        }
    }
}

fun formatSlopeSimple(value: Float?): String {
    if (value == null) return "--"
    val sign = if (value > 0.05f) "+" else ""
    return "$sign${"%.1f".format(Locale("pt", "BR"), value)}%"
}

fun formatBrl(value: Float): String =
    "R$ ${"%.2f".format(Locale("pt", "BR"), value)}"

fun formatPsiOrBar(psi: Int, showBar: Boolean): String =
    if (showBar) "${"%.2f".format(Locale("pt", "BR"), psi * 0.0689476f)} bar" else "$psi PSI"

fun deltaFormat(start: Int?, end: Int?): String {
    if (start == null || end == null) return ""
    val diff = end - start
    val sign = if (diff > 0) "+" else ""
    return "$start% → $end% ($sign$diff%)"
}

fun formatAbsKw(powerKw: Float): String =
    if (powerKw < -0.5f) "Regen ${"%.1f".format(Locale("pt", "BR"), abs(powerKw))} kW"
    else "${"%.1f".format(Locale("pt", "BR"), powerKw)} kW"

fun formatRelativeAgePt(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (timestampMs <= 0L) return "sem sincronização"
    val diffSec = ((nowMs - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 10L -> "agora"
        diffSec < 60L -> "há ${diffSec} s"
        diffSec < 3600L -> "há ${diffSec / 60L} min"
        diffSec < 86_400L -> "há ${diffSec / 3600L} h"
        else -> "há ${diffSec / 86_400L} d"
    }
}

fun isSafeHttpUrl(raw: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    return runCatching {
        val uri = java.net.URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
    }.getOrDefault(false)
}
