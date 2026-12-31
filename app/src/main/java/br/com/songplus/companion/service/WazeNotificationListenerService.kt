package br.com.songplus.companion.service

import android.app.Notification
import android.content.Intent
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import androidx.core.content.ContextCompat
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.launcher.BydAutoStartManager
import br.com.songplus.companion.launcher.OfficialHomeManager

/**
 * Passive listener that ONLY inspects ongoing notifications from Waze (`com.waze`) so
 * Gemini Live Proactive Mode keeps ETA, distance, and destination fresh even when Waze
 * is in the background behind the Cockpit or another app.
 *
 * Also doubles as a DiLink 3.0 QuickBoot anchor: when Android binds enabled notification
 * listeners at boot (bypassing `BroadcastQueue` QuickBoot broadcast blocks), it brings
 * [CompanionService] back up automatically. Non-Waze notifications are ignored immediately
 * without reading their contents.
 */
class WazeNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "SongPlusBoot"
        const val WAZE_PACKAGE = "com.waze"
        private const val EARLY_BOOT_WINDOW_MS = 180_000L

        internal fun resolveAnchorServiceAction(
            prefs: AppPrefs,
            elapsedRealtimeMs: Long
        ): String? {
            if (!BydAutoStartManager.hasAnyBootFeatureEnabled(prefs)) return null
            val earlyBootWake = elapsedRealtimeMs in 0L..EARLY_BOOT_WINDOW_MS &&
                OfficialHomeManager.canAutoOpenCockpitNow(prefs) &&
                !prefs.autoLaunchSplitOnBoot
            return if (earlyBootWake) {
                CompanionService.ACTION_WAKE_ENSURE
            } else {
                CompanionService.ACTION_START
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WAZE_PACKAGE) return
        extractAndPublish(sbn.notification)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WAZE_PACKAGE) return
        WazeRouteMonitor.onNotificationCleared(debounceMs = 4_000L)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching {
            val prefs = AppPrefs(this)
            val action = resolveAnchorServiceAction(prefs, SystemClock.elapsedRealtime())
            if (action != null) {
                val intent = Intent(this, CompanionService::class.java).apply {
                    this.action = action
                }
                ContextCompat.startForegroundService(this, intent)
                Log.i(TAG, "NotificationListener anchor started CompanionService ($action)")
            }
        }.onFailure { err ->
            Log.w(TAG, "NotificationListener anchor failed to start CompanionService: ${err.message}")
        }
        runCatching {
            activeNotifications
                ?.firstOrNull { it.packageName == WAZE_PACKAGE }
                ?.notification
                ?.let { extractAndPublish(it) }
        }
    }

    private fun extractAndPublish(notification: Notification?) {
        val extras = notification?.extras ?: return
        val texts = mutableListOf<String>()
        // Prioritize summary fields (EXTRA_SUB_TEXT / EXTRA_INFO_TEXT / EXTRA_TEXT) ahead of turn-by-turn lines
        listOf(
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_INFO_TEXT,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_TITLE,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUMMARY_TEXT
        ).forEach { key ->
            extras.getCharSequence(key)?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        }
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { line ->
            line?.toString()?.takeIf { it.isNotBlank() }?.let { texts.add(it) }
        }
        if (texts.isNotEmpty()) {
            WazeRouteMonitor.updateFromTexts(
                texts = texts,
                source = WazeRouteInfo.SOURCE_NOTIFICATION
            )
        }
    }
}
