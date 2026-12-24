package br.com.songplus.mobile.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

/**
 * Generates realistic BYD Song Plus DM-i 2024 telemetry, autonomy history, trips, charges,
 * GPS routes, cameras, and clips so the mobile app is immediately explorable before pairing.
 */
object DemoDataFactory {

    fun buildInitialBundle(nowMs: Long = System.currentTimeMillis()): CarSyncBundle {
        val hourMs = 3_600_000L
        val samples = (23 downTo 0).map { hoursAgo ->
            val ts = nowMs - hoursAgo * hourMs
            val wave = sin((23 - hoursAgo) * 0.45)
            val soc = when {
                hoursAgo >= 16 -> 84 - (23 - hoursAgo) * 4
                hoursAgo >= 10 -> 42 + (16 - hoursAgo) * 9 // AC home charge
                else -> (92 - (10 - hoursAgo) * 2 + (wave * 2).toInt()).coerceIn(68, 95)
            }.coerceIn(22, 98)
            val evKm = (soc * 0.68f).toInt()
            val fuelPct = (92 - (23 - hoursAgo) / 5).coerceIn(80, 96)
            val fuelKm = (fuelPct * 9.3f).toInt()
            val charging = hoursAgo in 10..15
            AutonomySample(
                timestampMs = ts,
                socPercent = soc,
                socExactPercent = soc + 0.4f,
                evRangeKm = evKm,
                fuelRangeKm = fuelKm,
                fuelPercent = fuelPct,
                totalRangeKm = evKm + fuelKm,
                battery12vVolts = if (charging) 14.1f else 13.7f - (if (hoursAgo % 3 == 0) 0.1f else 0f),
                powerKw = if (charging) -3.3f else (wave * 8.0).toFloat(),
                instantKmPerL = (20.0 + wave * 2.5).toFloat(),
                avg50KmPerL = (21.2 + wave * 1.1).toFloat(),
                consumptionKwhPer100 = (13.8 - wave * 0.9).toFloat(),
                outsideTempC = (25 + (sin(hoursAgo * 0.3) * 4).toInt()),
                gear = if (hoursAgo in listOf(18, 17, 6, 3)) "D" else "P",
                isCharging = charging,
                chargingPowerKw = if (charging) 3.3f else 0f,
                evHevMode = if (soc >= 45) "EV" else "HEV",
                driveMode = "Eco"
            )
        }

        val trips = listOf(
            TripItem("t1", nowMs - 2 * hourMs, nowMs - 2 * hourMs + 28 * 60_000L, 18.4f, 28, 2.5f, 0.0f, 2.13f, 0.0f, 7.63f, "AUTO_GEAR", 81, 76, null, "Eco", "EV"),
            TripItem("t2", nowMs - 6 * hourMs, nowMs - 6 * hourMs + 42 * 60_000L, 36.2f, 42, 3.1f, 0.95f, 2.64f, 5.80f, 10.76f, "AUTO_GEAR", 91, 81, 38.1f, "Eco", "HEV"),
            TripItem("t3", nowMs - 20 * hourMs, nowMs - 20 * hourMs + 35 * 60_000L, 24.8f, 35, 3.4f, 0.25f, 2.89f, 1.53f, 8.74f, "AUTO_GEAR", 66, 48, 99.2f, "Normal", "EV"),
            TripItem("t4", nowMs - 44 * hourMs, nowMs - 44 * hourMs + 61 * 60_000L, 54.0f, 61, 4.2f, 2.10f, 3.57f, 12.81f, 12.26f, "AUTO_GEAR", 78, 52, 25.7f, "Eco", "HEV"),
            TripItem("t5", nowMs - 70 * hourMs, nowMs - 70 * hourMs + 19 * 60_000L, 12.1f, 19, 1.7f, 0.0f, 1.45f, 0.0f, 4.97f, "MANUAL", 89, 80, null, "Eco", "EV")
        )

        val charges = listOf(
            ChargeItem("c1", nowMs - 11 * hourMs, "AC", 42, 92, 9.4f, 7.99f),
            ChargeItem("c2", nowMs - 38 * hourMs, "AC", 18, 100, 14.6f, 12.41f),
            ChargeItem("c3", nowMs - 90 * hourMs, "DC", 24, 80, 10.1f, 22.22f)
        )

        val totals = HistoryTotals(
            tripCount = trips.size,
            chargeCount = charges.size,
            totalDistanceKm = trips.sumOf { it.distanceKm.toDouble() }.toFloat(),
            totalElectricKwh = trips.sumOf { it.electricKwh.toDouble() }.toFloat(),
            totalFuelLiters = trips.sumOf { it.fuelLiters.toDouble() }.toFloat(),
            totalSavingsBrl = trips.sumOf { it.savingsVsGasBrl.toDouble() }.toFloat(),
            totalChargeCostBrl = charges.sumOf { it.costBrl.toDouble() }.toFloat(),
            totalChargeKwh = charges.sumOf { it.kwhAdded.toDouble() }.toFloat(),
            overallKmPerL = 22.4f,
            lastSohPercent = 97.4f
        )

        val routes = listOf(
            RouteSessionItem("demo-route-1", "Casa → Paulista (Demo)", nowMs - 6 * hourMs, nowMs - 6 * hourMs + 42 * 60_000L, 28, 36.2f, 2520, 184f, 7.8f, 51.7f, 24.1f, 13.4f),
            RouteSessionItem("demo-route-2", "Retorno Urbano (Demo)", nowMs - 2 * hourMs, nowMs - 2 * hourMs + 28 * 60_000L, 24, 18.4f, 1680, 96f, 5.2f, 39.4f, null, 13.6f)
        )

        val clips = listOf(
            ClipItem("SENTRY_20261223_184210_motion.mp4", "", 14_820_000L, nowMs - 45 * 60_000L, isSentry = true),
            ClipItem("SENTRY_20261223_141105_manual.mp4", "", 9_650_000L, nowMs - 4 * hourMs, isSentry = true),
            ClipItem("LOOP_20261223_193000_c0.mp4", "", 38_400_000L, nowMs - 15 * 60_000L, isSentry = false)
        )

        val cameras = CameraOverview(
            cameras = listOf(
                CameraDescriptorItem("0", "Externa / AVM", 1280, 720),
                CameraDescriptorItem("1", "Interna / Frontal", 640, 480)
            ),
            dashcamRecording = true,
            sentryArmed = true,
            cameraStatus = "Demo ao vivo · Câm 0 (1280×720)",
            clipsCount = clips.size,
            storageUsedBytes = clips.sumOf { it.sizeBytes },
            hasLiveSnapshot = true,
            snapshotTimestampMs = nowMs,
            snapshotCameraId = "0"
        )

        val status = VehicleStatus(
            gear = "P",
            isCharging = false,
            speedKmh = 0f,
            socPercent = 76,
            socExactPercent = 76.4f,
            evRangeKm = 52,
            fuelRangeKm = 815,
            fuelPercent = 88,
            totalRangeKm = 867,
            battery12vVolts = 13.8f,
            powerKw = 0f,
            consumptionKwhPer100 = 13.9f,
            instantFuelLPer100Km = 4.6f,
            instantKmPerL = 21.7f,
            avg50KmPerL = 21.4f,
            outsideTempC = 27,
            cabinTempC = 22,
            tpmsPsi = listOf(36, 36, 35, 36),
            doorsLocked = true,
            windowsState = "CLOSED",
            sunroofState = "CLOSED",
            acOn = false,
            acTargetTempC = 22,
            acPassengerTempC = 22,
            acFanLevel = 2,
            driveMode = "Eco",
            highRegen = true,
            evHevMode = "EV",
            laneAssistMode = "Manutencao",
            sentryArmed = true,
            dashcamRecording = true,
            telemetryLive = true,
            clipsCount = clips.size,
            lastActionStatus = "Modo Demo ativo · Explore os controles e conecte ao carro em Opções"
        )

        return CarSyncBundle(
            vehicleName = "BYD Song Plus DM-i 2024",
            syncedAtMs = nowMs,
            status = status,
            autonomySamples = samples,
            history = ConsumptionHistoryBundle(HistoryParameters(), totals, trips, charges),
            routes = routes,
            cameras = cameras,
            clips = clips,
            latestSnapshotJpeg = generateDemoCameraSnapshot(nowMs, "Câm 0 · Externa / AVM")
        )
    }

