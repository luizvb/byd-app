package br.com.songplus.companion.features

import android.content.Context
import br.com.songplus.companion.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AneelBandeiraInfo(
    val competence: String,
    val flagName: String,
    val extraBrlPerKwh: Float,
    val fetchedAtMs: Long
)

data class AnpGasolineReference(
    val regionLabel: String,
    val avgPriceBrlPerL: Float,
    val weekReference: String,
    val fetchedAtMs: Long
)

data class BrazilHoliday(
    val dateIso: String,
    val name: String,
    val type: String
)

data class EnergyBreakEvenResult(
    val baseAcTariffBrl: Float,
    val bandeiraExtraBrl: Float,
    val effectiveAcTariffBrl: Float,
    val gasPriceBrlPerL: Float,
    val maxAcTariffBrlPerKwh: Float,
    val energyEquivBrlPerKwh: Float,
    val evCostPerKmBrl: Float,
    val hevCostPerKmBrl: Float,
    val preferEvNow: Boolean,
    val summaryPt: String
)

data class FuelQualityAlert(
    val type: AlertType,
    val messagePt: String,
    val baselineKmPerL: Float? = null,
    val currentKmPerL: Float? = null,
    val daysSinceIceRun: Int? = null
) {
    enum class AlertType {
        POSSIBLE_ADULTERATED_FUEL,
        STALE_FUEL_ICE_HEALTH
    }
}

/**
 * Brazilian energy/fuel intelligence repository:
 * - ANEEL Bandeira Tarifária (`dadosabertos.aneel.gov.br`, no key)
 * - ANP weekly gasoline CSV parsing (fallback to manual `AppPrefs.gasPriceBrl`)
 * - Break-even calculation (`R$/kWh` vs `R$/L`) using `AppPrefs.fuelEnergyKwhPerL` & `etaObc`
 * - Adulterated fuel drop alert (`> 20%` drop in `avg50KmPerL` post-refuel)
 * - Stale gasoline / ICE lubrication reminder (`> 45` days EV-only)
 * - National holidays via `BrasilAPI` (`brasilapi.com.br/api/feriados/v1/{year}`)
 */
