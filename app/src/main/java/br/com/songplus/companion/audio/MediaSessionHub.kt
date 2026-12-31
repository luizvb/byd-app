package br.com.songplus.companion.audio

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import br.com.songplus.companion.service.WazeNotificationListenerService
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NowPlayingState(
    val packageName: String = "",
    val appLabel: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val artwork: Bitmap? = null,
    val isPlaying: Boolean = false,
    val playbackState: Int = PlaybackState.STATE_NONE,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playbackSpeed: Float = 1f,
    val lastPositionUpdateRealtimeMs: Long = 0L,
    val hasRealSession: Boolean = false
) {
    /**
     * Smoothly interpolates the playback position between controller callbacks without polling.
     */
    fun estimatedPositionMs(nowRealtimeMs: Long = SystemClock.elapsedRealtime()): Long {
        if (!hasRealSession || durationMs <= 0L) return positionMs.coerceAtLeast(0L)
        if (!isPlaying || lastPositionUpdateRealtimeMs <= 0L) return positionMs.coerceIn(0L, durationMs)
        val elapsed = (nowRealtimeMs - lastPositionUpdateRealtimeMs).coerceAtLeast(0L)
        val speed = if (playbackSpeed > 0f && playbackSpeed.isFinite()) playbackSpeed else 1f
        return (positionMs + (elapsed * speed).toLong()).coerceIn(0L, durationMs)
    }
}

/**
 * Unified media controller hub reusing [WazeNotificationListenerService]'s already-granted
 * notification listener permission to read real active `MediaSession` metadata and send
 * targeted transport controls (Spotify, YouTube ReVanced/RVX/Morphe, YT Music, etc.).
 *
 * Gracefully falls back to [AudioManager.isMusicActive] and `dispatchMediaKeyEvent` if
 * notification access is unavailable or a stock player does not publish a `MediaSession`.
 */
