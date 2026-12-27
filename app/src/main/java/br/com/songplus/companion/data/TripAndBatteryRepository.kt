package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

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
    val evHevMode: String? = null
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

    val effectiveAvgElecKwhPer100Km: Float?
        get() = avgElecKwhPer100Km ?: if (distanceKm >= 0.1f && electricKwh >= 0.02f) {
            (electricKwh / distanceKm) * 100f
        } else {
            null
        }

    val effectiveCombinedKmPerLEquiv: Float?
        get() = combinedKmPerLEquiv ?: run {
            val equiv = fuelLiters + (electricKwh / 8.9f)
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
        put("fuelLiters", fuelLiters.toDouble())
        put("electricCostBrl", electricCostBrl.toDouble())
        put("fuelCostBrl", fuelCostBrl.toDouble())
        put("savingsVsGasBrl", savingsVsGasBrl.toDouble())
        put("source", source)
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
            return TripRecord(
                id = obj.optString("id", UUID.randomUUID().toString()),
                timestampMs = ts,
                startedAtMs = obj.optLong("startedAtMs", ts),
                endedAtMs = obj.optLong("endedAtMs", ts),
                distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
                durationMin = durMin,
                durationSec = obj.optInt("durationSec", durMin * 60),
                electricKwh = obj.optDouble("electricKwh", 0.0).toFloat(),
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
                evHevMode = obj.optStringOrNull("evHevMode")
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
    val rejectedOdometerSpikes: Int = 0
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
            rejectedOdometerSpikes = obj.optInt("rejectedOdometerSpikes", 0)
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
        fun fromJson(obj: JSONObject): ChargeSession = ChargeSession(
            id = obj.optString("id", UUID.randomUUID().toString()),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            type = obj.optString("type", "AC"),
            startSoc = obj.optInt("startSoc", 0),
            endSoc = obj.optInt("endSoc", 100),
            kwhAdded = obj.optDouble("kwhAdded", 0.0).toFloat(),
            costBrl = obj.optDouble("costBrl", 0.0).toFloat()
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
    val autoTripCount: Int = 0
) {
    val overallKmPerL: Float?
        get() = if (totalDistanceKm >= 0.5f && totalFuelLiters >= 0.05f) {
            (totalDistanceKm / totalFuelLiters).coerceAtMost(99.9f)
        } else null

    val overallKwhPer100Km: Float?
        get() = if (totalDistanceKm >= 0.5f && totalElectricKwh >= 0.05f) {
            (totalElectricKwh / totalDistanceKm) * 100f
        } else null

    val overallCombinedKmPerLEquiv: Float?
        get() {
            val equiv = totalFuelLiters + (totalElectricKwh / 8.9f)
            return if (totalDistanceKm >= 0.5f && equiv >= 0.05f) {
                (totalDistanceKm / equiv).coerceAtMost(199.9f)
            } else null
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("tripCount", tripCount)
        put("autoTripCount", autoTripCount)
        put("chargeCount", chargeCount)
        put("totalDistanceKm", totalDistanceKm.toDouble())
        put("totalDurationMin", totalDurationMin)
        put("totalElectricKwh", totalElectricKwh.toDouble())
        put("totalFuelLiters", totalFuelLiters.toDouble())
        put("totalElectricCostBrl", totalElectricCostBrl.toDouble())
        put("totalFuelCostBrl", totalFuelCostBrl.toDouble())
        put("totalTripCostBrl", totalTripCostBrl.toDouble())
        put("totalSavingsBrl", totalSavingsBrl.toDouble())
        put("totalChargeKwh", totalChargeKwh.toDouble())
        put("totalChargeCostBrl", totalChargeCostBrl.toDouble())
        overallKmPerL?.let { put("overallKmPerL", it.toDouble()) }
        overallKwhPer100Km?.let { put("overallKwhPer100Km", it.toDouble()) }
        overallCombinedKmPerLEquiv?.let { put("overallCombinedKmPerLEquiv", it.toDouble()) }
        lastSohPercent?.let { put("lastSohPercent", it.toDouble()) }
    }
}

class TripAndBatteryRepository(context: Context, private val prefs: AppPrefs) {

    private val sp = context.getSharedPreferences("song_plus_trips_battery", Context.MODE_PRIVATE)
    private val keyTrips = "trips_json"
    private val keyCharges = "charges_json"
    private val keyLastSoh = "last_soh_percent"

    @Volatile
    private var cachedTotals: TripTotals? = null

    private fun invalidateTotalsCache() {
        cachedTotals = null
    }
    private val keyActiveTrip = "active_trip_json"

    fun loadTrips(): MutableList<TripRecord> {
        val raw = sp.getString(keyTrips, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { TripRecord.fromJson(arr.getJSONObject(it)) }
        }.getOrElse { mutableListOf() }
    }

    fun loadCharges(): MutableList<ChargeSession> {
        val raw = sp.getString(keyCharges, null) ?: return mutableListOf()
        return runCatching {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { ChargeSession.fromJson(arr.getJSONObject(it)) }
        }.getOrElse { mutableListOf() }
    }

    fun saveTripRecord(record: TripRecord): TripRecord {
        val all = loadTrips()
        all.removeAll { it.id == record.id }
        all.add(0, record)
        val arr = JSONArray()
        all.forEach { arr.put(it.toJson()) }
        sp.edit().putString(keyTrips, arr.toString()).apply()
        invalidateTotalsCache()
        return record
    }

    fun deleteTrip(id: String): Boolean {
        val all = loadTrips()
        val removed = all.removeAll { it.id == id }
        if (removed) {
            val arr = JSONArray()
            all.forEach { arr.put(it.toJson()) }
            sp.edit().putString(keyTrips, arr.toString()).apply()
            invalidateTotalsCache()
        }
        return removed
    }

    fun deleteCharge(id: String): Boolean {
        val all = loadCharges()
        val removed = all.removeAll { it.id == id }
        if (removed) {
            val arr = JSONArray()
            all.forEach { arr.put(it.toJson()) }
            sp.edit().putString(keyCharges, arr.toString()).apply()
            invalidateTotalsCache()
        }
        return removed
    }

    fun saveActiveTrip(session: ActiveTripSession) {
        sp.edit().putString(keyActiveTrip, session.toJson().toString()).apply()
    }

    fun loadActiveTrip(): ActiveTripSession? {
        val raw = sp.getString(keyActiveTrip, null) ?: return null
        return runCatching { ActiveTripSession.fromJson(JSONObject(raw)) }.getOrNull()
    }

    fun clearActiveTrip() {
        sp.edit().remove(keyActiveTrip).apply()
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
        evHevMode: String? = null
    ): TripRecord {
        val electricCost = electricKwh * prefs.acTariffBrl
        val fuelCost = fuelLiters * prefs.gasPriceBrl
        val baselineGasCost = (distanceKm / prefs.gasBaselineKmPerL.coerceAtLeast(1f)) * prefs.gasPriceBrl
        val savings = baselineGasCost - (electricCost + fuelCost)
        val avgKmL = if (distanceKm >= 0.1f && fuelLiters >= 0.01f) {
            (distanceKm / fuelLiters).coerceAtMost(99.9f)
        } else null
        val avgKwh100 = if (distanceKm >= 0.1f && electricKwh >= 0.02f) {
            (electricKwh / distanceKm) * 100f
        } else null
        val equivL = fuelLiters + (electricKwh / 8.9f)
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
            evHevMode = evHevMode
        )
        return saveTripRecord(record)
    }

    fun logCharge(
        type: String = "AC",
        startSoc: Int,
        endSoc: Int,
        kwhAdded: Float
    ): ChargeSession {
        // Song Plus DM-i 2024 Brasil (18.3 kWh) supports AC charging only (up to 6.6 kW)
        val cost = kwhAdded * prefs.acTariffBrl
        val session = ChargeSession(
            type = "AC",
            startSoc = startSoc.coerceIn(0, 100),
            endSoc = endSoc.coerceIn(0, 100),
            kwhAdded = kwhAdded.coerceAtLeast(0f),
            costBrl = cost
        )
        val all = loadCharges()
        all.add(0, session)
        val arr = JSONArray()
        all.forEach { arr.put(it.toJson()) }
        val edit = sp.edit().putString(keyCharges, arr.toString())
        estimateSohPercent(startSoc, endSoc, kwhAdded, prefs.batteryNominalKwh)?.let { soh ->
            edit.putFloat(keyLastSoh, soh)
        }
        edit.apply()
        invalidateTotalsCache()
        return session
    }

    /**
     * Estimates battery State of Health (SOH %) from a charge session where delta SoC >= 50%.
     * Defaults to 2024 Song Plus DM-i nominal capacity (18.3 kWh Blade battery).
     */
    fun estimateSohPercent(
        startSoc: Int,
        endSoc: Int,
        kwhAdded: Float,
        nominalKwh: Float = prefs.batteryNominalKwh
    ): Float? {
        val deltaSoc = endSoc - startSoc
        if (deltaSoc < 50 || kwhAdded <= 0f || nominalKwh <= 0f) return null
        val estimatedFullKwh = kwhAdded / (deltaSoc / 100f)
        val soh = (estimatedFullKwh / nominalKwh) * 100f
        return soh.coerceIn(50f, 105f)
    }

    fun getLastSohPercent(): Float? {
        return if (sp.contains(keyLastSoh)) sp.getFloat(keyLastSoh, 100f) else null
    }

    fun getTotals(): TripTotals {
        cachedTotals?.let { return it }
        val trips = loadTrips()
        val charges = loadCharges()
        val totalElecCost = trips.sumOf { it.electricCostBrl.toDouble() }.toFloat()
        val totalFuelCost = trips.sumOf { it.fuelCostBrl.toDouble() }.toFloat()
        return TripTotals(
            tripCount = trips.size,
            chargeCount = charges.size,
            totalDistanceKm = trips.sumOf { it.distanceKm.toDouble() }.toFloat(),
            totalElectricKwh = trips.sumOf { it.electricKwh.toDouble() }.toFloat(),
            totalFuelLiters = trips.sumOf { it.fuelLiters.toDouble() }.toFloat(),
            totalSavingsBrl = trips.sumOf { it.savingsVsGasBrl.toDouble() }.toFloat(),
            totalChargeCostBrl = charges.sumOf { it.costBrl.toDouble() }.toFloat(),
            lastSohPercent = getLastSohPercent(),
            totalDurationMin = trips.sumOf { it.durationMin },
            totalFuelCostBrl = totalFuelCost,
            totalElectricCostBrl = totalElecCost,
            totalTripCostBrl = totalElecCost + totalFuelCost,
            totalChargeKwh = charges.sumOf { it.kwhAdded.toDouble() }.toFloat(),
            autoTripCount = trips.count { it.isAutoGear }
        ).also { cachedTotals = it }
    }

    fun exportJson(): String {
        val tripsArr = JSONArray().apply { loadTrips().forEach { put(it.toJson()) } }
        val chargesArr = JSONArray().apply { loadCharges().forEach { put(it.toJson()) } }
        return JSONObject().apply {
            put("trips", tripsArr)
            put("charges", chargesArr)
            if (sp.contains(keyLastSoh)) put("lastSoh", sp.getFloat(keyLastSoh, 100f).toDouble())
        }.toString()
    }

    /**
     * Full structured JSON export of ALL car consumption history (trips, charges, totals, tariffs).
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
        val params = JSONObject().apply {
            put("vehicle", "BYD Song Plus DM-i 2024")
            put("batteryNominalKwh", prefs.batteryNominalKwh.toDouble())
            put("fuelTankCapacityLiters", prefs.fuelTankCapacityLiters.toDouble())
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
                "soh_estimado_pct"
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
                    ""
                ).joinToString(",")
            )
        }

        loadCharges().forEach { c ->
            val estSoh = estimateSohPercent(c.startSoc, c.endSoc, c.kwhAdded) ?: lastSoh
            sb.appendLine(
                listOf(
                    "RECARGA",
                    esc(c.id),
                    iso.format(Date(c.timestampMs)),
                    iso.format(Date(c.timestampMs)),
                    "MANUAL",
                    "",
                    "",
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
                    fmt(estSoh, 1)
                ).joinToString(",")
            )
        }

        return sb.toString()
    }

    fun importJson(raw: String) {
        val obj = JSONObject(raw)
        val editor = sp.edit()
        obj.optJSONArray("trips")?.let { editor.putString(keyTrips, it.toString()) }
        obj.optJSONArray("charges")?.let { editor.putString(keyCharges, it.toString()) }
        if (obj.has("lastSoh")) editor.putFloat(keyLastSoh, obj.optDouble("lastSoh").toFloat())
        editor.apply()
        invalidateTotalsCache()
    }
}