    fun demoRoutePoints(routeId: String, nowMs: Long = System.currentTimeMillis()): List<RoutePointItem> {
        val baseLat = if (routeId == "demo-route-2") -23.562 else -23.588
        val baseLon = if (routeId == "demo-route-2") -46.656 else -46.685
        val count = if (routeId == "demo-route-2") 24 else 28
        return List(count) { i ->
            val progress = i.toDouble() / (count - 1).coerceAtLeast(1)
            val lat = baseLat + progress * 0.026 + sin(progress * 5.0) * 0.002
            val lon = baseLon + progress * 0.030 + sin(progress * 3.2) * 0.0025
            val alt = 740.0 + sin(progress * 4.5) * 42.0 + progress * 35.0
            val slope = (sin(progress * 6.0) * 6.8).toFloat()
            val kw = (12.0 + slope * 4.2).toFloat()
            val speed = (38.0 + sin(progress * 3.5) * 28.0).coerceAtLeast(12.0).toFloat()
            val soc = (90f - (progress * 11f).toFloat()).coerceIn(10f, 100f)
            RoutePointItem(
                timestampMs = nowMs - (count - i) * 60_000L,
                latitude = lat,
                longitude = lon,
                altitudeM = alt,
                speedKmh = speed,
                slopePercent = slope,
                powerKw = kw,
                socExactPercent = soc,
                kmPerL = if (routeId == "demo-route-2") null else (22f - slope * 1.1f).coerceIn(8f, 40f),
                elecKwhPer100Km = (14f + slope * 1.3f).coerceIn(-12f, 34f)
            )
        }
    }

