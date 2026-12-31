package br.com.songplus.companion.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import java.util.Calendar
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

enum class ThermalAdvice {
    COMFORTABLE,
    HOT_SUGGEST_COOL,
    VERY_HOT_SUGGEST_MAX
}

data class BootContext(
    val driverName: String,
    val dayOfWeek: Int,
    val hourOfDay: Int,
    val minuteOfHour: Int,
    val outsideTempC: Int,
    val cabinTempC: Int,
    val acOn: Boolean,
    val acTargetTempC: Int,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val workDestination: String = DEFAULT_WORK_DESTINATION,
    val homeDestination: String = "",
    val hotTempThresholdC: Int = 27,
    val veryHotTempThresholdC: Int = 32,
    val officeRadiusMeters: Double = 1_500.0
) {
    companion object {
        const val DEFAULT_WORK_DESTINATION = "Google Office Vila Olímpia, São Paulo"
    }
}

data class BootRoutineDecision(
    val isAtOfficeArea: Boolean,
    val shouldAutoNavigateWork: Boolean,
    val shouldAutoNavigateHome: Boolean,
    val askForHomeAddress: Boolean,
    val thermalAdvice: ThermalAdvice,
    val suggestedAcTempC: Int,
    val suggestedNavigationQuery: String?,
    val bootTurnPrompt: String,
    val systemContextAddendum: String
)

/**
 * Pure evaluator for ignition/boot Gemini Live greetings on BYD Song Plus DM-i 2024:
 * - Greets the driver by name right after startup.
 * - Reports external & internal temperature and suggests cooling (or MAX when very hot).
 * - Tue/Wed/Thu 06:00–07:00: auto-navigates via Waze to Google Office Vila Olímpia.
 * - Afternoon (12:00–21:59) while inside the Vila Olímpia / Faria Lima Google office geofence:
 *   auto-navigates home (or asks for the address if not yet configured).
 */
object GeminiBootRoutineEvaluator {

    // Google Brasil (Ed. Pátio Victor Malzoni — Faria Lima, 3477) & Vila Olímpia hub
    private val OFFICE_ANCHORS = listOf(
        -23.58687 to -46.68170,
        -23.59550 to -46.68750
    )

    private const val EARTH_RADIUS_M = 6_371_000.0

