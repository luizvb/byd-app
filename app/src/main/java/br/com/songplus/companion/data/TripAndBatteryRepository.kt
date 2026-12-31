package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

data class TripRecord(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val startedAtMs: Long = timestampMs,
    val endedAtMs: Long = timestampMs,
    val distanceKm: Float,
    val durationMin: Int,
    val durationSec: Int = durationMin * 60,
    val electricKwh: Float,
    val fuelLiters: Float,
    val electricCostBrl: Float,
    val fuelCostBrl: Float,
    val savingsVsGasBrl: Float,
    val source: String = SOURCE_MANUAL, // "AUTO_GEAR" or "MANUAL"
    val startSocPercent: Int? = null,
    val endSocPercent: Int? = null,
    val startFuelPercent: Int? = null,
    val endFuelPercent: Int? = null,
    val startEvRangeKm: Int? = null,
    val endEvRangeKm: Int? = null,
    val startFuelRangeKm: Int? = null,
    val endFuelRangeKm: Int? = null,
    val startTotalRangeKm: Int? = null,
    val endTotalRangeKm: Int? = null,
    val avgFuelKmPerL: Float? = null,
    val avgElecKwhPer100Km: Float? = null,
    val combinedKmPerLEquiv: Float? = null,
    val avgSpeedKmh: Float? = null,
    val driveMode: String? = null,
    val evHevMode: String? = null,
    val electricKwhNet: Float = electricKwh,
    val evDistanceKm: Float = 0f,
    val hevDistanceKm: Float = 0f,
    val fuelEnergyKwhPerL: Float = VehicleSnapshot.FUEL_ENERGY_E30_KWH_PER_L,
    val formulaVersion: Int = 2
) {
    val totalCostBrl: Float get() = electricCostBrl + fuelCostBrl
    val isAutoGear: Boolean get() = source == SOURCE_AUTO_GEAR
    val socDeltaPercent: Int? get() = if (startSocPercent != null && endSocPercent != null) endSocPercent - startSocPercent else null
    val fuelDeltaPercent: Int? get() = if (startFuelPercent != null && endFuelPercent != null) endFuelPercent - startFuelPercent else null
    val evRangeDeltaKm: Int? get() = if (startEvRangeKm != null && endEvRangeKm != null) endEvRangeKm - startEvRangeKm else null
    val fuelRangeDeltaKm: Int? get() = if (startFuelRangeKm != null && endFuelRangeKm != null) endFuelRangeKm - startFuelRangeKm else null
    val totalRangeDeltaKm: Int? get() = if (startTotalRangeKm != null && endTotalRangeKm != null) endTotalRangeKm - startTotalRangeKm else null

    val effectiveAvgKmPerL: Float?
        get() = avgFuelKmPerL ?: if (distanceKm >= 0.1f && fuelLiters >= 0.01f) {
            (distanceKm / fuelLiters).coerceAtMost(99.9f)
        } else {
            null
        }

    /** Pure combustion efficiency (HEV-only distance divided by fuel burned) when split is available. */
    val effectiveHevKmPerL: Float?
        get() = if (hevDistanceKm >= 0.1f && fuelLiters >= 0.01f) {
            (hevDistanceKm / fuelLiters).coerceAtMost(99.9f)
        } else {
            effectiveAvgKmPerL
        }

    val effectiveAvgElecKwhPer100Km: Float?
        get() = avgElecKwhPer100Km ?: run {
            val denomDist = if (evDistanceKm >= 0.1f) evDistanceKm else distanceKm
            if (denomDist >= 0.1f && electricKwh >= 0.02f) {
                (electricKwh / denomDist) * 100f
            } else {
                null
            }
        }

    val effectiveCombinedKmPerLEquiv: Float?
        get() = combinedKmPerLEquiv ?: run {
            val kwhFactor = fuelEnergyKwhPerL.coerceIn(5.0f, 11.0f)
            val equiv = fuelLiters + (electricKwhNet / kwhFactor)
            if (distanceKm >= 0.1f && equiv >= 0.01f) (distanceKm / equiv).coerceAtMost(199.9f) else null
        }

    fun formattedDuration(): String {
        val totalSec = durationSec.coerceAtLeast(0)
        val hours = totalSec / 3600
        val mins = (totalSec % 3600) / 60
        val secs = totalSec % 60
        return when {
            hours > 0 -> "${hours}h ${mins}min"
            mins > 0 -> if (secs >= 30 && mins < 5) "${mins}min ${secs}s" else "${mins} min"
            else -> "${secs} s"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("distanceKm", distanceKm.toDouble())
        put("durationMin", durationMin)
        put("durationSec", durationSec)
        put("electricKwh", electricKwh.toDouble())
        put("electricKwhNet", electricKwhNet.toDouble())
        put("fuelLiters", fuelLiters.toDouble())
        put("electricCostBrl", electricCostBrl.toDouble())
        put("fuelCostBrl", fuelCostBrl.toDouble())
        put("savingsVsGasBrl", savingsVsGasBrl.toDouble())
        put("source", source)
        put("evDistanceKm", evDistanceKm.toDouble())
        put("hevDistanceKm", hevDistanceKm.toDouble())
        put("fuelEnergyKwhPerL", fuelEnergyKwhPerL.toDouble())
        put("formulaVersion", formulaVersion)
        startSocPercent?.let { put("startSocPercent", it) }
        endSocPercent?.let { put("endSocPercent", it) }
        startFuelPercent?.let { put("startFuelPercent", it) }
        endFuelPercent?.let { put("endFuelPercent", it) }
        startEvRangeKm?.let { put("startEvRangeKm", it) }
        endEvRangeKm?.let { put("endEvRangeKm", it) }
        startFuelRangeKm?.let { put("startFuelRangeKm", it) }
        endFuelRangeKm?.let { put("endFuelRangeKm", it) }
        startTotalRangeKm?.let { put("startTotalRangeKm", it) }
        endTotalRangeKm?.let { put("endTotalRangeKm", it) }
        avgFuelKmPerL?.let { put("avgFuelKmPerL", it.toDouble()) }
        avgElecKwhPer100Km?.let { put("avgElecKwhPer100Km", it.toDouble()) }
        combinedKmPerLEquiv?.let { put("combinedKmPerLEquiv", it.toDouble()) }
        avgSpeedKmh?.let { put("avgSpeedKmh", it.toDouble()) }
        driveMode?.let { put("driveMode", it) }
        evHevMode?.let { put("evHevMode", it) }
    }

    companion object {
        const val SOURCE_AUTO_GEAR = "AUTO_GEAR"
        const val SOURCE_MANUAL = "MANUAL"

        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null

        private fun JSONObject.optFloatOrNull(key: String): Float? =
            if (has(key) && !isNull(key)) optDouble(key).toFloat() else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

        fun fromJson(obj: JSONObject): TripRecord {
            val ts = obj.optLong("timestampMs", System.currentTimeMillis())
            val durMin = obj.optInt("durationMin", 0)
            val elecKwh = obj.optDouble("electricKwh", 0.0).toFloat()
            return TripRecord(
                id = obj.optString("id", UUID.randomUUID().toString()),
                timestampMs = ts,
                startedAtMs = obj.optLong("startedAtMs", ts),
                endedAtMs = obj.optLong("endedAtMs", ts),
                distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
                durationMin = durMin,
                durationSec = obj.optInt("durationSec", durMin * 60),
                electricKwh = elecKwh,
                fuelLiters = obj.optDouble("fuelLiters", 0.0).toFloat(),
                electricCostBrl = obj.optDouble("electricCostBrl", 0.0).toFloat(),
                fuelCostBrl = obj.optDouble("fuelCostBrl", 0.0).toFloat(),
                savingsVsGasBrl = obj.optDouble("savingsVsGasBrl", 0.0).toFloat(),
                source = obj.optString("source", SOURCE_MANUAL),
                startSocPercent = obj.optIntOrNull("startSocPercent"),
                endSocPercent = obj.optIntOrNull("endSocPercent"),
                startFuelPercent = obj.optIntOrNull("startFuelPercent"),
                endFuelPercent = obj.optIntOrNull("endFuelPercent"),
                startEvRangeKm = obj.optIntOrNull("startEvRangeKm"),
                endEvRangeKm = obj.optIntOrNull("endEvRangeKm"),
                startFuelRangeKm = obj.optIntOrNull("startFuelRangeKm"),
                endFuelRangeKm = obj.optIntOrNull("endFuelRangeKm"),
                startTotalRangeKm = obj.optIntOrNull("startTotalRangeKm"),
                endTotalRangeKm = obj.optIntOrNull("endTotalRangeKm"),
                avgFuelKmPerL = obj.optFloatOrNull("avgFuelKmPerL"),
                avgElecKwhPer100Km = obj.optFloatOrNull("avgElecKwhPer100Km"),
                combinedKmPerLEquiv = obj.optFloatOrNull("combinedKmPerLEquiv"),
                avgSpeedKmh = obj.optFloatOrNull("avgSpeedKmh"),
                driveMode = obj.optStringOrNull("driveMode"),
                evHevMode = obj.optStringOrNull("evHevMode"),
                electricKwhNet = obj.optFloatOrNull("electricKwhNet") ?: elecKwh,
                evDistanceKm = obj.optDouble("evDistanceKm", 0.0).toFloat(),
                hevDistanceKm = obj.optDouble("hevDistanceKm", 0.0).toFloat(),
                fuelEnergyKwhPerL = obj.optDouble(
                    "fuelEnergyKwhPerL",
                    VehicleSnapshot.FUEL_ENERGY_E30_KWH_PER_L.toDouble()
                ).toFloat(),
                formulaVersion = obj.optInt("formulaVersion", 1)
            )
        }
    }
}

data class ActiveTripSession(
    val id: String = UUID.randomUUID().toString(),
    val startedAtMs: Long,
    val lastSampleAtMs: Long,
    val startSocPercent: Int?,
    val startSocExactPercent: Float?,
    val lastSocPercent: Int?,
    val lastSocExactPercent: Float?,
    val startFuelPercent: Int?,
    val lastFuelPercent: Int?,
    val startEvRangeKm: Int?,
    val lastEvRangeKm: Int?,
    val startFuelRangeKm: Int?,
    val lastFuelRangeKm: Int?,
    val startTotalRangeKm: Int?,
    val lastTotalRangeKm: Int?,
    val startRemainingBatteryKwh: Float?,
    val lastRemainingBatteryKwh: Float?,
    val startOdometerKm: Float?,
    val lastOdometerKm: Float?,
    val accumulatedDistanceKm: Float = 0f,
    val accumulatedFuelLiters: Float = 0f,
    val accumulatedElectricKwh: Float = 0f,
    val speedSumKmh: Float = 0f,
    val speedSamples: Int = 0,
    val fuelRateSumL100: Float = 0f,
    val fuelRateSamples: Int = 0,
    val elecRateSumKwh100: Float = 0f,
    val elecRateSamples: Int = 0,
    val driveMode: String? = null,
    val evHevMode: String? = null,
    val acceptedOdometerDistanceKm: Float = 0f,
    val speedDistanceKm: Float = 0f,
    val lastSpeedKmh: Float? = null,
    val maxGapSec: Float = 0f,
    val rejectedOdometerSpikes: Int = 0,
    val evDistanceKm: Float = 0f,
    val hevDistanceKm: Float = 0f,
    val activeMovingSec: Float = 0f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("startedAtMs", startedAtMs)
        put("lastSampleAtMs", lastSampleAtMs)
        startSocPercent?.let { put("startSocPercent", it) }
        startSocExactPercent?.let { put("startSocExactPercent", it.toDouble()) }
        lastSocPercent?.let { put("lastSocPercent", it) }
        lastSocExactPercent?.let { put("lastSocExactPercent", it.toDouble()) }
        startFuelPercent?.let { put("startFuelPercent", it) }
        lastFuelPercent?.let { put("lastFuelPercent", it) }
        startEvRangeKm?.let { put("startEvRangeKm", it) }
        lastEvRangeKm?.let { put("lastEvRangeKm", it) }
        startFuelRangeKm?.let { put("startFuelRangeKm", it) }
        lastFuelRangeKm?.let { put("lastFuelRangeKm", it) }
        startTotalRangeKm?.let { put("startTotalRangeKm", it) }
        lastTotalRangeKm?.let { put("lastTotalRangeKm", it) }
        startRemainingBatteryKwh?.let { put("startRemainingBatteryKwh", it.toDouble()) }
        lastRemainingBatteryKwh?.let { put("lastRemainingBatteryKwh", it.toDouble()) }
        startOdometerKm?.let { put("startOdometerKm", it.toDouble()) }
        lastOdometerKm?.let { put("lastOdometerKm", it.toDouble()) }
        put("accumulatedDistanceKm", accumulatedDistanceKm.toDouble())
        put("accumulatedFuelLiters", accumulatedFuelLiters.toDouble())
        put("accumulatedElectricKwh", accumulatedElectricKwh.toDouble())
        put("speedSumKmh", speedSumKmh.toDouble())
        put("speedSamples", speedSamples)
        put("fuelRateSumL100", fuelRateSumL100.toDouble())
        put("fuelRateSamples", fuelRateSamples)
        put("elecRateSumKwh100", elecRateSumKwh100.toDouble())
        put("elecRateSamples", elecRateSamples)
        driveMode?.let { put("driveMode", it) }
        evHevMode?.let { put("evHevMode", it) }
        put("acceptedOdometerDistanceKm", acceptedOdometerDistanceKm.toDouble())
        put("speedDistanceKm", speedDistanceKm.toDouble())
        lastSpeedKmh?.let { put("lastSpeedKmh", it.toDouble()) }
        put("maxGapSec", maxGapSec.toDouble())
        put("rejectedOdometerSpikes", rejectedOdometerSpikes)
        put("evDistanceKm", evDistanceKm.toDouble())
        put("hevDistanceKm", hevDistanceKm.toDouble())
        put("activeMovingSec", activeMovingSec.toDouble())
    }

    companion object {
        private fun JSONObject.optIntOrNull(key: String): Int? =
            if (has(key) && !isNull(key)) optInt(key) else null

        private fun JSONObject.optFloatOrNull(key: String): Float? =
            if (has(key) && !isNull(key)) optDouble(key).toFloat() else null

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotBlank() } else null

        fun fromJson(obj: JSONObject): ActiveTripSession = ActiveTripSession(
            id = obj.optString("id", UUID.randomUUID().toString()),
            startedAtMs = obj.optLong("startedAtMs", System.currentTimeMillis()),
            lastSampleAtMs = obj.optLong("lastSampleAtMs", System.currentTimeMillis()),
            startSocPercent = obj.optIntOrNull("startSocPercent"),
            startSocExactPercent = obj.optFloatOrNull("startSocExactPercent"),
            lastSocPercent = obj.optIntOrNull("lastSocPercent"),
            lastSocExactPercent = obj.optFloatOrNull("lastSocExactPercent"),
            startFuelPercent = obj.optIntOrNull("startFuelPercent"),
            lastFuelPercent = obj.optIntOrNull("lastFuelPercent"),
            startEvRangeKm = obj.optIntOrNull("startEvRangeKm"),
            lastEvRangeKm = obj.optIntOrNull("lastEvRangeKm"),
            startFuelRangeKm = obj.optIntOrNull("startFuelRangeKm"),
            lastFuelRangeKm = obj.optIntOrNull("lastFuelRangeKm"),
            startTotalRangeKm = obj.optIntOrNull("startTotalRangeKm"),
            lastTotalRangeKm = obj.optIntOrNull("lastTotalRangeKm"),
            startRemainingBatteryKwh = obj.optFloatOrNull("startRemainingBatteryKwh"),
            lastRemainingBatteryKwh = obj.optFloatOrNull("lastRemainingBatteryKwh"),
            startOdometerKm = obj.optFloatOrNull("startOdometerKm"),
            lastOdometerKm = obj.optFloatOrNull("lastOdometerKm"),
            accumulatedDistanceKm = obj.optDouble("accumulatedDistanceKm", 0.0).toFloat(),
            accumulatedFuelLiters = obj.optDouble("accumulatedFuelLiters", 0.0).toFloat(),
            accumulatedElectricKwh = obj.optDouble("accumulatedElectricKwh", 0.0).toFloat(),
            speedSumKmh = obj.optDouble("speedSumKmh", 0.0).toFloat(),
            speedSamples = obj.optInt("speedSamples", 0),
            fuelRateSumL100 = obj.optDouble("fuelRateSumL100", 0.0).toFloat(),
            fuelRateSamples = obj.optInt("fuelRateSamples", 0),
            elecRateSumKwh100 = obj.optDouble("elecRateSumKwh100", 0.0).toFloat(),
            elecRateSamples = obj.optInt("elecRateSamples", 0),
            driveMode = obj.optStringOrNull("driveMode"),
            evHevMode = obj.optStringOrNull("evHevMode"),
            acceptedOdometerDistanceKm = obj.optDouble("acceptedOdometerDistanceKm", 0.0).toFloat(),
            speedDistanceKm = obj.optDouble("speedDistanceKm", 0.0).toFloat(),
            lastSpeedKmh = obj.optFloatOrNull("lastSpeedKmh"),
            maxGapSec = obj.optDouble("maxGapSec", 0.0).toFloat(),
            rejectedOdometerSpikes = obj.optInt("rejectedOdometerSpikes", 0),
            evDistanceKm = obj.optDouble("evDistanceKm", 0.0).toFloat(),
            hevDistanceKm = obj.optDouble("hevDistanceKm", 0.0).toFloat(),
            activeMovingSec = obj.optDouble("activeMovingSec", 0.0).toFloat()
        )
    }
}

