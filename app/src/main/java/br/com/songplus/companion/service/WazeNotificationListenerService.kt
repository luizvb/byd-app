package br.com.songplus.companion.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Passive listener that ONLY inspects ongoing notifications from Waze (`com.waze`) so
 * Gemini Live Proactive Mode keeps ETA, distance, and destination fresh even when Waze
 * is in the background behind the Cockpit or another app.
 *
 * Non-Waze notifications are ignored immediately without reading their contents.
 */
class WazeNotificationListenerService : NotificationListenerService() {

    companion object {
        const val WAZE_PACKAGE = "com.waze"
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WAZE_PACKAGE) return
        extractAndPublish(sbn.notification)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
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
        listOf(
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_INFO_TEXT,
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
