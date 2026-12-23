package br.com.songplus.mobile.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.MobilePrefs

data class AlertEvent(
    val id: Int,
    val title: String,
    val message: String
)

/**
 * Pure JVM evaluator for transition-based mobile notifications.
 */
object AlertEvaluator {
    fun evaluate(
        previous: CarSyncBundle?,
        current: CarSyncBundle,
        lowBatteryEnabled: Boolean,
        lowBatteryThreshold: Int,
        chargeCompleteEnabled: Boolean,
        sentryEnabled: Boolean
    ): List<AlertEvent> {
        val events = mutableListOf<AlertEvent>()
        val prevStatus = previous?.status
        val curStatus = current.status

        if (lowBatteryEnabled && curStatus.socPercent <= lowBatteryThreshold) {
            val wasAbove = prevStatus == null || prevStatus.socPercent > lowBatteryThreshold
            if (wasAbove) {
                events.add(
                    AlertEvent(
                        id = 2001,
                        title = "Bateria baixa (${curStatus.socPercent}%)",
                        message = "Autonomia EV restante: ${curStatus.evRangeKm} km. Total: ${curStatus.totalRangeKm} km."
                    )
                )
            }
        }

        if (chargeCompleteEnabled && curStatus.isCharging && curStatus.socPercent >= 95) {
            val wasNotNearFull = prevStatus == null || !prevStatus.isCharging || prevStatus.socPercent < 95
            if (wasNotNearFull) {
                events.add(
                    AlertEvent(
                        id = 2002,
                        title = "Recarga quase concluída (${curStatus.socPercent}%)",
                        message = "Seu BYD Song Plus atingiu ${curStatus.socPercent}% de bateria."
                    )
                )
            }
        }

        if (sentryEnabled && previous != null) {
            val prevSentryCount = previous.clips.count { it.isSentry }
            val curSentryCount = current.clips.count { it.isSentry }
            if (curSentryCount > prevSentryCount) {
                events.add(
                    AlertEvent(
                        id = 2003,
                        title = "Novo evento Sentinela",
                        message = "${curSentryCount - prevSentryCount} novo(s) clipe(s) salvo(s) pela câmera do carro."
                    )
                )
            }
        }

        return events
    }
}

class VehicleAlertNotifier(private val context: Context, private val prefs: MobilePrefs) {

    companion object {
        private const val CHANNEL_ID = "songplus_mobile_alerts"
    }

    init {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Alertas do Veículo",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Bateria baixa, carga completa e eventos do Modo Sentinela."
        }
        mgr?.createNotificationChannel(channel)
    }

    fun checkAndNotify(previous: CarSyncBundle?, current: CarSyncBundle) {
        val events = AlertEvaluator.evaluate(
            previous = previous,
            current = current,
            lowBatteryEnabled = prefs.alertLowBatteryEnabled,
            lowBatteryThreshold = prefs.alertLowBatteryThreshold,
            chargeCompleteEnabled = prefs.alertChargeCompleteEnabled,
            sentryEnabled = prefs.alertSentryEnabled
        )
        if (events.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = NotificationManagerCompat.from(context)
        events.forEach { ev ->
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(ev.title)
                .setContentText(ev.message)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            nm.notify(ev.id, notif)
        }
    }
}