data class ChargeSession(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val type: String = "AC", // Song Plus DM-i 2024 Brasil: somente recarga AC (até 6,6 kW)
    val startSoc: Int,
    val endSoc: Int,
    val kwhAdded: Float,
    val costBrl: Float,
    val durationSec: Int = 0,
    val avgPowerKw: Float? = null,
    val gridKwh: Float = kwhAdded,
    val batteryKwh: Float = kwhAdded,
    val obcEfficiency: Float = 1.0f,
    val energySource: String = SOURCE_BMS_PACK,
    val estimatedSohPercent: Float? = null,
    val sohConfidence: String? = null,
    val autoDetected: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("type", "AC")
        put("startSoc", startSoc)
        put("endSoc", endSoc)
        put("kwhAdded", kwhAdded.toDouble())
        put("costBrl", costBrl.toDouble())
        put("durationSec", durationSec)
        avgPowerKw?.let { put("avgPowerKw", it.toDouble()) }
        put("gridKwh", gridKwh.toDouble())
        put("batteryKwh", batteryKwh.toDouble())
        put("obcEfficiency", obcEfficiency.toDouble())
        put("energySource", energySource)
        estimatedSohPercent?.let { put("estimatedSohPercent", it.toDouble()) }
        sohConfidence?.let { put("sohConfidence", it) }
        put("autoDetected", autoDetected)
    }

    companion object {
        const val SOURCE_BMS_PACK = "BMS_PACK"
        const val SOURCE_WALL_METER = "MEDIDOR_TOMADA"
        const val CONFIDENCE_HIGH = "ALTA"
        const val CONFIDENCE_LOW = "BAIXA"

        fun fromJson(obj: JSONObject): ChargeSession {
            val kwh = obj.optDouble("kwhAdded", 0.0).toFloat()
            return ChargeSession(
                id = obj.optString("id", UUID.randomUUID().toString()),
                timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
                type = "AC",
                startSoc = obj.optInt("startSoc", 0),
                endSoc = obj.optInt("endSoc", 100),
                kwhAdded = kwh,
                costBrl = obj.optDouble("costBrl", 0.0).toFloat(),
                durationSec = obj.optInt("durationSec", 0),
                avgPowerKw = if (obj.has("avgPowerKw") && !obj.isNull("avgPowerKw")) obj.optDouble("avgPowerKw").toFloat() else null,
                gridKwh = obj.optDouble("gridKwh", kwh.toDouble()).toFloat(),
                batteryKwh = obj.optDouble("batteryKwh", kwh.toDouble()).toFloat(),
                obcEfficiency = obj.optDouble("obcEfficiency", 1.0).toFloat(),
                energySource = obj.optString("energySource", SOURCE_BMS_PACK),
                estimatedSohPercent = if (obj.has("estimatedSohPercent") && !obj.isNull("estimatedSohPercent")) {
                    obj.optDouble("estimatedSohPercent").toFloat()
                } else null,
                sohConfidence = if (obj.has("sohConfidence") && !obj.isNull("sohConfidence")) {
                    obj.optString("sohConfidence").takeIf { it.isNotBlank() }
                } else null,
                autoDetected = obj.optBoolean("autoDetected", false)
            )
        }
    }
}