class BrazilTariffRepository(
    context: Context,
    private val prefs: AppPrefs,
    private val aneelBaseUrl: String = "https://dadosabertos.aneel.gov.br",
    private val brasilApiBaseUrl: String = "https://brasilapi.com.br",
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val ANEEL_BANDEIRA_RESOURCE_ID = "0591b8f6-fe54-437b-b72b-1aa2efd46e42"
        const val DEFAULT_AVG_HEV_KM_PER_L = 17.5f
        const val DEFAULT_AVG_EV_KM_PER_KWH = 6.2f
        const val FUEL_DROP_ALERT_RATIO = 0.80f
        const val STALE_FUEL_DAYS_THRESHOLD = 45
        private const val PREF_NAME = "song_plus_brazil_tariff_cache"
        private const val DAY_MS = 86_400_000L

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val cache = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val ptBr = Locale("pt", "BR")

    fun getCachedBandeira(): AneelBandeiraInfo? {
        val raw = cache.getString("aneel_bandeira_json", null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            AneelBandeiraInfo(
                competence = obj.optString("competence", ""),
                flagName = obj.optString("flagName", "Verde"),
                extraBrlPerKwh = obj.optDouble("extraBrlPerKwh", 0.0).toFloat(),
                fetchedAtMs = obj.optLong("fetchedAtMs", 0L)
            )
        }.getOrNull()
    }

    fun getCachedAnpGasoline(): AnpGasolineReference? {
        val raw = cache.getString("anp_gasoline_json", null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            AnpGasolineReference(
                regionLabel = obj.optString("regionLabel", "Brasil"),
                avgPriceBrlPerL = obj.optDouble("avgPriceBrlPerL", 0.0).toFloat(),
                weekReference = obj.optString("weekReference", ""),
                fetchedAtMs = obj.optLong("fetchedAtMs", 0L)
            )
        }.getOrNull()
    }

    fun getCachedHolidays(year: Int): List<BrazilHoliday> {
        val raw = cache.getString("brasil_holidays_$year", null) ?: return emptyList()
        return runCatching { parseBrasilApiHolidaysJson(raw) }.getOrDefault(emptyList())
    }

    /**
     * Fetches the latest monthly Bandeira Tarifária from ANEEL's open CKAN datastore API.
     */
    suspend fun refreshAneelBandeira(): Result<AneelBandeiraInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "${aneelBaseUrl.trimEnd('/')}/api/3/action/datastore_search" +
                "?resource_id=$ANEEL_BANDEIRA_RESOURCE_ID&limit=6&sort=DatCompetencia%20desc"
            val body = executeGet(url)
            val parsed = parseAneelBandeiraJson(body, clockMs())
            cache.edit().putString(
                "aneel_bandeira_json",
                JSONObject().apply {
                    put("competence", parsed.competence)
                    put("flagName", parsed.flagName)
                    put("extraBrlPerKwh", parsed.extraBrlPerKwh.toDouble())
                    put("fetchedAtMs", parsed.fetchedAtMs)
                }.toString()
            ).apply()
            parsed
        }
    }

    /**
     * Downloads and parses an ANP open-data weekly fuel CSV (semicolon-delimited, pt-BR decimal comma).
     */
    suspend fun refreshAnpGasolineCsv(
        csvUrl: String,
        filterStateUf: String? = null
    ): Result<AnpGasolineReference> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = csvUrl.trim()
            require(cleanUrl.startsWith("https://")) { "Use uma URL HTTPS oficial da ANP." }
            val body = executeGet(cleanUrl)
            val parsed = parseAnpGasolineCsv(body, filterStateUf, clockMs())
            cache.edit().putString(
                "anp_gasoline_json",
                JSONObject().apply {
                    put("regionLabel", parsed.regionLabel)
                    put("avgPriceBrlPerL", parsed.avgPriceBrlPerL.toDouble())
                    put("weekReference", parsed.weekReference)
                    put("fetchedAtMs", parsed.fetchedAtMs)
                }.toString()
            ).apply()
            parsed
        }
    }

    /**
     * Fetches Brazilian national holidays from BrasilAPI and caches them by year.
     */
    suspend fun fetchHolidays(year: Int = LocalDate.now().year): Result<List<BrazilHoliday>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "${brasilApiBaseUrl.trimEnd('/')}/api/feriados/v1/$year"
                val body = executeGet(url)
                val list = parseBrasilApiHolidaysJson(body)
                cache.edit().putString("brasil_holidays_$year", body).apply()
                list
            }
        }

    fun isHoliday(date: LocalDate = LocalDate.now()): BrazilHoliday? {
        val iso = date.toString()
        return getCachedHolidays(date.year).firstOrNull { it.dateIso == iso }
    }

    /**
     * Honest São Paulo Rodízio note: hybrids (including Song Plus DM-i) are exempt under
     * Decreto 58.584/2018 (automatic for SP plates; out-of-state plates require SP156 registration).
     */
    fun spRodizioExemptionNote(isSpPlate: Boolean): String = if (isSpPlate) {
        "Híbridos com placa SP têm isenção automática do rodízio municipal (Decreto 58.584/2018)."
    } else {
        "Híbridos são isentos em SP, mas placas de outro estado exigem cadastro prévio no Portal SP156."
    }

    /**
     * Calculates real break-even between paying AC charging (`R$/kWh`) vs. running HEV on gasoline (`R$/L`),
     * honoring `AppPrefs.fuelEnergyKwhPerL` and `AppPrefs.etaObc`.
     */
    fun computeBreakEven(
        baseAcTariffBrl: Float = prefs.acTariffBrl,
        gasPriceBrl: Float = getCachedAnpGasoline()?.avgPriceBrlPerL?.takeIf { it > 0.5f } ?: prefs.gasPriceBrl,
        bandeiraExtraBrl: Float = getCachedBandeira()?.extraBrlPerKwh ?: 0f,
        avgHevKmPerL: Float = DEFAULT_AVG_HEV_KM_PER_L,
        avgEvKmPerKwh: Float = DEFAULT_AVG_EV_KM_PER_KWH
    ): EnergyBreakEvenResult {
        val eta = prefs.etaObc.coerceIn(0.5f, 1.0f)
        val kwhPerL = prefs.fuelEnergyKwhPerL.coerceIn(4f, 15f)
        val effectiveAc = (baseAcTariffBrl + bandeiraExtraBrl).coerceAtLeast(0f)
        val evCostKm = if (avgEvKmPerKwh > 0.1f) (effectiveAc / eta) / avgEvKmPerKwh else 0f
        val hevCostKm = if (avgHevKmPerL > 0.1f) gasPriceBrl / avgHevKmPerL else 0f
        val maxAcTariff = hevCostKm * avgEvKmPerKwh * eta
        val energyEquiv = gasPriceBrl / kwhPerL
        val preferEv = evCostKm <= hevCostKm
        val flagLabel = getCachedBandeira()?.flagName?.takeIf { it.isNotBlank() } ?: "Base"
        val summary = if (preferEv) {
            "Bandeira $flagLabel: EV compensa (R$ ${"%.2f".format(ptBr, evCostKm)}/km vs R$ ${"%.2f".format(ptBr, hevCostKm)}/km). Acima de R$ ${"%.2f".format(ptBr, maxAcTariff)}/kWh prefira HEV."
        } else {
            "Atenção ($flagLabel): tarifa efetiva R$ ${"%.2f".format(ptBr, effectiveAc)}/kWh supera o teto R$ ${"%.2f".format(ptBr, maxAcTariff)}/kWh — HEV sai mais barato agora."
        }
        return EnergyBreakEvenResult(
            baseAcTariffBrl = baseAcTariffBrl,
            bandeiraExtraBrl = bandeiraExtraBrl,
            effectiveAcTariffBrl = effectiveAc,
            gasPriceBrlPerL = gasPriceBrl,
            maxAcTariffBrlPerKwh = maxAcTariff,
            energyEquivBrlPerKwh = energyEquiv,
            evCostPerKmBrl = evCostKm,
            hevCostPerKmBrl = hevCostKm,
            preferEvNow = preferEv,
            summaryPt = summary
        )
    }

    /** Records a timestamp when the combustion engine ran meaningfully (e.g. `HEV` mode + fuel flow). */
    fun markIceRun(timestampMs: Long = clockMs()) {
        cache.edit().putLong("last_ice_run_ms", timestampMs).apply()
    }

    /** Records a manual refuel event baseline to monitor for sudden consumption drop afterwards. */
    fun recordRefuelBaseline(baselineAvg50KmPerL: Float, timestampMs: Long = clockMs()) {
        if (baselineAvg50KmPerL <= 1f) return
        cache.edit()
            .putFloat("refuel_baseline_km_l", baselineAvg50KmPerL)
            .putLong("last_refuel_ms", timestampMs)
            .apply()
    }

    /**
     * Alerts if `avg50KmPerL` drops more than 20% after a refuel compared to stored baseline.
     */
    fun detectFuelAnomaly(
        currentAvg50KmPerL: Float,
        baselineKmPerL: Float = cache.getFloat("refuel_baseline_km_l", 0f)
    ): FuelQualityAlert? {
        if (baselineKmPerL < 8f || currentAvg50KmPerL <= 1f) return null
        if (currentAvg50KmPerL >= baselineKmPerL * FUEL_DROP_ALERT_RATIO) return null
        val dropPct = ((1f - (currentAvg50KmPerL / baselineKmPerL)) * 100f).toInt()
        return FuelQualityAlert(
            type = FuelQualityAlert.AlertType.POSSIBLE_ADULTERATED_FUEL,
            messagePt = "Queda de $dropPct% no consumo (${"%.1f".format(ptBr, currentAvg50KmPerL)} vs ${"%.1f".format(ptBr, baselineKmPerL)} km/L). Verifique qualidade da gasolina ou trânsito/relevo.",
            baselineKmPerL = baselineKmPerL,
            currentKmPerL = currentAvg50KmPerL
        )
    }

    /**
     * Reminds the driver to run briefly in `HEV` if the car has stayed in pure EV for > 45 days.
     */
    fun checkStaleFuelReminder(
        lastIceRunMs: Long = cache.getLong("last_ice_run_ms", 0L),
        nowMs: Long = clockMs()
    ): FuelQualityAlert? {
        if (lastIceRunMs <= 0L) return null
        val days = ((nowMs - lastIceRunMs) / DAY_MS).toInt()
        if (days < STALE_FUEL_DAYS_THRESHOLD) return null
        return FuelQualityAlert(
            type = FuelQualityAlert.AlertType.STALE_FUEL_ICE_HEALTH,
            messagePt = "Há $days dias sem uso relevante do motor a combustão. Recomenda-se rodar alguns km em HEV para lubrificação e renovação da gasolina.",
            daysSinceIceRun = days
        )
    }

    private fun executeGet(url: String): String {
        val req = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "SongPlusCompanion/3.2 (Android DiLink 3.0)")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} ao consultar $url")
            return resp.body?.string().orEmpty()
        }
    }

    internal fun parseAneelBandeiraJson(rawJson: String, fetchedAtMs: Long): AneelBandeiraInfo {
        val root = JSONObject(rawJson)
        val records = root.optJSONObject("result")?.optJSONArray("records")
            ?: error("Formato inesperado da API ANEEL")
        if (records.length() == 0) error("Sem registros de bandeira ANEEL")
        val row = records.getJSONObject(0)
        val flagName = row.optString("NomBandeiraAcionada", "Verde").trim().ifBlank { "Verde" }
        val competence = row.optString("DatCompetencia", "").trim()
        // ANEEL publishes additional tariff in R$/MWh (e.g. "44,63" or JSON 44.63 -> 0.04463 R$/kWh)
        val rawStr = row.optString("VlrAdicionalBandeira", "0").trim()
        val normalized = if (rawStr.contains(',')) {
            rawStr.replace(".", "").replace(",", ".")
        } else {
            rawStr
        }
        val rawExtra = normalized.toFloatOrNull() ?: 0f
        val extraPerKwh = if (rawExtra > 1f) rawExtra / 1000f else rawExtra
        return AneelBandeiraInfo(
            competence = competence,
            flagName = flagName,
            extraBrlPerKwh = extraPerKwh.coerceAtLeast(0f),
            fetchedAtMs = fetchedAtMs
        )
    }

    internal fun parseAnpGasolineCsv(
        csvText: String,
        filterStateUf: String?,
        fetchedAtMs: Long
    ): AnpGasolineReference {
        val lines = csvText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        require(lines.size >= 2) { "CSV ANP vazio ou inválido" }
        val headers = lines.first().split(';').map { it.trim().trim('"').uppercase(Locale.ROOT) }
        val idxProduto = headers.indexOfFirst { it.contains("PRODUTO") }
        val idxValor = headers.indexOfFirst { it.contains("VALOR DE VENDA") || it.contains("PRECO") }
        val idxEstado = headers.indexOfFirst { it == "ESTADO - SIGLA" || it == "SIGLA_UF" || it == "UF" }
        val idxData = headers.indexOfFirst { it.contains("DATA") }
        require(idxProduto >= 0 && idxValor >= 0) { "Colunas esperadas não encontradas no CSV ANP" }

        val targetUf = filterStateUf?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        var sum = 0.0
        var count = 0
        var latestDate = ""
        for (line in lines.drop(1)) {
            val cols = line.split(';')
            if (cols.size <= maxOf(idxProduto, idxValor)) continue
            val produto = cols[idxProduto].trim('"').uppercase(Locale.ROOT)
            if (!produto.contains("GASOLINA COMUM")) continue
            if (targetUf != null && idxEstado >= 0 && cols.size > idxEstado) {
                val uf = cols[idxEstado].trim('"').uppercase(Locale.ROOT)
                if (uf != targetUf) continue
            }
            val price = cols[idxValor].trim().trim('"').replace(",", ".").toDoubleOrNull() ?: continue
            if (price !in 2.0..15.0) continue
            sum += price
            count++
            if (idxData >= 0 && cols.size > idxData) {
                val d = cols[idxData].trim('"')
                if (d > latestDate) latestDate = d
            }
        }
        require(count > 0) { "Nenhum preço de Gasolina Comum encontrado no CSV ANP" }
        return AnpGasolineReference(
            regionLabel = targetUf ?: "Brasil",
            avgPriceBrlPerL = (sum / count).toFloat(),
            weekReference = latestDate,
            fetchedAtMs = fetchedAtMs
        )
    }

    internal fun parseBrasilApiHolidaysJson(rawJson: String): List<BrazilHoliday> {
        val arr = JSONArray(rawJson)
        val out = ArrayList<BrazilHoliday>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val date = obj.optString("date", "").trim()
            val name = obj.optString("name", "").trim()
            if (date.isNotEmpty() && name.isNotEmpty()) {
                out.add(BrazilHoliday(date, name, obj.optString("type", "national")))
            }
        }
        return out
    }
}
