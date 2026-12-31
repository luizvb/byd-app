package br.com.songplus.companion.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class MaintenancePlanItem(
    val id: String,
    val titlePt: String,
    val category: String, // "REVISAO", "PNEUS", "FILTRO", "OLEO", "FREIO"
    val intervalKm: Float?,
    val intervalMonths: Int?,
    val lastDoneAtMs: Long? = null,
    val lastDoneOdometerKm: Float? = null,
    val notes: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("titlePt", titlePt)
        put("category", category)
        intervalKm?.let { put("intervalKm", it.toDouble()) }
        intervalMonths?.let { put("intervalMonths", it) }
        lastDoneAtMs?.let { put("lastDoneAtMs", it) }
        lastDoneOdometerKm?.let { put("lastDoneOdometerKm", it.toDouble()) }
        if (notes.isNotBlank()) put("notes", notes)
    }

    companion object {
        fun fromJson(obj: JSONObject): MaintenancePlanItem = MaintenancePlanItem(
            id = obj.optString("id", UUID.randomUUID().toString()),
            titlePt = obj.optString("titlePt", "Manutenção"),
            category = obj.optString("category", "REVISAO"),
            intervalKm = if (obj.has("intervalKm") && !obj.isNull("intervalKm")) obj.optDouble("intervalKm").toFloat() else null,
            intervalMonths = if (obj.has("intervalMonths") && !obj.isNull("intervalMonths")) obj.optInt("intervalMonths") else null,
            lastDoneAtMs = if (obj.has("lastDoneAtMs") && !obj.isNull("lastDoneAtMs")) obj.optLong("lastDoneAtMs") else null,
            lastDoneOdometerKm = if (obj.has("lastDoneOdometerKm") && !obj.isNull("lastDoneOdometerKm")) obj.optDouble("lastDoneOdometerKm").toFloat() else null,
            notes = obj.optString("notes", "")
        )
    }
}

data class MaintenanceServiceLog(
    val id: String = UUID.randomUUID().toString(),
    val itemId: String,
    val titlePt: String,
    val timestampMs: Long,
    val odometerKm: Float?,
    val costBrl: Float,
    val notes: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("itemId", itemId)
        put("titlePt", titlePt)
        put("timestampMs", timestampMs)
        odometerKm?.let { put("odometerKm", it.toDouble()) }
        put("costBrl", costBrl.toDouble())
        if (notes.isNotBlank()) put("notes", notes)
    }

    companion object {
        fun fromJson(obj: JSONObject): MaintenanceServiceLog = MaintenanceServiceLog(
            id = obj.optString("id", UUID.randomUUID().toString()),
            itemId = obj.optString("itemId", ""),
            titlePt = obj.optString("titlePt", "Serviço"),
            timestampMs = obj.optLong("timestampMs", System.currentTimeMillis()),
            odometerKm = if (obj.has("odometerKm") && !obj.isNull("odometerKm")) obj.optDouble("odometerKm").toFloat() else null,
            costBrl = obj.optDouble("costBrl", 0.0).toFloat(),
            notes = obj.optString("notes", "")
        )
    }
}

data class MaintenanceItemStatus(
    val item: MaintenancePlanItem,
    val remainingKm: Float?,
    val remainingDays: Int?,
    val alertLevel: HealthAlertLevel,
    val summaryPt: String
)

data class TcoSummary(
    val totalDistanceKm: Float,
    val energyAndFuelCostBrl: Float,
    val maintenanceCostBrl: Float,
    val totalCostBrl: Float,
    val costPerKmBrl: Float?
)

/**
 * Local BYD Song Plus DM-i 2024 Brazil maintenance schedule & TCO tracker:
 *   - Revisões BYD: 12k / 24k / 36k km ou 12 meses (recorrente)
 *   - Rodízio de pneus: 10.000 km
 *   - Filtro de cabine PM2.5: 15.000 km ou 12 meses
 *   - Óleo + filtro motor 1.5 DM-i (ICE): 10.000 km ou 12 meses
 *   - Fluido de freio: 40.000 km ou 24 meses
 */