data class SohLogEntry(
    val id: String = UUID.randomUUID().toString(),
    val chargeId: String,
    val timestampMs: Long,
    val sohPercent: Float,
    val confidence: String,
    val energySource: String,
    val startSoc: Int,
    val endSoc: Int,
    val batteryKwh: Float,
    val accepted: Boolean,
    val reason: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("chargeId", chargeId)
        put("timestampMs", timestampMs)
        put("sohPercent", sohPercent.toDouble())
        put("confidence", confidence)
        put("energySource", energySource)
        put("startSoc", startSoc)
        put("endSoc", endSoc)
        put("batteryKwh", batteryKwh.toDouble())
        put("accepted", accepted)
        if (reason.isNotBlank()) put("reason", reason)
    }

    companion object {
        fun fromJson(obj: JSONObject): SohLogEntry = SohLogEntry(
            id = obj.optString("id", UUID.randomUUID().toString()),
            chargeId = obj.optString("chargeId", ""),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            sohPercent = obj.optDouble("sohPercent", 0.0).toFloat(),
            confidence = obj.optString("confidence", ChargeSession.CONFIDENCE_LOW),
            energySource = obj.optString("energySource", ChargeSession.SOURCE_BMS_PACK),
            startSoc = obj.optInt("startSoc", 0),
            endSoc = obj.optInt("endSoc", 100),
            batteryKwh = obj.optDouble("batteryKwh", 0.0).toFloat(),
            accepted = obj.optBoolean("accepted", true),
            reason = obj.optString("reason", "")
        )
    }
}

