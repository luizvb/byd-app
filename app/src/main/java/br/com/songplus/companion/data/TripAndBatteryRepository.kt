package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class TripRecord(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val distanceKm: Float,
    val durationMin: Int,
    val electricKwh: Float,
    val fuelLiters: Float,
    val electricCostBrl: Float,
    val fuelCostBrl: Float,
    val savingsVsGasBrl: Float
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("timestampMs", timestampMs)
        put("distanceKm", distanceKm.toDouble())
        put("durationMin", durationMin)
        put("electricKwh", electricKwh.toDouble())
        put("fuelLiters", fuelLiters.toDouble())
        put("electricCostBrl", electricCostBrl.toDouble())
        put("fuelCostBrl", fuelCostBrl.toDouble())
        put("savingsVsGasBrl", savingsVsGasBrl.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject): TripRecord = TripRecord(
            id = obj.optString("id", UUID.randomUUID().toString()),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            distanceKm = obj.optDouble("distanceKm", 0.0).toFloat(),
            durationMin = obj.optInt("durationMin", 0),
            electricKwh = obj.optDouble("electricKwh", 0.0).toFloat(),
            fuelLiters = obj.optDouble("fuelLiters", 0.0).toFloat(),
            electricCostBrl = obj.optDouble("electricCostBrl", 0.0).toFloat(),
            fuelCostBrl = obj.optDouble("fuelCostBrl", 0.0).toFloat(),
            savingsVsGasBrl = obj.optDouble("savingsVsGasBrl", 0.0).toFloat()
        )
    }
}

data class ChargeSession(
    val id: String = UUID.randomUUID().toString(),
    val timestampMs: Long = System.currentTimeMillis(),
    val type: String, // "AC" or "DC"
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
    val lastSohPercent: Float?
)

class TripAndBatteryRepository(context: Context, private val prefs: AppPrefs) {

    private val sp = context.getSharedPreferences("song_plus_trips_battery", Context.MODE_PRIVATE)
    private val keyTrips = "trips_json"
    private val keyCharges = "charges_json"
    private val keyLastSoh = "last_soh_percent"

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

    fun logTrip(
        distanceKm: Float,
        durationMin: Int,
        electricKwh: Float,
        fuelLiters: Float = 0f
    ): TripRecord {
        val electricCost = electricKwh * prefs.acTariffBrl
        val fuelCost = fuelLiters * prefs.gasPriceBrl
        val baselineGasCost = (distanceKm / prefs.gasBaselineKmPerL.coerceAtLeast(1f)) * prefs.gasPriceBrl
        val savings = baselineGasCost - (electricCost + fuelCost)
        val record = TripRecord(
            distanceKm = distanceKm,
            durationMin = durationMin,
            electricKwh = electricKwh,
            fuelLiters = fuelLiters,
            electricCostBrl = electricCost,
            fuelCostBrl = fuelCost,
            savingsVsGasBrl = savings
        )
        val all = loadTrips()
        all.add(0, record)
        val arr = JSONArray()
        all.forEach { arr.put(it.toJson()) }
        sp.edit().putString(keyTrips, arr.toString()).apply()
        return record
    }

    fun logCharge(
        type: String,
        startSoc: Int,
        endSoc: Int,
        kwhAdded: Float
    ): ChargeSession {
        val tariff = if (type.equals("DC", ignoreCase = true)) prefs.dcTariffBrl else prefs.acTariffBrl
        val cost = kwhAdded * tariff
        val session = ChargeSession(
            type = if (type.equals("DC", ignoreCase = true)) "DC" else "AC",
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
        val trips = loadTrips()
        val charges = loadCharges()
        return TripTotals(
            tripCount = trips.size,
            chargeCount = charges.size,
            totalDistanceKm = trips.sumOf { it.distanceKm.toDouble() }.toFloat(),
            totalElectricKwh = trips.sumOf { it.electricKwh.toDouble() }.toFloat(),
            totalFuelLiters = trips.sumOf { it.fuelLiters.toDouble() }.toFloat(),
            totalSavingsBrl = trips.sumOf { it.savingsVsGasBrl.toDouble() }.toFloat(),
            totalChargeCostBrl = charges.sumOf { it.costBrl.toDouble() }.toFloat(),
            lastSohPercent = getLastSohPercent()
        )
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

    fun importJson(raw: String) {
        val obj = JSONObject(raw)
        val editor = sp.edit()
        obj.optJSONArray("trips")?.let { editor.putString(keyTrips, it.toString()) }
        obj.optJSONArray("charges")?.let { editor.putString(keyCharges, it.toString()) }
        if (obj.has("lastSoh")) editor.putFloat(keyLastSoh, obj.optDouble("lastSoh").toFloat())
        editor.apply()
    }
}