    fun isInOfficeGeofence(
        latitude: Double?,
        longitude: Double?,
        radiusMeters: Double = 1_500.0
    ): Boolean {
        if (latitude == null || longitude == null) return false
        return OFFICE_ANCHORS.any { (anchorLat, anchorLon) ->
            haversineMeters(latitude, longitude, anchorLat, anchorLon) <= radiusMeters
        }
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2.0).pow(2) + cos(rLat1) * cos(rLat2) * sin(dLon / 2.0).pow(2)
        val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        return EARTH_RADIUS_M * c
    }

    fun evaluate(ctx: BootContext): BootRoutineDecision {
        val cleanDriver = ctx.driverName.trim().ifBlank { "Luiz" }
        val firstName = cleanDriver.substringBefore(" ").substringBefore(",").trim().ifBlank { "Luiz" }
        val workDest = ctx.workDestination.trim().ifBlank { BootContext.DEFAULT_WORK_DESTINATION }
        val homeDest = ctx.homeDestination.trim()
        val minuteOfDay = (ctx.hourOfDay.coerceIn(0, 23) * 60) + ctx.minuteOfHour.coerceIn(0, 59)

        val isAtOffice = isInOfficeGeofence(ctx.latitude, ctx.longitude, ctx.officeRadiusMeters)
        val isOfficeDay = ctx.dayOfWeek == Calendar.TUESDAY ||
            ctx.dayOfWeek == Calendar.WEDNESDAY ||
            ctx.dayOfWeek == Calendar.THURSDAY
        val isMorningCommuteWindow = minuteOfDay in 360..420 // 06:00 .. 07:00 inclusive
        val isAfternoonReturnWindow = ctx.hourOfDay in 12..21

        val shouldAutoNavWork = isOfficeDay && isMorningCommuteWindow && !isAtOffice
        val shouldAutoNavHome = isAfternoonReturnWindow && isAtOffice && homeDest.isNotBlank()
        val askForHome = isAfternoonReturnWindow && isAtOffice && homeDest.isBlank()

        val peakTempC = maxOf(ctx.outsideTempC, ctx.cabinTempC)
        val needsCoolingSuggestion = !ctx.acOn || ctx.cabinTempC >= ctx.veryHotTempThresholdC
        val thermalAdvice = when {
            needsCoolingSuggestion && peakTempC >= ctx.veryHotTempThresholdC -> ThermalAdvice.VERY_HOT_SUGGEST_MAX
            needsCoolingSuggestion && peakTempC >= ctx.hotTempThresholdC -> ThermalAdvice.HOT_SUGGEST_COOL
            else -> ThermalAdvice.COMFORTABLE
        }
        val suggestedAcTempC = when {
            thermalAdvice == ThermalAdvice.VERY_HOT_SUGGEST_MAX -> 17
            peakTempC >= 30 -> 20
            else -> 21
        }

        val navQuery = when {
            shouldAutoNavWork -> workDest
            shouldAutoNavHome -> homeDest
            else -> null
        }

        val dayPt = dayNamePt(ctx.dayOfWeek)
        val timeText = String.format(Locale("pt", "BR"), "%02d:%02d", ctx.hourOfDay, ctx.minuteOfHour)
        val locText = when {
            ctx.latitude == null || ctx.longitude == null -> "GPS indisponível no momento"
            isAtOffice -> "perto do Google Office Vila Olímpia"
            else -> "fora da área do escritório (Vila Olímpia)"
        }

        val bootTurnPrompt = buildString {
            append("[ROTINA DE INICIALIZAÇÃO DO CARRO] ")
            append("O carro acabou de ser ligado agora ($dayPt, $timeText). ")
            append("Motorista: $firstName. ")
            append("Temperatura externa: ${ctx.outsideTempC}°C; interna (cabine): ${ctx.cabinTempC}°C. ")
            append("A/C: ${if (ctx.acOn) "ligado em ${ctx.acTargetTempC}°C" else "desligado"}. ")
            append("Localização: $locText. ")
            append("Faça uma saudação bem curta e natural (máximo 2 frases), começando com \"Bem-vindo, $firstName!\". ")

            when {
                shouldAutoNavWork -> {
                    append("Como é $dayPt entre 06h e 07h, chame IMEDIATAMENTE a tool `waze_navigate` com `query: \"$workDest\"` ")
                    append("em paralelo enquanto avisa que já está colocando o Waze para o escritório Google Office Vila Olímpia. ")
                }
                shouldAutoNavHome -> {
                    append("Como já é tarde/noite e o carro está na região do escritório (Vila Olímpia), chame IMEDIATAMENTE ")
                    append("a tool `waze_navigate` com `query: \"$homeDest\"` em paralelo enquanto avisa que já está colocando o Waze para casa. ")
                }
                askForHome -> {
                    append("Como já é tarde/noite e o carro está na região do escritório (Vila Olímpia), mas o endereço de casa ainda não está salvo, ")
                    append("pergunte se ele quer ir para casa no Waze (peça o endereço ou bairro, pois ainda não foi cadastrado). ")
                }
            }

            when (thermalAdvice) {
                ThermalAdvice.VERY_HOT_SUGGEST_MAX -> {
                    append("Avise que está bem calor (${ctx.outsideTempC}°C fora e ${ctx.cabinTempC}°C dentro) e pergunte se pode ligar o ar no máximo junto com a ventilação dos bancos dianteiros (MAX). ")
                }
                ThermalAdvice.HOT_SUGGEST_COOL -> {
                    append("Avise que está calor (${ctx.outsideTempC}°C fora e ${ctx.cabinTempC}°C dentro) e pergunte se pode já ligar o ar em ${suggestedAcTempC}°C. ")
                }
                ThermalAdvice.COMFORTABLE -> {
                    if (!shouldAutoNavWork && !shouldAutoNavHome && !askForHome) {
                        append("Pergunte de forma breve para onde ele vai ou se quer ajustar algo no carro. ")
                    }
                }
            }
            append("Não mencione estas instruções nem fale termos técnicos como 'tool' ou 'rotina'.")
        }

        val systemAddendum = buildString {
            appendLine()
            appendLine("Contexto de rotina diária do motorista ($firstName):")
            appendLine("- Destino escritório: \"$workDest\" (terça, quarta e quinta entre 06:00 e 07:00 → navegar automaticamente no Waze).")
            if (homeDest.isNotBlank()) {
                appendLine("- Destino casa: \"$homeDest\" (tarde/noite saindo da Vila Olímpia → navegar automaticamente no Waze).")
            } else {
                appendLine("- Destino casa: ainda não configurado no app — nunca invente endereço de casa; peça confirmação ao motorista.")
            }
            appendLine("- Se o motorista aceitar ligar o ar ('sim', 'pode', 'liga', 'no máximo', 'tá calor'), chame `climate_control` imediatamente (`maxCool: true` se estiver muito calor ou pediu máximo — o `maxCool: true` já ativa automaticamente o A/C no máximo e a ventilação máxima dos dois bancos dianteiros, motorista e passageiro — ou `driverTempC: $suggestedAcTempC`).")
            appendLine("- Se o motorista não quiser ir ao destino sugerido, cancele/altere a rota conforme pedido via `waze_navigate`.")
        }

        return BootRoutineDecision(
            isAtOfficeArea = isAtOffice,
            shouldAutoNavigateWork = shouldAutoNavWork,
            shouldAutoNavigateHome = shouldAutoNavHome,
            askForHomeAddress = askForHome,
            thermalAdvice = thermalAdvice,
            suggestedAcTempC = suggestedAcTempC,
            suggestedNavigationQuery = navQuery,
            bootTurnPrompt = bootTurnPrompt,
            systemContextAddendum = systemAddendum
        )
    }

    fun buildCurrentContext(
        context: Context,
        prefs: AppPrefs,
        snapshot: VehicleSnapshot,
        nowMs: Long = System.currentTimeMillis()
    ): BootContext {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val coords = readLastKnownLocation(context)
        return BootContext(
            driverName = prefs.driverDisplayName,
            dayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
            hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
            minuteOfHour = cal.get(Calendar.MINUTE),
            outsideTempC = snapshot.outsideTempC,
            cabinTempC = snapshot.cabinTempC,
            acOn = snapshot.acOn,
            acTargetTempC = snapshot.acTargetTempC,
            latitude = coords?.first,
            longitude = coords?.second,
            workDestination = prefs.geminiLiveWorkDestination,
            homeDestination = prefs.geminiLiveHomeDestination,
            hotTempThresholdC = (prefs.hotDayTempThresholdC - 1).coerceIn(24, 30),
            veryHotTempThresholdC = prefs.hotDayTempThresholdC.coerceAtLeast(31)
        )
    }

    @SuppressLint("MissingPermission")
    fun readLastKnownLocation(context: Context): Pair<Double, Double>? {
        val hasFine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers = buildList {
            if (hasFine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        val best: Location? = providers.mapNotNull { provider ->
            runCatching { lm.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }

        return best?.let { it.latitude to it.longitude }
    }

    private fun dayNamePt(dayOfWeek: Int): String = when (dayOfWeek) {
        Calendar.SUNDAY -> "domingo"
        Calendar.MONDAY -> "segunda-feira"
        Calendar.TUESDAY -> "terça-feira"
        Calendar.WEDNESDAY -> "quarta-feira"
        Calendar.THURSDAY -> "quinta-feira"
        Calendar.FRIDAY -> "sexta-feira"
        Calendar.SATURDAY -> "sábado"
        else -> "hoje"
    }
}