class MaintenanceRepository(private val rootDir: File) {

    companion object {
        private const val DAY_MS = 24L * 3600_000L
        private const val DAYS_PER_MONTH = 30.4375

        fun defaultPlanItems(): List<MaintenancePlanItem> = listOf(
            MaintenancePlanItem(
                id = "byd_rev_12k",
                titlePt = "Revisão BYD 12.000 km / 12 meses",
                category = "REVISAO",
                intervalKm = 12_000f,
                intervalMonths = 12
            ),
            MaintenancePlanItem(
                id = "byd_rev_24k",
                titlePt = "Revisão BYD 24.000 km / 24 meses",
                category = "REVISAO",
                intervalKm = 24_000f,
                intervalMonths = 24
            ),
            MaintenancePlanItem(
                id = "byd_rev_36k",
                titlePt = "Revisão BYD 36.000 km / 36 meses",
                category = "REVISAO",
                intervalKm = 36_000f,
                intervalMonths = 36
            ),
            MaintenancePlanItem(
                id = "tire_rotation",
                titlePt = "Rodízio de pneus (10.000 km)",
                category = "PNEUS",
                intervalKm = 10_000f,
                intervalMonths = null
            ),
            MaintenancePlanItem(
                id = "pm25_filter",
                titlePt = "Filtro cabine PM2.5",
                category = "FILTRO",
                intervalKm = 15_000f,
                intervalMonths = 12
            ),
            MaintenancePlanItem(
                id = "ice_oil",
                titlePt = "Óleo e filtro motor 1.5 DM-i",
                category = "OLEO",
                intervalKm = 10_000f,
                intervalMonths = 12
            ),
            MaintenancePlanItem(
                id = "brake_fluid",
                titlePt = "Fluido de freio",
                category = "FREIO",
                intervalKm = 40_000f,
                intervalMonths = 24
            )
        )
    }

    constructor(context: Context) : this(File(context.filesDir, "health"))

    private val storageFile: File get() = File(rootDir, "maintenance.json")
    private var cachedItems: MutableList<MaintenancePlanItem>? = null
    private var cachedLogs: MutableList<MaintenanceServiceLog>? = null

    init {
        if (!rootDir.exists()) rootDir.mkdirs()
    }

    @Synchronized
    fun getPlanItems(): List<MaintenancePlanItem> {
        ensureLoaded()
        return cachedItems.orEmpty().toList()
    }

    @Synchronized
    fun getServiceLogs(): List<MaintenanceServiceLog> {
        ensureLoaded()
        return cachedLogs.orEmpty().sortedByDescending { it.timestampMs }
    }

    @Synchronized
    fun markServiceDone(
        itemId: String,
        odometerKm: Float?,
        costBrl: Float = 0f,
        notes: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ): MaintenanceServiceLog? {
        ensureLoaded()
        val items = cachedItems ?: return null
        val logs = cachedLogs ?: return null
        val idx = items.indexOfFirst { it.id == itemId }
        if (idx < 0) return null
        val item = items[idx]
        items[idx] = item.copy(
            lastDoneAtMs = timestampMs,
            lastDoneOdometerKm = odometerKm ?: item.lastDoneOdometerKm,
            notes = notes.ifBlank { item.notes }
        )
        val entry = MaintenanceServiceLog(
            itemId = itemId,
            titlePt = item.titlePt,
            timestampMs = timestampMs,
            odometerKm = odometerKm,
            costBrl = costBrl.coerceAtLeast(0f),
            notes = notes
        )
        logs.add(0, entry)
        save()
        return entry
    }

