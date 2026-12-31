package br.com.songplus.mobile.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.MobilePrefs
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class AlertEvent(
    val id: Int,
    val title: String,
    val message: String,
    val typeKey: String = "generic"
)

/**
 * Pure JVM evaluator for transition-based mobile notifications with anti-flapping cooldown.
 */
object AlertEvaluator {
    const val DEFAULT_COOLDOWN_MS = 10 * 60_000L
    const val ID_LOW_BATTERY = 2001
    const val ID_CHARGE_COMPLETE = 2002
    const val ID_PROTECTED_CLIP = 2003

    fun evaluate(
        previous: CarSyncBundle?,
        current: CarSyncBundle,
        lowBatteryEnabled: Boolean,
        lowBatteryThreshold: Int,
        chargeCompleteEnabled: Boolean,
        sentryEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        lastAlertAtMs: Map<Int, Long> = emptyMap(),
        cooldownMs: Long = DEFAULT_COOLDOWN_MS
    ): List<AlertEvent> {
        val events = mutableListOf<AlertEvent>()
        val prevStatus = previous?.status
        val curStatus = current.status

        fun canEmit(eventId: Int): Boolean {
            val prevAt = lastAlertAtMs[eventId] ?: return true
            return cooldownMs <= 0L || (nowMs - prevAt) >= cooldownMs
        }

        if (lowBatteryEnabled && curStatus.socPercent <= lowBatteryThreshold) {
            val wasAbove = prevStatus == null || prevStatus.socPercent > lowBatteryThreshold
            if (wasAbove && canEmit(ID_LOW_BATTERY)) {
                events.add(
                    AlertEvent(
                        id = ID_LOW_BATTERY,
                        title = "Bateria baixa (${curStatus.socPercent}%)",
                        message = "Autonomia EV restante: ${curStatus.evRangeKm} km. Total: ${curStatus.totalRangeKm} km.",
                        typeKey = "low_battery"
                    )
                )
            }
        }

        if (chargeCompleteEnabled && curStatus.isCharging && curStatus.socPercent >= 95) {
            val wasNotNearFull = prevStatus == null || !prevStatus.isCharging || prevStatus.socPercent < 95
            if (wasNotNearFull && canEmit(ID_CHARGE_COMPLETE)) {
                events.add(
                    AlertEvent(
                        id = ID_CHARGE_COMPLETE,
                        title = "Recarga quase concluída (${curStatus.socPercent}%)",
                        message = "Seu BYD Song Plus atingiu ${curStatus.socPercent}% de bateria.",
                        typeKey = "charge_complete"
                    )
                )
            }
        }

        if (sentryEnabled && previous != null) {
            val prevProtectedCount = previous.clips.count { it.isSentry }
            val curProtectedCount = current.clips.count { it.isSentry }
            if (curProtectedCount > prevProtectedCount && canEmit(ID_PROTECTED_CLIP)) {
                events.add(
                    AlertEvent(
                        id = ID_PROTECTED_CLIP,
                        title = "Novo evento Sentinela / Clipe protegido",
                        message = "${curProtectedCount - prevProtectedCount} novo(s) clipe(s) protegido(s) salvo(s) pela câmera do carro.",
                        typeKey = "protected_clip"
                    )
                )
            }
        }

        return events
    }
}

class VehicleAlertNotifier(private val context: Context, private val prefs: MobilePrefs) {

    private val lastAlertAtMs = ConcurrentHashMap<Int, Long>()
    private val clipNotifSeq = AtomicInteger(0)

    companion object {
        private const val CHANNEL_ID = "songplus_mobile_alerts"
        private const val MAX_CLIP_NOTIF_SLOTS = 20
    }

    init {
        val mgr = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Alertas do Veículo",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Bateria baixa, recarga AC quase completa e novos clipes protegidos."
        }
        mgr?.createNotificationChannel(channel)
    }

    fun checkAndNotify(
        previous: CarSyncBundle?,
        current: CarSyncBundle,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val events = AlertEvaluator.evaluate(
            previous = previous,
            current = current,
            lowBatteryEnabled = prefs.alertLowBatteryEnabled,
            lowBatteryThreshold = prefs.alertLowBatteryThreshold,
            chargeCompleteEnabled = prefs.alertChargeCompleteEnabled,
            sentryEnabled = prefs.alertSentryEnabled,
            nowMs = nowMs,
            lastAlertAtMs = lastAlertAtMs
        )
        if (events.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val nm = NotificationManagerCompat.from(context)
        events.forEach { ev ->
            lastAlertAtMs[ev.id] = nowMs
            val notifId = if (ev.id == AlertEvaluator.ID_PROTECTED_CLIP) {
                AlertEvaluator.ID_PROTECTED_CLIP + (clipNotifSeq.getAndIncrement() % MAX_CLIP_NOTIF_SLOTS)
            } else {
                ev.id
            }
            val pendingIntent = launchIntent?.let { intent ->
                intent.putExtra("alert_type", ev.typeKey)
                val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                PendingIntent.getActivity(context, notifId, intent, piFlags)
            }
            val smallIcon = when (ev.id) {
                AlertEvaluator.ID_LOW_BATTERY -> android.R.drawable.ic_dialog_alert
                else -> android.R.drawable.ic_menu_directions
            }
            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(smallIcon)
                .setContentTitle(ev.title)
                .setContentText(ev.message)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
                .build()
            nm.notify(notifId, notif)
        }
    }
}