data class TripTotals(
    val tripCount: Int,
    val chargeCount: Int,
    val totalDistanceKm: Float,
    val totalElectricKwh: Float,
    val totalFuelLiters: Float = 0f,
    val totalSavingsBrl: Float,
    val totalChargeCostBrl: Float,
    val lastSohPercent: Float?,
    val totalDurationMin: Int = 0,
    val totalFuelCostBrl: Float = 0f,
    val totalElectricCostBrl: Float = 0f,
    val totalTripCostBrl: Float = 0f,
    val totalChargeKwh: Float = 0f,
    val autoTripCount: Int = 0,
    val totalDurationSec: Int = totalDurationMin * 60,
    val totalEvDistanceKm: Float = 0f,
    val totalHevDistanceKm: Float = 0f,
    val totalElectricKwhNet: Float = totalElectricKwh,
    val totalGridChargeKwh: Float = totalChargeKwh,
    val sohConfidence: String? = null,
    val sohSampleCount: Int = 0
) {
    val overallKmPerL: Float?
        get() = if (totalDistanceKm >= 0.5f && totalFuelLiters >= 0.05f) {
            (totalDistanceKm / totalFuelLiters).coerceAtMost(99.9f)
        } else null

    val overallHevKmPerL: Float?
        get() = if (totalHevDistanceKm >= 0.5f && totalFuelLiters >= 0.05f) {
            (totalHevDistanceKm / totalFuelLiters).coerceAtMost(99.9f)
        } else overallKmPerL

    val overallKwhPer100Km: Float?
        get() = if (totalDistanceKm >= 0.5f && totalElectricKwh >= 0.05f) {
            (totalElectricKwh / totalDistanceKm) * 100f
        } else null

    val overallCombinedKmPerLEquiv: Float?
        get() {
            val equiv = totalFuelLiters + (totalElectricKwhNet / VehicleSnapshot.FUEL_ENERGY_E30_KWH_PER_L)
            return if (totalDistanceKm >= 0.5f && equiv >= 0.05f) {
                (totalDistanceKm / equiv).coerceAtMost(199.9f)
            } else null
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("tripCount", tripCount)
        put("autoTripCount", autoTripCount)
        put("chargeCount", chargeCount)
        put("totalDistanceKm", totalDistanceKm.toDouble())
        put("totalEvDistanceKm", totalEvDistanceKm.toDouble())
        put("totalHevDistanceKm", totalHevDistanceKm.toDouble())
        put("totalDurationMin", totalDurationMin)
        put("totalDurationSec", totalDurationSec)
        put("totalElectricKwh", totalElectricKwh.toDouble())
        put("totalElectricKwhNet", totalElectricKwhNet.toDouble())
        put("totalFuelLiters", totalFuelLiters.toDouble())
        put("totalElectricCostBrl", totalElectricCostBrl.toDouble())
        put("totalFuelCostBrl", totalFuelCostBrl.toDouble())
        put("totalTripCostBrl", totalTripCostBrl.toDouble())
        put("totalSavingsBrl", totalSavingsBrl.toDouble())
        put("totalChargeKwh", totalChargeKwh.toDouble())
        put("totalGridChargeKwh", totalGridChargeKwh.toDouble())
        put("totalChargeCostBrl", totalChargeCostBrl.toDouble())
        overallKmPerL?.let { put("overallKmPerL", it.toDouble()) }
        overallHevKmPerL?.let { put("overallHevKmPerL", it.toDouble()) }
        overallKwhPer100Km?.let { put("overallKwhPer100Km", it.toDouble()) }
        overallCombinedKmPerLEquiv?.let { put("overallCombinedKmPerLEquiv", it.toDouble()) }
        lastSohPercent?.let { put("lastSohPercent", it.toDouble()) }
        sohConfidence?.let { put("sohConfidence", it) }
        put("sohSampleCount", sohSampleCount)
    }
}

class TripAndBatteryRepository(context: Context, private val prefs: AppPrefs) {

    companion object {
        const val FUEL_ENERGY_E30_KWH_PER_L = VehicleSnapshot.FUEL_ENERGY_E30_KWH_PER_L
        const val FUEL_ENERGY_E32_KWH_PER_L = VehicleSnapshot.FUEL_ENERGY_E32_KWH_PER_L
        const val DEFAULT_OBC_EFFICIENCY_HIGH_AC = 0.90f // 3.3–6.6 kW AC
        const val DEFAULT_OBC_EFFICIENCY_PORTABLE = 0.85f // <= 2.2 kW portable AC
        const val DEFAULT_LFP_USABLE_RATIO = VehicleSnapshot.DEFAULT_LFP_USABLE_RATIO
        private const val SOH_OUTLIER_TOLERANCE_PCT = 6.0f
        private const val SOH_ROLLING_WINDOW = 5
    }

    private val sp = context.getSharedPreferences("song_plus_trips_battery", Context.MODE_PRIVATE)
    private val keyTrips = "trips_json"
    private val keyCharges = "charges_json"
    private val keyLastSoh = "last_soh_percent"
    private val keyLastSohConf = "last_soh_confidence"
    private val keyActiveTrip = "active_trip_json"
    private val keyMigratedFiles = "trips_files_v1"
    private val keyFuelEnergyKwhPerL = "fuel_energy_kwh_per_l"
    private val keyLfpUsableRatio = "lfp_usable_ratio"

    private val storageDir = File(context.filesDir, "trips").apply { if (!exists()) mkdirs() }
    private val tripsFile get() = File(storageDir, "trips.json")
    private val chargesFile get() = File(storageDir, "charges.json")
    private val sohLogFile get() = File(storageDir, "soh_log.json")
    private val activeTripFile get() = File(storageDir, "active_trip.json")
    private val activeChargeFile get() = File(storageDir, "active_charge.json")

    @Volatile
    private var cachedTotals: TripTotals? = null
    private var cachedTrips: MutableList<TripRecord>? = null
    private var cachedCharges: MutableList<ChargeSession>? = null
    private var cachedSohLog: MutableList<SohLogEntry>? = null

    /** Energy density of gasoline blend in Brazil (default E30 = 8.08 kWh/L; preset E32 = 7.95). */
    var fuelEnergyKwhPerL: Float
        get() = sp.getFloat(keyFuelEnergyKwhPerL, FUEL_ENERGY_E30_KWH_PER_L).coerceIn(5.0f, 11.0f)
        set(value) {
            sp.edit().putFloat(keyFuelEnergyKwhPerL, value.coerceIn(5.0f, 11.0f)).apply()
            invalidateTotalsCache()
        }