    /**
     * Synthesizes a clean HUD dashcam JPEG frame via Android Canvas so the Cameras tab
     * previews realistically even before connecting to the car.
     */
    fun generateDemoCameraSnapshot(timestampMs: Long = System.currentTimeMillis(), camLabel: String = "Câm 0 · AVM"): ByteArray? =
        runCatching {
            val w = 640
            val h = 360
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)

            // Night sky gradient
            val bgPaint = Paint().apply {
                shader = LinearGradient(
                    0f, 0f, 0f, h.toFloat(),
                    Color.parseColor("#0B1628"),
                    Color.parseColor("#182230"),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

            // Ground / garage floor
            val floorPaint = Paint().apply {
                shader = LinearGradient(
                    0f, h * 0.56f, 0f, h.toFloat(),
                    Color.parseColor("#111827"),
                    Color.parseColor("#0B0E13"),
                    Shader.TileMode.CLAMP
                )
            }
            canvas.drawRect(0f, h * 0.56f, w.toFloat(), h.toFloat(), floorPaint)

            // Perspective lane guides
            val lanePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#4400D4FF")
                strokeWidth = 3f
            }
            canvas.drawLine(w * 0.42f, h * 0.58f, w * 0.10f, h.toFloat(), lanePaint)
            canvas.drawLine(w * 0.58f, h * 0.58f, w * 0.90f, h.toFloat(), lanePaint)
            canvas.drawLine(w * 0.28f, h * 0.72f, w * 0.72f, h * 0.72f, lanePaint)
            canvas.drawLine(w * 0.18f, h * 0.86f, w * 0.82f, h * 0.86f, lanePaint)

            // HUD horizon line
            val horizonPaint = Paint().apply {
                color = Color.parseColor("#33FFFFFF")
                strokeWidth = 1.5f
            }
            canvas.drawLine(0f, h * 0.56f, w.toFloat(), h * 0.56f, horizonPaint)

            // Top badge
            val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#B3070B12") }
            canvas.drawRoundRect(16f, 16f, 290f, 54f, 10f, 10f, badgePaint)
            val recPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F43F5E") }
            canvas.drawCircle(36f, 35f, 6f, recPaint)

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#E1E2E9")
                textSize = 16f
            }
            canvas.drawText("DEMO · $camLabel", 50f, 41f, textPaint)

            val stamp = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("pt", "BR")).format(Date(timestampMs))
            val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#A9ABB2")
                textSize = 15f
                textAlign = Paint.Align.RIGHT
            }
            canvas.drawText(stamp, w - 20f, 40f, subPaint)

            val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#88E2E8F0")
                textSize = 15f
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("Prévia simulada — conecte ao carro para ver a câmera real", w / 2f, h - 22f, centerPaint)

            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 78, out)
            bmp.recycle()
            out.toByteArray()
        }.getOrNull()
}