    @Synchronized
    fun getStatus(
        currentOdometerKm: Float?,
        nowMs: Long = System.currentTimeMillis()
    ): List<MaintenanceItemStatus> {
        ensureLoaded()
        return cachedItems.orEmpty().map { item ->
            val remKm = if (item.intervalKm != null && currentOdometerKm != null) {
                val baseKm = item.lastDoneOdometerKm ?: 0f
                (baseKm + item.intervalKm) - currentOdometerKm
            } else null

            val remDays = if (item.intervalMonths != null && item.lastDoneAtMs != null) {
                val dueMs = item.lastDoneAtMs + (item.intervalMonths * DAYS_PER_MONTH * DAY_MS).toLong()
                ((dueMs - nowMs) / DAY_MS).toInt()
            } else null

            val level = when {
                (remKm != null && remKm <= 0f) || (remDays != null && remDays <= 0) -> HealthAlertLevel.CRITICO
                (remKm != null && remKm <= 1_000f) || (remDays != null && remDays <= 30) -> HealthAlertLevel.ATENCAO
                else -> HealthAlertLevel.OK
            }

            val parts = buildList {
                remKm?.let {
                    if (it <= 0f) add("vencido há ${"%.0f".format(-it)} km")
                    else add("faltam ${"%.0f".format(it)} km")
                }
                remDays?.let {
                    if (it <= 0) add("vencido há ${-it} d")
                    else add("faltam $it d")
                }
                if (isEmpty() && item.lastDoneAtMs == null && item.lastDoneOdometerKm == null) {
                    add("Sem registro anterior")
                }
            }

            MaintenanceItemStatus(
                item = item,
                remainingKm = remKm,
                remainingDays = remDays,
                alertLevel = level,
                summaryPt = parts.joinToString(" · ")
            )
        }
    }

    @Synchronized
    fun computeTcoPerKm(totalDistanceKm: Float, energyAndFuelCostBrl: Float): TcoSummary {
        ensureLoaded()
        val maintTotal = cachedLogs.orEmpty().sumOf { it.costBrl.toDouble() }.toFloat()
        val grandTotal = energyAndFuelCostBrl + maintTotal
        val perKm = if (totalDistanceKm >= 1.0f) grandTotal / totalDistanceKm else null
        return TcoSummary(
            totalDistanceKm = totalDistanceKm,
            energyAndFuelCostBrl = energyAndFuelCostBrl,
            maintenanceCostBrl = maintTotal,
            totalCostBrl = grandTotal,
            costPerKmBrl = perKm
        )
    }

    private fun ensureLoaded() {
        if (cachedItems != null && cachedLogs != null) return
        if (!storageFile.exists()) {
            cachedItems = defaultPlanItems().toMutableList()
            cachedLogs = mutableListOf()
            return
        }
        runCatching {
            val root = JSONObject(storageFile.readText(Charsets.UTF_8))
            val itemsArr = root.optJSONArray("items")
            val logsArr = root.optJSONArray("logs")
            cachedItems = if (itemsArr != null && itemsArr.length() > 0) {
                MutableList(itemsArr.length()) { MaintenancePlanItem.fromJson(itemsArr.getJSONObject(it)) }
            } else {
                defaultPlanItems().toMutableList()
            }
            cachedLogs = if (logsArr != null) {
                MutableList(logsArr.length()) { MaintenanceServiceLog.fromJson(logsArr.getJSONObject(it)) }
            } else {
                mutableListOf()
            }
        }.onFailure {
            cachedItems = defaultPlanItems().toMutableList()
            cachedLogs = mutableListOf()
        }
    }

    private fun save() {
        if (!rootDir.exists()) rootDir.mkdirs()
        val root = JSONObject().apply {
            put("schemaVersion", 1)
            put("items", JSONArray().apply { cachedItems.orEmpty().forEach { put(it.toJson()) } })
            put("logs", JSONArray().apply { cachedLogs.orEmpty().forEach { put(it.toJson()) } })
        }
        storageFile.writeTextAtomic(root.toString())
    }
}