    /** Usable LFP fraction of the 18.3 kWh Blade battery (reserve buffer excluded). */
    var lfpUsableRatio: Float
        get() = sp.getFloat(keyLfpUsableRatio, DEFAULT_LFP_USABLE_RATIO).coerceIn(0.70f, 1.0f)
        set(value) {
            sp.edit().putFloat(keyLfpUsableRatio, value.coerceIn(0.70f, 1.0f)).apply()
        }

    fun setFuelPreset(preset: String) {
        fuelEnergyKwhPerL = when (preset.uppercase(Locale.US)) {
            "E32" -> FUEL_ENERGY_E32_KWH_PER_L
            else -> FUEL_ENERGY_E30_KWH_PER_L
        }
    }

    private fun invalidateTotalsCache() {
        cachedTotals = null
    }

    private fun ensureMigratedFromPrefs() {
        if (sp.getBoolean(keyMigratedFiles, false)) return
        val legacyTrips = sp.getString(keyTrips, null)
        val legacyCharges = sp.getString(keyCharges, null)
        val legacyActive = sp.getString(keyActiveTrip, null)
        if (legacyTrips != null || legacyCharges != null || legacyActive != null) {
            if (legacyTrips != null) tripsFile.writeTextAtomic(legacyTrips)
            if (legacyCharges != null) chargesFile.writeTextAtomic(legacyCharges)
            if (legacyActive != null) activeTripFile.writeTextAtomic(legacyActive)
            sp.edit()
                .putBoolean(keyMigratedFiles, true)
                .remove(keyTrips)
                .remove(keyCharges)
                .remove(keyActiveTrip)
                .apply()
        } else {
            // Clear stale disk files only when SP was freshly cleared (e.g. unit test @Before)
            cachedTrips = null
            cachedCharges = null
            cachedSohLog = null
            sp.edit().putBoolean(keyMigratedFiles, true).apply()
            if (tripsFile.exists()) tripsFile.delete()
            if (chargesFile.exists()) chargesFile.delete()
            if (sohLogFile.exists()) sohLogFile.delete()
            if (activeTripFile.exists()) activeTripFile.delete()
            if (activeChargeFile.exists()) activeChargeFile.delete()
        }
    }