class MediaSessionHub(
    context: Context
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val sessionManager = appContext.getSystemService(MediaSessionManager::class.java)
    private val listenerComponent = ComponentName(appContext, WazeNotificationListenerService::class.java)

    private val lock = Any()
    private var started = false
    private var activeController: MediaController? = null

    private val _nowPlaying = MutableStateFlow(NowPlayingState())
    val nowPlaying: StateFlow<NowPlayingState> = _nowPlaying.asStateFlow()

    val activeMediaPackage: String?
        get() = _nowPlaying.value.packageName.takeIf { it.isNotBlank() }

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        handleActiveSessionsChanged(controllers.orEmpty())
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            publishFromController(activeController)
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishFromController(activeController)
        }

        override fun onSessionDestroyed() {
            refresh()
        }
    }

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        runCatching {
            sessionManager?.addOnActiveSessionsChangedListener(
                sessionsChangedListener,
                listenerComponent,
                mainHandler
            )
        }
        refresh()
    }

    fun stop() {
        synchronized(lock) {
            if (!started) return
            started = false
            detachControllerLocked()
        }
        runCatching {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
    }

    fun refresh() {
        val controllers = runCatching {
            sessionManager?.getActiveSessions(listenerComponent)
        }.getOrNull()
        if (controllers != null) {
            handleActiveSessionsChanged(controllers)
        } else {
            publishFallbackState()
        }
    }

    fun playPause() {
        val ctrl = synchronized(lock) { activeController }
        if (ctrl != null) {
            val state = ctrl.playbackState?.state ?: PlaybackState.STATE_NONE
            val handled = runCatching {
                if (isPlayingState(state)) ctrl.transportControls.pause()
                else ctrl.transportControls.play()
                true
            }.getOrDefault(false)
            if (handled) return
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    }

    fun next() {
        val ctrl = synchronized(lock) { activeController }
        if (ctrl != null) {
            val handled = runCatching {
                ctrl.transportControls.skipToNext()
                true
            }.getOrDefault(false)
            if (handled) return
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
    }

    fun previous() {
        val ctrl = synchronized(lock) { activeController }
        if (ctrl != null) {
            val handled = runCatching {
                ctrl.transportControls.skipToPrevious()
                true
            }.getOrDefault(false)
            if (handled) return
        }
        dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
    }

    fun seekTo(positionMs: Long) {
        val ctrl = synchronized(lock) { activeController } ?: return
        runCatching { ctrl.transportControls.seekTo(positionMs.coerceAtLeast(0L)) }
    }

    private fun handleActiveSessionsChanged(controllers: List<MediaController>) {
        val preferred = selectBestController(controllers)
        synchronized(lock) {
            val current = activeController
            val sameSession = current?.sessionToken == preferred?.sessionToken
            if (!sameSession) {
                detachControllerLocked()
                activeController = preferred
                if (preferred != null) {
                    runCatching { preferred.registerCallback(controllerCallback, mainHandler) }
                }
            }
        }
        if (preferred != null) {
            publishFromController(preferred)
        } else {
            publishFallbackState()
        }
    }

    private fun selectBestController(controllers: List<MediaController>): MediaController? {
        if (controllers.isEmpty()) return null
        val filtered = controllers.filterNot {
            val pkg = it.packageName.orEmpty().lowercase(Locale.ROOT)
            pkg == appContext.packageName.lowercase(Locale.ROOT) || pkg in IGNORED_PACKAGES
        }
        val pool = if (filtered.isNotEmpty()) filtered else controllers
        return pool.maxByOrNull { controllerScore(it) }
    }

    private fun controllerScore(controller: MediaController): Int {
        val state = controller.playbackState?.state ?: PlaybackState.STATE_NONE
        var score = when (state) {
            PlaybackState.STATE_PLAYING -> 100
            PlaybackState.STATE_BUFFERING,
            PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING -> 80
            PlaybackState.STATE_PAUSED -> 50
            PlaybackState.STATE_STOPPED -> 20
            else -> 0
        }
        val meta = controller.metadata
        if (!meta?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()) score += 15
        if (!controller.packageName.isNullOrBlank() && controller.packageName !in IGNORED_PACKAGES) {
            score += 10
        }
        return score
    }

    private fun publishFromController(controller: MediaController?) {
        if (controller == null) {
            publishFallbackState()
            return
        }
        val pkg = controller.packageName.orEmpty()
        val meta = runCatching { controller.metadata }.getOrNull()
        val state = runCatching { controller.playbackState }.getOrNull()
        val stateCode = state?.state ?: PlaybackState.STATE_NONE
        val playing = isPlayingState(stateCode) || (state == null && audioManager?.isMusicActive == true)

        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: ""
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: ""
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        val artwork = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val position = state?.position?.coerceAtLeast(0L) ?: 0L
        val speed = state?.playbackSpeed ?: 1f
        val updatedAt = state?.lastPositionUpdateTime?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()

        _nowPlaying.value = NowPlayingState(
            packageName = pkg,
            appLabel = friendlyAppLabel(pkg),
            title = title,
            artist = artist,
            album = album,
            artwork = artwork,
            isPlaying = playing,
            playbackState = stateCode,
            positionMs = position,
            durationMs = duration,
            playbackSpeed = speed,
            lastPositionUpdateRealtimeMs = updatedAt,
            hasRealSession = true
        )
    }

    private fun publishFallbackState() {
        val active = runCatching { audioManager?.isMusicActive == true }.getOrDefault(false)
        _nowPlaying.value = NowPlayingState(
            isPlaying = active,
            playbackState = if (active) PlaybackState.STATE_PLAYING else PlaybackState.STATE_NONE,
            hasRealSession = false
        )
    }

    private fun detachControllerLocked() {
        activeController?.let { ctrl ->
            runCatching { ctrl.unregisterCallback(controllerCallback) }
        }
        activeController = null
    }

    private fun dispatchMediaKey(keyCode: Int) {
        val am = audioManager ?: return
        runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    companion object {
        private val IGNORED_PACKAGES = setOf(
            "com.waze",
            "com.google.android.apps.maps",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.server.telecom",
            "com.byd.btphone"
        )

        fun isPlayingState(state: Int): Boolean =
            state == PlaybackState.STATE_PLAYING ||
                state == PlaybackState.STATE_BUFFERING ||
                state == PlaybackState.STATE_FAST_FORWARDING ||
                state == PlaybackState.STATE_REWINDING

        fun friendlyAppLabel(packageName: String): String {
            val lower = packageName.trim().lowercase(Locale.ROOT)
            return when {
                lower == "com.spotify.music" -> "Spotify"
                lower == "app.revanced.android.youtube" -> "YouTube ReVanced"
                lower == "app.rvx.android.youtube" -> "YouTube RVX"
                lower == "app.morphe.android.youtube" -> "YouTube Morphe"
                lower == "app.revanced.android.apps.youtube.music" -> "YT Music ReVanced"
                lower == "app.rvx.android.apps.youtube.music" -> "YT Music RVX"
                lower == "app.morphe.android.apps.youtube.music" -> "YT Music Morphe"
                lower == "com.google.android.apps.youtube.music" -> "YT Music"
                lower == "com.google.android.youtube" -> "YouTube"
                lower == "org.schabi.newpipe" -> "NewPipe"
                lower == "com.github.libretube" -> "LibreTube"
                lower.contains("spotify") -> "Spotify"
                lower.contains("deezer") -> "Deezer"
                lower.contains("tidal") -> "TIDAL"
                lower.contains("music") -> "Música"
                lower.contains("radio") -> "Rádio"
                lower.isBlank() -> ""
                else -> packageName.substringAfterLast('.').replaceFirstChar { it.uppercase(Locale.ROOT) }
            }
        }
    }
}
