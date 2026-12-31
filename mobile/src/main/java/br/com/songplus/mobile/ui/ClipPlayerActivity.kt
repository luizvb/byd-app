package br.com.songplus.mobile.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import br.com.songplus.mobile.R
import br.com.songplus.mobile.data.ConnectionMode
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.databinding.ActivityClipPlayerBinding
import br.com.songplus.mobile.export.MobileExportManager
import br.com.songplus.mobile.net.CarRemoteClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class ClipPlayerActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {

    companion object {
        const val EXTRA_CLIP_PATH = "extra_clip_path"
        const val EXTRA_CLIP_NAME = "extra_clip_name"
        const val EXTRA_STREAM_URL = "extra_stream_url"

        private const val STATE_POS_MS = "state_pos_ms"
        private const val STATE_MUTED = "state_muted"
        private const val STATE_VOL = "state_vol"
        private const val STATE_FILL = "state_fill"
        private const val STATE_FULLSCREEN = "state_fullscreen"
        private const val AUTO_HIDE_MS = 4000L
        private const val PROGRESS_POLL_MS = 300L
    }

    private lateinit var binding: ActivityClipPlayerBinding
    private lateinit var exportManager: MobileExportManager
    private lateinit var prefs: MobilePrefs
    private lateinit var remoteClient: CarRemoteClient
    private lateinit var audioManager: AudioManager

    private var clipFile: File = File("")
    private var clipName: String = "clipe.mp4"
    private var streamUrl: String? = null
    private var usingStreamFallback: Boolean = false

    private var mediaPlayer: MediaPlayer? = null
    private var videoSurface: Surface? = null
    private var playerGen: Int = 0
    private var isPrepared: Boolean = false
    private var isPreparing: Boolean = false
    private var isSeekingByUser: Boolean = false
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var durationMs: Int = 0
    private var savedPositionMs: Int = 0
    private var isMuted: Boolean = false
    private var volumePercent: Int = 100
    private var hasAudioTrack: Boolean = true
    private var detectedMp4HasAudio: Boolean? = null
    private var isFillCrop: Boolean = false
    private var isFullscreen: Boolean = false
    private var controlsVisible: Boolean = true
    private var audioFocusRequest: AudioFocusRequest? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true && binding.clipErrorOverlay.visibility != View.VISIBLE) {
            setOverlaysVisible(false)
        }
    }
    private val progressRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (mp != null && isPrepared && !isSeekingByUser) {
                val pos = runCatching { mp.currentPosition }.getOrDefault(0).coerceAtLeast(0)
                val dur = durationMs.coerceAtLeast(1)
                binding.seekClipProgress.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
                binding.tvClipPosition.text = formatTimeMs(pos.toLong())
            }
            if (mp?.isPlaying == true) {
                uiHandler.postDelayed(this, PROGRESS_POLL_MS)
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            pausePlayback()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityClipPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        exportManager = MobileExportManager(this)
        prefs = MobilePrefs(this)
        remoteClient = CarRemoteClient(prefs)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        val path = intent.getStringExtra(EXTRA_CLIP_PATH).orEmpty()
        clipName = intent.getStringExtra(EXTRA_CLIP_NAME).orEmpty().ifBlank { "clipe.mp4" }
        streamUrl = intent.getStringExtra(EXTRA_STREAM_URL)?.takeIf { it.isNotBlank() }
        clipFile = File(path)

        if (savedInstanceState != null) {
            savedPositionMs = savedInstanceState.getInt(STATE_POS_MS, 0)
            isMuted = savedInstanceState.getBoolean(STATE_MUTED, false)
            volumePercent = savedInstanceState.getInt(STATE_VOL, 100)
            isFillCrop = savedInstanceState.getBoolean(STATE_FILL, false)
            isFullscreen = savedInstanceState.getBoolean(STATE_FULLSCREEN, false)
        }

        binding.tvClipPlayerTitle.text = clipName
        binding.seekClipProgress.max = 1000
        binding.seekClipVolume.progress = volumePercent

        setupControls()
        updateScaleUi()
        updateFullscreenUi()
        updateAudioUi()
        applyImmersiveMode(isFullscreen)

        binding.clipTextureView.isOpaque = false
        binding.clipTextureView.visibility = View.INVISIBLE
        binding.clipTextureView.surfaceTextureListener = this
        if (binding.clipTextureView.isAvailable) {
            binding.clipTextureView.surfaceTexture?.let {
                videoSurface = Surface(it)
                startPlaybackFlow()
            }
        } else {
            // Still validate right away so corrupt/missing files show an immediate error
            lifecycleScope.launch { validateAndUpdateHeaderMetadata() }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val pos = if (isPrepared) runCatching { mediaPlayer?.currentPosition ?: savedPositionMs }.getOrDefault(savedPositionMs) else savedPositionMs
        outState.putInt(STATE_POS_MS, pos)
        outState.putBoolean(STATE_MUTED, isMuted)
        outState.putInt(STATE_VOL, volumePercent)
        outState.putBoolean(STATE_FILL, isFillCrop)
        outState.putBoolean(STATE_FULLSCREEN, isFullscreen)
    }

    override fun onPause() {
        val mp = mediaPlayer
        if (mp != null && isPrepared) {
            savedPositionMs = runCatching { mp.currentPosition }.getOrDefault(savedPositionMs)
            if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                runCatching { mp.pause() }
            }
        }
        uiHandler.removeCallbacks(progressRunnable)
        uiHandler.removeCallbacks(autoHideRunnable)
        abandonAudioFocus()
        if (binding.clipErrorOverlay.visibility != View.VISIBLE) {
            setOverlaysVisible(true)
        }
        updatePlayPauseUi()
        super.onPause()
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        releasePlayer()
        videoSurface?.release()
        videoSurface = null
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        videoSurface?.release()
        videoSurface = Surface(surface)
        startPlaybackFlow()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        applyVideoScaleMatrix()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        releasePlayer()
        videoSurface?.release()
        videoSurface = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun setupControls() {
        binding.btnClipBack.setOnClickListener { finish() }
        binding.btnClipShare.setOnClickListener { shareCurrentClip() }
        binding.btnClipErrorShare.setOnClickListener { shareCurrentClip() }
        binding.btnClipExternal.setOnClickListener { openCurrentClipExternally() }
        binding.btnClipRetry.setOnClickListener { retryPlayback() }

        binding.clipTextureView.setOnClickListener {
            setOverlaysVisible(!controlsVisible)
            if (controlsVisible) scheduleAutoHide()
        }

        binding.btnClipPlayPause.setOnClickListener {
            togglePlayPause()
            scheduleAutoHide()
        }
        binding.btnClipRewind.setOnClickListener {
            seekBy(-10_000)
            scheduleAutoHide()
        }
        binding.btnClipForward.setOnClickListener {
            seekBy(10_000)
            scheduleAutoHide()
        }

        binding.btnClipScale.setOnClickListener {
            isFillCrop = !isFillCrop
            updateScaleUi()
            applyVideoScaleMatrix()
            scheduleAutoHide()
        }

        binding.btnClipFullscreen.setOnClickListener {
            isFullscreen = !isFullscreen
            requestedOrientation = if (isFullscreen) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            applyImmersiveMode(isFullscreen)
            updateFullscreenUi()
            scheduleAutoHide()
        }

        binding.btnClipMute.setOnClickListener {
            if (!hasAudioTrack) {
                toast("Este clipe foi gravado sem trilha de áudio.")
                return@setOnClickListener
            }
            isMuted = !isMuted
            if (!isMuted && volumePercent == 0) {
                volumePercent = 100
                binding.seekClipVolume.progress = 100
            }
            applyVolumeToPlayer()
            updateAudioUi()
            scheduleAutoHide()
        }

        binding.seekClipVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                volumePercent = progress.coerceIn(0, 100)
                isMuted = volumePercent == 0
                applyVolumeToPlayer()
                updateAudioUi()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                uiHandler.removeCallbacks(autoHideRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                scheduleAutoHide()
            }
        })

        binding.seekClipProgress.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || !isPrepared || durationMs <= 0) return
                val targetMs = (progress.toLong() * durationMs) / 1000L
                binding.tvClipPosition.text = formatTimeMs(targetMs)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeekingByUser = true
                uiHandler.removeCallbacks(autoHideRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeekingByUser = false
                val mp = mediaPlayer
                if (mp != null && isPrepared && durationMs > 0 && seekBar != null) {
                    val targetMs = ((seekBar.progress.toLong() * durationMs) / 1000L).toInt()
                    runCatching { mp.seekTo(targetMs) }
                    savedPositionMs = targetMs
                }
                scheduleAutoHide()
            }
        })
    }

    private suspend fun validateAndUpdateHeaderMetadata(): CarRemoteClient.Mp4CheckResult? {
        if (!clipFile.exists() || clipFile.length() == 0L) {
            if (streamUrl == null) {
                showError(
                    "Arquivo MP4 não encontrado ou vazio.\n" +
                        "Verifique a conexão com o carro e toque em Tentar novamente."
                )
            }
            return null
        }
        val check = withContext(Dispatchers.IO) {
            CarRemoteClient.validateMp4File(clipFile, requireMoovIfMdatPresent = true)
        }
        detectedMp4HasAudio = if (check.hasMoov) check.hasAudio else null
        updateMetadataSubtitle(check)
        if (!check.isPlayable && streamUrl == null) {
            showError(
                "Não foi possível abrir este vídeo:\n${check.reason.ifBlank { "Arquivo MP4 inválido ou corrompido." }}\n" +
                    "Toque em Tentar novamente para re-baixar ou use um player externo."
            )
        }
        return check
    }

    private fun startPlaybackFlow() {
        if (isPreparing) return
        hideError()
        binding.clipLoadingIndicator.visibility = View.VISIBLE

        lifecycleScope.launch {
            val remoteFallback = streamUrl ?: remoteClient.buildClipStreamUrl(clipName)
            if (usingStreamFallback && !remoteFallback.isNullOrBlank()) {
                prepareMediaPlayer(localFile = null, remoteUrl = remoteFallback)
                return@launch
            }
            if (!clipFile.exists() || clipFile.length() == 0L) {
                if (!streamUrl.isNullOrBlank()) {
                    usingStreamFallback = true
                    prepareMediaPlayer(localFile = null, remoteUrl = streamUrl)
                } else {
                    binding.clipLoadingIndicator.visibility = View.GONE
                    showError("Arquivo MP4 não encontrado ou vazio:\n${clipFile.name}")
                }
                return@launch
            }

            val check = withContext(Dispatchers.IO) {
                CarRemoteClient.validateMp4File(clipFile, requireMoovIfMdatPresent = true)
            }
            detectedMp4HasAudio = if (check.hasMoov) check.hasAudio else null
            updateMetadataSubtitle(check)
            if (!check.isPlayable) {
                binding.clipLoadingIndicator.visibility = View.GONE
                showError(
                    "Clipe inválido ou incompleto (${check.reason}).\n" +
                        "Toque em Tentar novamente para baixar outra cópia ou abra em um player externo."
                )
                return@launch
            }
            prepareMediaPlayer(localFile = clipFile, remoteUrl = null)
        }
    }

    private fun prepareMediaPlayer(localFile: File?, remoteUrl: String?) {
        val surface = videoSurface ?: return
        releasePlayer()
        val gen = ++playerGen
        isPrepared = false
        isPreparing = true
        binding.clipLoadingIndicator.visibility = View.VISIBLE
        binding.clipTextureView.visibility = View.VISIBLE

        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setSurface(surface)
            if (localFile != null) {
                try {
                    FileInputStream(localFile).use { fis ->
                        mp.setDataSource(fis.fd)
                    }
                } catch (_: Exception) {
                    val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", localFile)
                    mp.setDataSource(this, uri)
                }
            } else if (!remoteUrl.isNullOrBlank()) {
                val (cleanUrl, headers) = buildAuthenticatedStreamRequest(remoteUrl)
                mp.setDataSource(this, Uri.parse(cleanUrl), headers)
            } else {
                throw IllegalStateException("Nenhuma fonte de vídeo disponível.")
            }

            mp.setOnVideoSizeChangedListener { _, w, h ->
                if (gen != playerGen) return@setOnVideoSizeChangedListener
                if (w > 0 && h > 0) {
                    videoWidth = w
                    videoHeight = h
                    applyVideoScaleMatrix()
                    updateMetadataSubtitle(null)
                }
            }

            mp.setOnPreparedListener { preparedPlayer ->
                if (gen != playerGen) return@setOnPreparedListener
                isPreparing = false
                isPrepared = true
                binding.clipLoadingIndicator.visibility = View.GONE
                binding.clipTextureView.visibility = View.VISIBLE
                durationMs = runCatching { preparedPlayer.duration }.getOrDefault(0).coerceAtLeast(0)
                videoWidth = runCatching { preparedPlayer.videoWidth }.getOrDefault(0)
                videoHeight = runCatching { preparedPlayer.videoHeight }.getOrDefault(0)
                binding.tvClipDuration.text = formatTimeMs(durationMs.toLong())

                hasAudioTrack = detectAudioTrack(preparedPlayer)
                applyVolumeToPlayer()
                updateAudioUi()
                updateMetadataSubtitle(null)
                applyVideoScaleMatrix()

                if (savedPositionMs in 1 until durationMs) {
                    runCatching { preparedPlayer.seekTo(savedPositionMs) }
                }
                if (hasAudioTrack) {
                    requestAudioFocus()
                }
                runCatching { preparedPlayer.start() }
                updatePlayPauseUi()
                startProgressPolling()
                scheduleAutoHide()
            }

            mp.setOnCompletionListener {
                if (gen != playerGen) return@setOnCompletionListener
                savedPositionMs = 0
                binding.seekClipProgress.progress = 1000
                binding.tvClipPosition.text = formatTimeMs(durationMs.toLong())
                uiHandler.removeCallbacks(progressRunnable)
                setOverlaysVisible(true)
                updatePlayPauseUi()
            }

            mp.setOnInfoListener { _, what, _ ->
                if (gen != playerGen) return@setOnInfoListener false
                when (what) {
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> binding.clipLoadingIndicator.visibility = View.VISIBLE
                    MediaPlayer.MEDIA_INFO_BUFFERING_END,
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        binding.clipLoadingIndicator.visibility = View.GONE
                        binding.clipTextureView.visibility = View.VISIBLE
                    }
                }
                false
            }

            mp.setOnErrorListener { _, what, extra ->
                if (gen != playerGen) return@setOnErrorListener true
                isPreparing = false
                isPrepared = false
                binding.clipLoadingIndicator.visibility = View.GONE
                uiHandler.removeCallbacks(progressRunnable)
                val diag = describeMediaError(what, extra)
                showError("Não foi possível reproduzir este vídeo.\n$diag\nUse Tentar novamente ou Player externo.", metaLabel = "Erro de reprodução")
                true
            }

            mp.prepareAsync()
        } catch (e: Exception) {
            if (gen != playerGen) return
            isPreparing = false
            isPrepared = false
            binding.clipLoadingIndicator.visibility = View.GONE
            releasePlayer()
            showError("Falha ao abrir vídeo:\n${e.message ?: "erro desconhecido"}\nTente novamente ou use um player externo.", metaLabel = "Falha ao abrir")
        }
    }

    private fun detectAudioTrack(mp: MediaPlayer): Boolean {
        val fromTracks = runCatching {
            mp.trackInfo.any { it.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO }
        }.getOrNull()
        if (fromTracks == true) return true
        return detectedMp4HasAudio ?: (fromTracks ?: false)
    }

    private fun retryPlayback() {
        hideError()
        val canRedownload = prefs.connectionMode == ConnectionMode.DIRECT_HTTP && clipName.isNotBlank() && clipFile.path.isNotBlank()
        binding.clipLoadingIndicator.visibility = View.VISIBLE
        lifecycleScope.launch {
            val needsRedownload = withContext(Dispatchers.IO) {
                !clipFile.exists() || clipFile.length() == 0L ||
                    !CarRemoteClient.validateMp4File(clipFile, requireMoovIfMdatPresent = true).isPlayable
            }
            if (canRedownload && needsRedownload) {
                val res = remoteClient.downloadClip(clipName, clipFile)
                res.fold(
                    onSuccess = {
                        usingStreamFallback = false
                        startPlaybackFlow()
                    },
                    onFailure = { err ->
                        val fallbackUrl = remoteClient.buildClipStreamUrl(clipName)
                        if (!fallbackUrl.isNullOrBlank()) {
                            usingStreamFallback = true
                            streamUrl = fallbackUrl
                            startPlaybackFlow()
                        } else {
                            binding.clipLoadingIndicator.visibility = View.GONE
                            showError("Falha ao baixar novamente:\n${err.message}")
                        }
                    }
                )
            } else {
                startPlaybackFlow()
            }
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        if (runCatching { mp.isPlaying }.getOrDefault(false)) {
            pausePlayback()
        } else {
            requestAudioFocus()
            runCatching { mp.start() }
            startProgressPolling()
            updatePlayPauseUi()
        }
    }

    private fun pausePlayback() {
        val mp = mediaPlayer
        if (mp != null && isPrepared && runCatching { mp.isPlaying }.getOrDefault(false)) {
            runCatching { mp.pause() }
        }
        uiHandler.removeCallbacks(progressRunnable)
        updatePlayPauseUi()
    }

    private fun seekBy(deltaMs: Int) {
        val mp = mediaPlayer ?: return
        if (!isPrepared || durationMs <= 0) return
        val cur = runCatching { mp.currentPosition }.getOrDefault(0)
        val target = (cur + deltaMs).coerceIn(0, durationMs)
        runCatching { mp.seekTo(target) }
        savedPositionMs = target
        binding.tvClipPosition.text = formatTimeMs(target.toLong())
        binding.seekClipProgress.progress = ((target * 1000L) / durationMs).toInt().coerceIn(0, 1000)
    }

    private fun applyVolumeToPlayer() {
        val mp = mediaPlayer ?: return
        val vol = if (isMuted || !hasAudioTrack) 0f else (volumePercent / 100f).coerceIn(0f, 1f)
        runCatching { mp.setVolume(vol, vol) }
    }

    private fun updateAudioUi() {
        when {
            !hasAudioTrack -> {
                binding.btnClipMute.text = getString(R.string.clip_audio_none)
                binding.btnClipMute.setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                binding.seekClipVolume.isEnabled = false
                binding.seekClipVolume.alpha = 0.4f
            }
            isMuted -> {
                binding.btnClipMute.text = getString(R.string.clip_audio_muted)
                binding.btnClipMute.setTextColor(ObsidianTokens.SECONDARY)
                binding.seekClipVolume.isEnabled = true
                binding.seekClipVolume.alpha = 0.65f
                binding.seekClipVolume.progress = 0
            }
            else -> {
                binding.btnClipMute.text = getString(R.string.clip_audio_on)
                binding.btnClipMute.setTextColor(ObsidianTokens.EV_CYAN)
                binding.seekClipVolume.isEnabled = true
                binding.seekClipVolume.alpha = 1f
                binding.seekClipVolume.progress = volumePercent
            }
        }
    }

    private fun updatePlayPauseUi() {
        val playing = mediaPlayer?.let { runCatching { it.isPlaying }.getOrDefault(false) } == true
        binding.btnClipPlayPause.text = if (playing) "Pausar" else "Reproduzir"
    }

    private fun updateScaleUi() {
        binding.btnClipScale.text = getString(if (isFillCrop) R.string.clip_fill else R.string.clip_fit)
        binding.btnClipScale.setTextColor(if (isFillCrop) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE)
    }

    private fun updateFullscreenUi() {
        binding.btnClipFullscreen.text = getString(if (isFullscreen) R.string.clip_exit_fullscreen else R.string.clip_fullscreen)
        binding.btnClipFullscreen.setTextColor(if (isFullscreen) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE)
    }

    private fun updateMetadataSubtitle(check: CarRemoteClient.Mp4CheckResult?) {
        val parts = mutableListOf<String>()
        if (videoWidth > 0 && videoHeight > 0) parts.add("${videoWidth}×${videoHeight}")
        if (clipFile.exists() && clipFile.length() > 0L) {
            val mb = clipFile.length() / (1024.0 * 1024.0)
            parts.add("${"%.1f".format(Locale("pt", "BR"), mb)} MB")
        }
        val audioFlag = check?.takeIf { it.hasMoov }?.hasAudio ?: detectedMp4HasAudio
        when (audioFlag) {
            true -> parts.add("Áudio")
            false -> parts.add("Sem áudio")
            null -> Unit
        }
        val dur = if (durationMs > 0) durationMs.toLong() else (check?.durationMs ?: 0L)
        if (dur > 0L) parts.add(formatTimeMs(dur))
        if (usingStreamFallback) parts.add("Stream")
        binding.tvClipMetadata.text = if (parts.isEmpty()) "MP4" else parts.joinToString(" · ")
    }

    private fun applyVideoScaleMatrix() {
        val tv = binding.clipTextureView
        val viewW = tv.width.toFloat()
        val viewH = tv.height.toFloat()
        if (viewW <= 0f || viewH <= 0f || videoWidth <= 0 || videoHeight <= 0) return

        val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
        val viewAspect = viewW / viewH
        val scaleX: Float
        val scaleY: Float
        if (isFillCrop) {
            if (videoAspect > viewAspect) {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            } else {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            }
        } else {
            if (videoAspect > viewAspect) {
                scaleX = 1f
                scaleY = viewAspect / videoAspect
            } else {
                scaleX = videoAspect / viewAspect
                scaleY = 1f
            }
        }
        val matrix = Matrix().apply {
            setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        }
        tv.setTransform(matrix)
    }

    private fun applyImmersiveMode(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun setOverlaysVisible(visible: Boolean) {
        controlsVisible = visible
        val vis = if (visible) View.VISIBLE else View.GONE
        binding.clipTopOverlay.visibility = vis
        binding.clipBottomOverlay.visibility = vis
    }

    private fun scheduleAutoHide() {
        uiHandler.removeCallbacks(autoHideRunnable)
        if (mediaPlayer?.isPlaying == true) {
            uiHandler.postDelayed(autoHideRunnable, AUTO_HIDE_MS)
        }
    }

    private fun startProgressPolling() {
        uiHandler.removeCallbacks(progressRunnable)
        uiHandler.post(progressRunnable)
    }

    private fun showError(message: String, metaLabel: String = "Indisponível") {
        binding.clipTextureView.visibility = View.INVISIBLE
        binding.clipErrorOverlay.visibility = View.VISIBLE
        binding.tvClipError.text = message
        binding.tvClipMetadata.text = metaLabel
        setOverlaysVisible(true)
        binding.clipBottomOverlay.visibility = View.GONE
    }

    private fun hideError() {
        binding.clipErrorOverlay.visibility = View.GONE
        setOverlaysVisible(true)
    }

    private fun shareCurrentClip() {
        if (!clipFile.exists() || clipFile.length() == 0L) {
            toast("Nenhum arquivo local disponível para exportar.")
            return
        }
        runCatching {
            exportManager.shareFile(this, clipFile, "video/mp4", "Exportar vídeo MP4")
        }.onFailure {
            toast("Salvo em ${clipFile.absolutePath}")
        }
    }

    private fun openCurrentClipExternally() {
        if (!clipFile.exists() || clipFile.length() == 0L) {
            toast("Nenhum arquivo local disponível.")
            return
        }
        runCatching {
            exportManager.openVideoExternally(this, clipFile, "Abrir com player externo")
        }.onFailure {
            toast("Nenhum player externo disponível para abrir MP4.")
        }
    }

    private fun requestAudioFocus(): Boolean {
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        audioFocusRequest = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        audioFocusRequest?.let {
            runCatching { audioManager.abandonAudioFocusRequest(it) }
        }
        audioFocusRequest = null
    }

    private fun releasePlayer() {
        playerGen++
        val mp = mediaPlayer
        mediaPlayer = null
        isPrepared = false
        isPreparing = false
        if (mp != null) {
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching { mp.setOnCompletionListener(null) }
            runCatching { mp.setOnInfoListener(null) }
            runCatching { mp.setOnVideoSizeChangedListener(null) }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        abandonAudioFocus()
    }

    private fun describeMediaError(what: Int, extra: Int): String {
        val whatLabel = when (what) {
            MediaPlayer.MEDIA_ERROR_SERVER_DIED -> "Serviço de mídia reiniciado"
            MediaPlayer.MEDIA_ERROR_UNKNOWN -> "Erro de decodificação"
            else -> "Código $what"
        }
        val extraLabel = when (extra) {
            MediaPlayer.MEDIA_ERROR_IO -> "erro de leitura/rede (IO)"
            MediaPlayer.MEDIA_ERROR_MALFORMED -> "arquivo MP4 malformado ou incompleto"
            MediaPlayer.MEDIA_ERROR_UNSUPPORTED -> "codec ou formato não suportado"
            MediaPlayer.MEDIA_ERROR_TIMED_OUT -> "tempo esgotado"
            else -> "detalhe $extra"
        }
        return "$whatLabel: $extraLabel ($what/$extra)"
    }

    private fun buildAuthenticatedStreamRequest(rawUrl: String): Pair<String, Map<String, String>> {
        val token = prefs.apiToken.trim()
        val headers = if (token.isNotBlank()) {
            mapOf(
                "Authorization" to "Bearer $token",
                "X-SongPlus-Token" to token
            )
        } else {
            emptyMap()
        }
        val cleanUrl = if (token.isNotBlank() && rawUrl.contains("token=", ignoreCase = true)) {
            val parsed = Uri.parse(rawUrl)
            val builder = parsed.buildUpon().clearQuery()
            for (key in parsed.queryParameterNames) {
                if (!key.equals("token", ignoreCase = true)) {
                    parsed.getQueryParameters(key).forEach { value ->
                        builder.appendQueryParameter(key, value)
                    }
                }
            }
            builder.build().toString()
        } else {
            rawUrl
        }
        return cleanUrl to headers
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val m = totalSec / 60L
        val s = totalSec % 60L
        return "%02d:%02d".format(m, s)
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