    @Synchronized
    fun loadTrips(): MutableList<TripRecord> {
        ensureMigratedFromPrefs()
        cachedTrips?.let { return it.toMutableList() }
        val loaded = if (!tripsFile.exists()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(tripsFile.readText(Charsets.UTF_8))
                MutableList(arr.length()) { TripRecord.fromJson(arr.getJSONObject(it)) }
            }.getOrElse { mutableListOf() }
        }
        cachedTrips = loaded.toMutableList()
        return loaded
    }

    @Synchronized
    fun loadCharges(): MutableList<ChargeSession> {
        ensureMigratedFromPrefs()
        cachedCharges?.let { return it.toMutableList() }
        val loaded = if (!chargesFile.exists()) {
            mutableListOf()
        } else {
            runCatching {
                val arr = JSONArray(chargesFile.readText(Charsets.UTF_8))
                MutableList(arr.length()) { ChargeSession.fromJson(arr.getJSONObject(it)) }
            }.getOrElse { mutableListOf() }
        }
        cachedCharges = loaded.toMutableList()
        return loaded
    }

    @Synchronized
    fun getSohHistory(): List<SohLogEntry> {
        ensureMigratedFromPrefs()
        cachedSohLog?.let { return it.toList() }
        val loaded = if (!sohLogFile.exists()) {
            emptyList()
        } else {
            runCatching {
                val arr = JSONArray(sohLogFile.readText(Charsets.UTF_8))
                List(arr.length()) { SohLogEntry.fromJson(arr.getJSONObject(it)) }
            }.getOrElse { emptyList() }
        }
        cachedSohLog = loaded.toMutableList()
        return loaded
    }

    @Synchronized
    fun saveTripRecord(record: TripRecord): TripRecord {
        val all = loadTrips()
        all.removeAll { it.id == record.id }
        all.add(0, record)
        persistTrips(all)
        invalidateTotalsCache()
        return record
    }

    @Synchronized
    fun saveChargeSession(session: ChargeSession): ChargeSession {
        val normalized = session.copy(type = "AC")
        val all = loadCharges()
        all.removeAll { it.id == normalized.id }
        all.add(0, normalized)
        persistCharges(all)
        recalculateSohFromCharges(all)
        invalidateTotalsCache()
        return normalized
    }

    @Synchronized
    fun deleteTrip(id: String): Boolean {
        val all = loadTrips()
        val removed = all.removeAll { it.id == id }
        if (removed) {
            persistTrips(all)
            invalidateTotalsCache()
        }
        return removed
    }

    @Synchronized
    fun deleteCharge(id: String): Boolean {
        val all = loadCharges()
        val removed = all.removeAll { it.id == id }
        if (removed) {
            persistCharges(all)
            recalculateSohFromCharges(all)
            invalidateTotalsCache()
        }
        return removed
    }

    @Synchronized
    fun saveActiveTrip(session: ActiveTripSession) {
        ensureMigratedFromPrefs()
        activeTripFile.writeTextAtomic(session.toJson().toString())
    }

    @Synchronized
    fun loadActiveTrip(): ActiveTripSession? {
        ensureMigratedFromPrefs()
        if (!activeTripFile.exists()) return null
        return runCatching { ActiveTripSession.fromJson(JSONObject(activeTripFile.readText(Charsets.UTF_8))) }.getOrNull()
    }

    @Synchronized
    fun clearActiveTrip() {
        ensureMigratedFromPrefs()
        if (activeTripFile.exists()) activeTripFile.delete()
    }

    @Synchronized
    fun saveActiveChargeJson(json: String) {
        ensureMigratedFromPrefs()
        activeChargeFile.writeTextAtomic(json)
    }

    @Synchronized
    fun loadActiveChargeJson(): String? {
        ensureMigratedFromPrefs()
        return if (activeChargeFile.exists()) runCatching { activeChargeFile.readText(Charsets.UTF_8) }.getOrNull() else null
    }

    @Synchronized
    fun clearActiveChargeJson() {
        ensureMigratedFromPrefs()
        if (activeChargeFile.exists()) activeChargeFile.delete()
    }

    fun logTrip(
        distanceKm: Float,
        durationMin: Int,
        electricKwh: Float,
        fuelLiters: Float = 0f,
        source: String = TripRecord.SOURCE_MANUAL,
        startedAtMs: Long = System.currentTimeMillis() - (durationMin * 60_000L),
        endedAtMs: Long = System.currentTimeMillis(),
        startSocPercent: Int? = null,
        endSocPercent: Int? = null,
        startFuelPercent: Int? = null,
        endFuelPercent: Int? = null,
        startEvRangeKm: Int? = null,
        endEvRangeKm: Int? = null,
        startFuelRangeKm: Int? = null,
        endFuelRangeKm: Int? = null,
        startTotalRangeKm: Int? = null,
        endTotalRangeKm: Int? = null,
        driveMode: String? = null,
        evHevMode: String? = null,
        electricKwhNet: Float = electricKwh,
        evDistanceKm: Float = if (fuelLiters <= 0.01f) distanceKm else 0f,
        hevDistanceKm: Float = if (fuelLiters > 0.01f) distanceKm else 0f
    ): TripRecord {
        val kwhPerL = fuelEnergyKwhPerL
        val electricCost = electricKwhNet * prefs.acTariffBrl
        val fuelCost = fuelLiters * prefs.gasPriceBrl
        val baselineGasCost = (distanceKm / prefs.gasBaselineKmPerL.coerceAtLeast(1f)) * prefs.gasPriceBrl
        val savings = baselineGasCost - (electricCost + fuelCost)
        val avgKmL = if (distanceKm >= 0.1f && fuelLiters >= 0.01f) {
            (distanceKm / fuelLiters).coerceAtMost(99.9f)
        } else null
        val avgKwh100 = if (distanceKm >= 0.1f && electricKwh >= 0.02f) {
            val denom = if (evDistanceKm >= 0.1f) evDistanceKm else distanceKm
            (electricKwh / denom) * 100f
        } else null
        val equivL = fuelLiters + (electricKwhNet / kwhPerL)
        val combinedKmL = if (distanceKm >= 0.1f && equivL >= 0.01f) {
            (distanceKm / equivL).coerceAtMost(199.9f)
        } else null
        val record = TripRecord(
            timestampMs = endedAtMs,
            startedAtMs = startedAtMs,
            endedAtMs = endedAtMs,
            distanceKm = distanceKm,
            durationMin = durationMin,
            durationSec = durationMin * 60,
            electricKwh = electricKwh,
            fuelLiters = fuelLiters,
            electricCostBrl = electricCost,
            fuelCostBrl = fuelCost,
            savingsVsGasBrl = savings,
            source = source,
            startSocPercent = startSocPercent,
            endSocPercent = endSocPercent,
            startFuelPercent = startFuelPercent,
            endFuelPercent = endFuelPercent,
            startEvRangeKm = startEvRangeKm,
            endEvRangeKm = endEvRangeKm,
            startFuelRangeKm = startFuelRangeKm,
            endFuelRangeKm = endFuelRangeKm,
            startTotalRangeKm = startTotalRangeKm,
            endTotalRangeKm = endTotalRangeKm,
            avgFuelKmPerL = avgKmL,
            avgElecKwhPer100Km = avgKwh100,
            combinedKmPerLEquiv = combinedKmL,
            driveMode = driveMode,
            evHevMode = evHevMode,
            electricKwhNet = electricKwhNet,
            evDistanceKm = evDistanceKm,
            hevDistanceKm = hevDistanceKm,
            fuelEnergyKwhPerL = kwhPerL,
            formulaVersion = 2
        )
        return saveTripRecord(record)
    }

    /**
     * Logs an AC-only charging session (Song Plus DM-i 2024 Brasil: max 6.6 kW AC).
     * When [energySource] is [ChargeSession.SOURCE_WALL_METER], [kwhAdded] is treated as grid kWh
     * and multiplied by [obcEfficiency] (default 0.90) to estimate net battery kWh before SOH calculation.
     */
    fun logCharge(
        type: String = "AC",
        startSoc: Int,
        endSoc: Int,
        kwhAdded: Float,
        energySource: String = ChargeSession.SOURCE_BMS_PACK,
        obcEfficiency: Float = DEFAULT_OBC_EFFICIENCY_HIGH_AC,
        durationSec: Int = 0,
        avgPowerKw: Float? = null,
        autoDetected: Boolean = false
    ): ChargeSession {
        val safeStart = startSoc.coerceIn(0, 100)
        val safeEnd = endSoc.coerceIn(0, 100)
        val safeInput = kwhAdded.coerceAtLeast(0f)
        val eta = obcEfficiency.coerceIn(0.75f, 1.0f)
        val isWallMeter = energySource == ChargeSession.SOURCE_WALL_METER
        val gridKwh = if (isWallMeter) safeInput else (safeInput / eta)
        val batteryKwh = if (isWallMeter) (safeInput * eta) else safeInput
        val billedKwh = if (isWallMeter) gridKwh else safeInput
        val cost = billedKwh * prefs.acTariffBrl
        val deltaSoc = safeEnd - safeStart
        val sohEst = estimateSohPercent(safeStart, safeEnd, batteryKwh, prefs.batteryNominalKwh, ChargeSession.SOURCE_BMS_PACK, eta)
        val sohConf = classifySohConfidence(deltaSoc, safeEnd)

        val session = ChargeSession(
            type = "AC",
            startSoc = safeStart,
            endSoc = safeEnd,
            kwhAdded = safeInput,
            costBrl = cost,
            durationSec = durationSec,
            avgPowerKw = avgPowerKw,
            gridKwh = gridKwh,
            batteryKwh = batteryKwh,
            obcEfficiency = eta,
            energySource = energySource,
            estimatedSohPercent = sohEst,
            sohConfidence = sohConf,
            autoDetected = autoDetected
        )
        return saveChargeSession(session)
    }

    fun classifySohConfidence(deltaSoc: Int, endSoc: Int): String? = when {
        deltaSoc >= 60 && endSoc >= 99 -> ChargeSession.CONFIDENCE_HIGH // LFP top-balanced CV taper
        deltaSoc >= 50 -> ChargeSession.CONFIDENCE_LOW // Flat LFP plateau risk
        else -> null
    }

    /**
     * Estimates battery State of Health (SOH %) from an AC charge session where ΔSoC >= 50%.
     * Defaults to 2024 Song Plus DM-i nominal capacity (18.3 kWh Blade LFP battery).
     * When [energySource] is [ChargeSession.SOURCE_WALL_METER], applies [obcEfficiency] to discount
     * AC OBC conversion losses (~8–12%) before dividing by ΔSoC.
     */
    fun estimateSohPercent(
        startSoc: Int,
        endSoc: Int,
        kwhAdded: Float,
        nominalKwh: Float = prefs.batteryNominalKwh,
        energySource: String = ChargeSession.SOURCE_BMS_PACK,
        obcEfficiency: Float = DEFAULT_OBC_EFFICIENCY_HIGH_AC
    ): Float? {
        val deltaSoc = endSoc - startSoc
        if (deltaSoc < 50 || kwhAdded <= 0f || nominalKwh <= 0f) return null
        val effectiveBatteryKwh = if (energySource == ChargeSession.SOURCE_WALL_METER) {
            kwhAdded * obcEfficiency.coerceIn(0.75f, 1.0f)
        } else {
            kwhAdded
        }
        val estimatedFullKwh = effectiveBatteryKwh / (deltaSoc / 100f)
        val soh = (estimatedFullKwh / nominalKwh) * 100f
        return soh.coerceIn(50f, 105f)
    }

    @Synchronized
    fun getLastSohPercent(): Float? {
        return if (sp.contains(keyLastSoh)) sp.getFloat(keyLastSoh, 100f) else null
    }

    @Synchronized
    fun getLastSohConfidence(): String? = sp.getString(keyLastSohConf, null)

    @Synchronized
    private fun recalculateSohFromCharges(charges: List<ChargeSession>) {
        val nominalKwh = prefs.batteryNominalKwh
        val rawCandidates = charges.sortedBy { it.timestampMs }.mapNotNull { c ->
            val delta = c.endSoc - c.startSoc
            val conf = classifySohConfidence(delta, c.endSoc) ?: return@mapNotNull null
            val soh = estimateSohPercent(
                startSoc = c.startSoc,
                endSoc = c.endSoc,
                kwhAdded = c.batteryKwh.takeIf { it > 0f } ?: c.kwhAdded,
                nominalKwh = nominalKwh,
                energySource = ChargeSession.SOURCE_BMS_PACK,
                obcEfficiency = c.obcEfficiency
            ) ?: return@mapNotNull null
            Triple(c, conf, soh)
        }

        if (rawCandidates.isEmpty()) {
            cachedSohLog = mutableListOf()
            sohLogFile.writeTextAtomic("[]")
            sp.edit().remove(keyLastSoh).remove(keyLastSohConf).apply()
            return
        }

        // Prefer ALTA (top-balanced 100% LFP) sessions when computing baseline median
        val highConf = rawCandidates.filter { it.second == ChargeSession.CONFIDENCE_HIGH }
        val pool = if (highConf.isNotEmpty()) highConf else rawCandidates
        val poolMedian = median(pool.map { it.third })

        val logEntries = mutableListOf<SohLogEntry>()
        val acceptedValues = mutableListOf<Triple<Long, String, Float>>()

        for ((c, conf, soh) in rawCandidates) {
            val isOutlier = pool.size >= 3 && abs(soh - poolMedian) > SOH_OUTLIER_TOLERANCE_PCT
            val reason = when {
                isOutlier -> "Outlier (>±${SOH_OUTLIER_TOLERANCE_PCT.toInt()}% da mediana ${"%.1f".format(poolMedian)}%)"
                conf == ChargeSession.CONFIDENCE_HIGH -> "Carga ≥60% até 100% (top-balance LFP)"
                else -> "Carga parcial ≥50% (curva LFP plana)"
            }
            val accepted = !isOutlier && (highConf.isEmpty() || conf == ChargeSession.CONFIDENCE_HIGH)
            logEntries.add(
                SohLogEntry(
                    chargeId = c.id,
                    timestampMs = c.timestampMs,
                    sohPercent = soh,
                    confidence = conf,
                    energySource = c.energySource,
                    startSoc = c.startSoc,
                    endSoc = c.endSoc,
                    batteryKwh = c.batteryKwh.takeIf { it > 0f } ?: c.kwhAdded,
                    accepted = accepted,
                    reason = reason
                )
            )
            if (accepted) acceptedValues.add(Triple(c.timestampMs, conf, soh))
        }

        val finalPool = acceptedValues.ifEmpty { rawCandidates.map { Triple(it.first.timestampMs, it.second, it.third) } }
        val window = finalPool.sortedBy { it.first }.takeLast(SOH_ROLLING_WINDOW)
        val filteredSoh = median(window.map { it.third })
        val overallConf = if (window.any { it.second == ChargeSession.CONFIDENCE_HIGH }) {
            ChargeSession.CONFIDENCE_HIGH
        } else {
            ChargeSession.CONFIDENCE_LOW
        }

        val arr = JSONArray()
        logEntries.sortedByDescending { it.timestampMs }.forEach { arr.put(it.toJson()) }
        cachedSohLog = logEntries.sortedByDescending { it.timestampMs }.toMutableList()
        sohLogFile.writeTextAtomic(arr.toString())

        sp.edit()
            .putFloat(keyLastSoh, filteredSoh)
            .putString(keyLastSohConf, overallConf)
            .apply()
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2f else sorted[mid]
    }

    @Synchronized
    fun getTotals(): TripTotals {
        cachedTotals?.let { return it }
        val trips = loadTrips()
        val charges = loadCharges()
        val totalElecCost = trips.sumOf { it.electricCostBrl.toDouble() }.toFloat()
        val totalFuelCost = trips.sumOf { it.fuelCostBrl.toDouble() }.toFloat()
        val totalDurSec = trips.sumOf { it.durationSec.toLong() }.toInt()
        val sohCount = getSohHistory().count { it.accepted }
        return TripTotals(
            tripCount = trips.size,
            chargeCount = charges.size,
            totalDistanceKm = trips.sumOf { it.distanceKm.toDouble() }.toFloat(),
            totalElectricKwh = trips.sumOf { it.electricKwh.toDouble() }.toFloat(),
            totalFuelLiters = trips.sumOf { it.fuelLiters.toDouble() }.toFloat(),
            totalSavingsBrl = trips.sumOf { it.savingsVsGasBrl.toDouble() }.toFloat(),
            totalChargeCostBrl = charges.sumOf { it.costBrl.toDouble() }.toFloat(),
            lastSohPercent = getLastSohPercent(),
            totalDurationMin = (totalDurSec + 30) / 60,
            totalFuelCostBrl = totalFuelCost,
            totalElectricCostBrl = totalElecCost,
            totalTripCostBrl = totalElecCost + totalFuelCost,
            totalChargeKwh = charges.sumOf { it.kwhAdded.toDouble() }.toFloat(),
            autoTripCount = trips.count { it.isAutoGear },
            totalDurationSec = totalDurSec,
            totalEvDistanceKm = trips.sumOf { it.evDistanceKm.toDouble() }.toFloat(),
            totalHevDistanceKm = trips.sumOf { it.hevDistanceKm.toDouble() }.toFloat(),
            totalElectricKwhNet = trips.sumOf { it.electricKwhNet.toDouble() }.toFloat(),
            totalGridChargeKwh = charges.sumOf { it.gridKwh.toDouble() }.toFloat(),
            sohConfidence = getLastSohConfidence(),
            sohSampleCount = sohCount
        ).also { cachedTotals = it }
    }

    fun exportJson(): String {
        val tripsArr = JSONArray().apply { loadTrips().forEach { put(it.toJson()) } }
        val chargesArr = JSONArray().apply { loadCharges().forEach { put(it.toJson()) } }
        val sohArr = JSONArray().apply { getSohHistory().forEach { put(it.toJson()) } }
        return JSONObject().apply {
            put("trips", tripsArr)
            put("charges", chargesArr)
            put("sohHistory", sohArr)
            if (sp.contains(keyLastSoh)) put("lastSoh", sp.getFloat(keyLastSoh, 100f).toDouble())
        }.toString()
    }

    /**
     * Full structured JSON export of ALL car consumption history (trips, charges, SOH log, totals, tariffs).
     */
    fun exportHistoryJson(): String {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        val tripsArr = JSONArray().apply {
            loadTrips().forEach { t ->
                put(t.toJson().apply {
                    put("startedAtIso", iso.format(Date(t.startedAtMs)))
                    put("endedAtIso", iso.format(Date(t.endedAtMs)))
                    put("totalCostBrl", t.totalCostBrl.toDouble())
                })
            }
        }
        val chargesArr = JSONArray().apply {
            loadCharges().forEach { c ->
                put(c.toJson().apply {
                    put("timestampIso", iso.format(Date(c.timestampMs)))
                })
            }
        }
        val sohArr = JSONArray().apply {
            getSohHistory().forEach { put(it.toJson()) }
        }
        val params = JSONObject().apply {
            put("vehicle", "BYD Song Plus DM-i 2024")
            put("batteryNominalKwh", prefs.batteryNominalKwh.toDouble())
            put("lfpUsableRatio", lfpUsableRatio.toDouble())
            put("fuelTankCapacityLiters", prefs.fuelTankCapacityLiters.toDouble())
            put("fuelEnergyKwhPerL", fuelEnergyKwhPerL.toDouble())
            put("gasPriceBrl", prefs.gasPriceBrl.toDouble())
            put("acTariffBrl", prefs.acTariffBrl.toDouble())
            put("gasBaselineKmPerL", prefs.gasBaselineKmPerL.toDouble())
        }
        return JSONObject().apply {
            put("schemaVersion", 2)
            put("exportedAtMs", System.currentTimeMillis())
            put("exportedAtIso", iso.format(Date()))
            put("parameters", params)
            put("totals", getTotals().toJson())
            put("trips", tripsArr)
            put("charges", chargesArr)
            put("sohHistory", sohArr)
        }.toString(2)
    }

    /**
     * RFC 4180 UTF-8 (with BOM for Excel compatibility) CSV export containing ALL trips and charges.
     */
    fun exportHistoryCsv(): String {
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.appendLine(
            listOf(
                "tipo",
                "id",
                "data_hora_inicio",
                "data_hora_fim",
                "origem",
                "duracao_min",
                "duracao_seg",
                "distancia_km",
                "consumo_km_l",
                "consumo_l_100km",
                "consumo_kwh_100km",
                "consumo_equiv_km_l",
                "velocidade_media_kmh",
                "combustivel_l",
                "energia_kwh",
                "soc_inicio_pct",
                "soc_fim_pct",
                "tanque_inicio_pct",
                "tanque_fim_pct",
                "autonomia_ev_inicio_km",
                "autonomia_ev_fim_km",
                "autonomia_comb_inicio_km",
                "autonomia_comb_fim_km",
                "autonomia_total_inicio_km",
                "autonomia_total_fim_km",
                "modo_conducao",
                "modo_energia",
                "custo_eletrico_brl",
                "custo_combustivel_brl",
                "custo_total_brl",
                "economia_vs_gas_brl",
                "tipo_recarga",
                "soh_estimado_pct",
                "energia_rede_kwh",
                "energia_bateria_kwh",
                "eficiencia_obc",
                "confianca_soh",
                "km_ev",
                "km_hev",
                "energia_eletrica_liquida_kwh"
            ).joinToString(",")
        )

        fun fmt(v: Float?, decimals: Int = 2): String =
            if (v == null || v.isNaN() || v.isInfinite()) "" else String.format(Locale.US, "%.${decimals}f", v)

        fun esc(value: String?): String {
            if (value.isNullOrEmpty()) return ""
            return if (value.contains(',') || value.contains('"') || value.contains('\n')) {
                "\"${value.replace("\"", "\"\"")}\""
            } else {
                value
            }
        }

        val lastSoh = getLastSohPercent()

        loadTrips().forEach { t ->
            val kmL = t.effectiveAvgKmPerL
            val l100 = if (kmL != null && kmL > 0.1f) 100f / kmL else null
            sb.appendLine(
                listOf(
                    "VIAGEM",
                    esc(t.id),
                    iso.format(Date(t.startedAtMs)),
                    iso.format(Date(t.endedAtMs)),
                    esc(t.source),
                    t.durationMin.toString(),
                    t.durationSec.toString(),
                    fmt(t.distanceKm, 2),
                    fmt(kmL, 2),
                    fmt(l100, 2),
                    fmt(t.effectiveAvgElecKwhPer100Km, 2),
                    fmt(t.effectiveCombinedKmPerLEquiv, 2),
                    fmt(t.avgSpeedKmh, 1),
                    fmt(t.fuelLiters, 3),
                    fmt(t.electricKwh, 3),
                    t.startSocPercent?.toString().orEmpty(),
                    t.endSocPercent?.toString().orEmpty(),
                    t.startFuelPercent?.toString().orEmpty(),
                    t.endFuelPercent?.toString().orEmpty(),
                    t.startEvRangeKm?.toString().orEmpty(),
                    t.endEvRangeKm?.toString().orEmpty(),
                    t.startFuelRangeKm?.toString().orEmpty(),
                    t.endFuelRangeKm?.toString().orEmpty(),
                    t.startTotalRangeKm?.toString().orEmpty(),
                    t.endTotalRangeKm?.toString().orEmpty(),
                    esc(t.driveMode),
                    esc(t.evHevMode),
                    fmt(t.electricCostBrl, 2),
                    fmt(t.fuelCostBrl, 2),
                    fmt(t.totalCostBrl, 2),
                    fmt(t.savingsVsGasBrl, 2),
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    fmt(t.evDistanceKm, 2),
                    fmt(t.hevDistanceKm, 2),
                    fmt(t.electricKwhNet, 3)
                ).joinToString(",")
            )
        }

        loadCharges().forEach { c ->
            val estSoh = c.estimatedSohPercent ?: estimateSohPercent(c.startSoc, c.endSoc, c.batteryKwh) ?: lastSoh
            sb.appendLine(
                listOf(
                    "RECARGA",
                    esc(c.id),
                    iso.format(Date(c.timestampMs)),
                    iso.format(Date(c.timestampMs)),
                    if (c.autoDetected) "AUTO_AC" else "MANUAL",
                    if (c.durationSec > 0) (c.durationSec / 60).toString() else "",
                    if (c.durationSec > 0) c.durationSec.toString() else "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    fmt(c.kwhAdded, 2),
                    c.startSoc.toString(),
                    c.endSoc.toString(),
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    "",
                    fmt(c.costBrl, 2),
                    "",
                    fmt(c.costBrl, 2),
                    "",
                    esc(c.type),
                    fmt(estSoh, 1),
                    fmt(c.gridKwh, 2),
                    fmt(c.batteryKwh, 2),
                    fmt(c.obcEfficiency, 2),
                    esc(c.sohConfidence),
                    "",
                    "",
                    ""
                ).joinToString(",")
            )
        }

        return sb.toString()
    }

    @Synchronized
    fun importJson(raw: String) {
        val obj = JSONObject(raw)
        obj.optJSONArray("trips")?.let { arr ->
            val parsed = MutableList(arr.length()) { TripRecord.fromJson(arr.getJSONObject(it)) }
            persistTrips(parsed)
        }
        obj.optJSONArray("charges")?.let { arr ->
            val parsed = MutableList(arr.length()) { ChargeSession.fromJson(arr.getJSONObject(it)) }
            persistCharges(parsed)
            recalculateSohFromCharges(parsed)
        }
        if (obj.has("lastSoh") && loadCharges().isEmpty()) {
            sp.edit().putFloat(keyLastSoh, obj.optDouble("lastSoh").toFloat()).apply()
        }
        invalidateTotalsCache()
    }

    private fun persistTrips(trips: List<TripRecord>) {
        ensureMigratedFromPrefs()
        cachedTrips = trips.toMutableList()
        val arr = JSONArray()
        trips.forEach { arr.put(it.toJson()) }
        tripsFile.writeTextAtomic(arr.toString())
    }

    private fun persistCharges(charges: List<ChargeSession>) {
        ensureMigratedFromPrefs()
        cachedCharges = charges.toMutableList()
        val arr = JSONArray()
        charges.forEach { arr.put(it.toJson()) }
        chargesFile.writeTextAtomic(arr.toString())
    }
}

