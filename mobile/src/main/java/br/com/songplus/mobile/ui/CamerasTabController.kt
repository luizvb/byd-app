package br.com.songplus.mobile.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import br.com.songplus.mobile.R
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.ClipItem
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.databinding.TabMobileCamerasBinding
import br.com.songplus.mobile.net.CarRemoteClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class CamerasTabController(
    private val binding: TabMobileCamerasBinding,
    private val prefs: MobilePrefs,
    private val onRefreshFrame: () -> Unit,
    private val onExportPhoto: () -> Unit,
    private val onToggleAutoRefresh: (Boolean) -> Unit,
    private val onControlCamera: (String, Boolean) -> Unit,
    private val onSaveEvent: () -> Unit,
    private val onWatchClip: (ClipItem) -> Unit,
    private val onExportClip: (ClipItem) -> Unit,
    private val onProtectClip: (ClipItem) -> Unit,
    private val onDeleteClip: (ClipItem) -> Unit
) {
    private var currentBundle: CarSyncBundle? = null
    private var clipFilter: Int = 0 // 0=All, 1=Protected, 2=Loop
    private var drawerTab: Int = 0 // 0=Clips, 1=Controls
    private var drawerExpanded: Boolean = true
    private var isFillCrop: Boolean = false
    private var syncingSwitches = false

    private val decodeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MobileCamDecode").apply { isDaemon = true }
    }
    private val snapshotGen = AtomicInteger(0)
    @Volatile private var reusableBitmap: Bitmap? = null

    init {
        binding.btnCamRefreshFrame.setOnClickListener { onRefreshFrame() }
        binding.btnCamSavePhoto.setOnClickListener { onExportPhoto() }
        binding.btnCamSaveEvent.setOnClickListener { onSaveEvent() }

        binding.btnCamScaleToggle.setOnClickListener {
            isFillCrop = !isFillCrop
            updateScaleUi()
        }
        binding.btnCamExpandToggle.setOnClickListener {
            drawerExpanded = !drawerExpanded
            updateDrawerUi()
        }
        binding.ivCameraPreview.setOnClickListener {
            drawerExpanded = !drawerExpanded
            updateDrawerUi()
        }

        binding.btnCamDrawerClips.setOnClickListener {
            drawerTab = 0
            drawerExpanded = true
            updateDrawerUi()
        }
        binding.btnCamDrawerControls.setOnClickListener {
            drawerTab = 1
            drawerExpanded = true
            updateDrawerUi()
        }

        binding.switchCamAutoRefresh.isChecked = prefs.cameraAutoRefreshEnabled
        binding.switchCamAutoRefresh.setOnCheckedChangeListener { _, checked ->
            if (!syncingSwitches) {
                prefs.cameraAutoRefreshEnabled = checked
                onToggleAutoRefresh(checked)
            }
        }
        binding.switchRemoteDashcam.setOnCheckedChangeListener { _, checked ->
            if (!syncingSwitches) onControlCamera("dashcam", checked)
        }
        // Parked Sentry mode was retired in commit 625b738: hide legacy switch safely even if layout still defines it.
        hideLegacySentrySwitchIfPresent()

        binding.pillClipsSentry.text = "Protegidos"
        listOf(binding.pillClipsAll to 0, binding.pillClipsSentry to 1, binding.pillClipsLoop to 2).forEach { (pill, idx) ->
            pill.setOnClickListener {
                clipFilter = idx
                updateFilterPills()
                currentBundle?.let { renderClips(it.clips) }
            }
        }

        updateScaleUi()
        updateDrawerUi()
    }

    private fun hideLegacySentrySwitchIfPresent() {
        val ctx = binding.root.context
        val legacyId = ctx.resources.getIdentifier("switchRemoteSentry", "id", ctx.packageName)
        if (legacyId != 0) {
            binding.root.findViewById<View>(legacyId)?.apply {
                isEnabled = false
                visibility = View.GONE
            }
        }
    }

    fun render(bundle: CarSyncBundle) {
        currentBundle = bundle
        val cam = bundle.cameras
        val s = bundle.status
        val ptBr = Locale("pt", "BR")

        renderSnapshot(bundle.latestSnapshotJpeg, cam.snapshotTimestampMs, cam.cameraStatus)

        // Complement the car's burned-in overlay without shrinking the live camera area
        val gasTxt = if (s.fuelRangeKm >= 0) "${s.fuelRangeKm} km" else "-- km"
        val evTxt = if (s.evRangeKm >= 0) "${s.evRangeKm} km" else "-- km"
        val batTxt = if (s.socPercent in 0..100) "${s.socPercent}%" else "--%"
        binding.tvCameraTelemetryStrip.text = "GAS: $gasTxt  |  EV: $evTxt  |  BAT: $batTxt"

        val camNames = if (cam.cameras.isEmpty()) {
            "Nenhuma câmera reportada"
        } else {
            cam.cameras.joinToString(" · ") { it.displayLabel() }
        }
        val mb = cam.storageUsedBytes / (1024.0 * 1024.0)
        binding.tvCameraDevicesInfo.text = "$camNames\nEspaço usado: ${"%.1f".format(ptBr, mb)} MB"

        syncingSwitches = true
        try {
            binding.switchCamAutoRefresh.isChecked = prefs.cameraAutoRefreshEnabled
            binding.switchRemoteDashcam.isChecked = cam.dashcamRecording
            hideLegacySentrySwitchIfPresent()
        } finally {
            syncingSwitches = false
        }

        val visibleClips = bundle.clips.filterNot { CarRemoteClient.isTempOrIncompleteClipName(it.name) }
        binding.tvClipsTitle.text = "Protegidos / Clipes Salvos (${visibleClips.size})"
        updateFilterPills()
        renderClips(visibleClips)
    }

    fun renderSnapshot(jpegBytes: ByteArray?, timestampMs: Long, statusText: String) {
        binding.tvCameraOverlayStatus.text = statusText
        if (timestampMs > 0L) {
            val dt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("pt", "BR")).format(Date(timestampMs))
            binding.tvCameraTimestamp.text = "Frame: $dt"
        } else {
            binding.tvCameraTimestamp.text = "Frame: aguardando câmera do carro"
        }

        val gen = snapshotGen.incrementAndGet()
        if (jpegBytes == null || jpegBytes.isEmpty()) {
            binding.ivCameraPreview.visibility = View.GONE
            binding.tvCameraPreviewEmpty.visibility = View.VISIBLE
            return
        }

        decodeExecutor.execute {
            if (gen != snapshotGen.get()) return@execute
            val bmp = decodeWithInBitmap(jpegBytes)
            binding.ivCameraPreview.post {
                if (gen != snapshotGen.get()) return@post
                if (bmp != null) {
                    binding.ivCameraPreview.setImageBitmap(bmp)
                    binding.ivCameraPreview.visibility = View.VISIBLE
                    binding.tvCameraPreviewEmpty.visibility = View.GONE
                } else {
                    binding.ivCameraPreview.visibility = View.GONE
                    binding.tvCameraPreviewEmpty.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun decodeWithInBitmap(jpegBytes: ByteArray): Bitmap? {
        val candidate = reusableBitmap?.takeIf { !it.isRecycled && it.isMutable }
        if (candidate != null) {
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inSampleSize = 1
                inBitmap = candidate
            }
            val reused = runCatching {
                BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            }.getOrNull()
            if (reused != null) {
                reusableBitmap = reused
                return reused
            }
        }
        val fallbackOpts = BitmapFactory.Options().apply { inMutable = true }
        val fresh = runCatching {
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, fallbackOpts)
        }.getOrNull()
        if (fresh != null) reusableBitmap = fresh
        return fresh
    }

    fun release() {
        snapshotGen.incrementAndGet()
        decodeExecutor.shutdownNow()
        reusableBitmap = null
    }

    private fun updateScaleUi() {
        binding.ivCameraPreview.scaleType = if (isFillCrop) {
            ImageView.ScaleType.CENTER_CROP
        } else {
            ImageView.ScaleType.FIT_CENTER
        }
        binding.btnCamScaleToggle.text = binding.root.context.getString(
            if (isFillCrop) R.string.clip_fill else R.string.clip_fit
        )
        binding.btnCamScaleToggle.setTextColor(
            if (isFillCrop) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE
        )
    }

    private fun updateDrawerUi() {
        binding.cameraBottomDrawer.visibility = if (drawerExpanded) View.VISIBLE else View.GONE
        binding.panelCamClips.visibility = if (drawerExpanded && drawerTab == 0) View.VISIBLE else View.GONE
        binding.panelCamControls.visibility = if (drawerExpanded && drawerTab == 1) View.VISIBLE else View.GONE
        binding.btnCamExpandToggle.text = if (drawerExpanded) "Expandir" else "Mostrar painel"
        MobileUiUtils.stylePill(binding.btnCamDrawerClips, drawerExpanded && drawerTab == 0)
        MobileUiUtils.stylePill(binding.btnCamDrawerControls, drawerExpanded && drawerTab == 1)
    }

    private fun updateFilterPills() {
        MobileUiUtils.stylePill(binding.pillClipsAll, clipFilter == 0)
        MobileUiUtils.stylePill(binding.pillClipsSentry, clipFilter == 1)
        MobileUiUtils.stylePill(binding.pillClipsLoop, clipFilter == 2)
    }

    private fun renderClips(clips: List<ClipItem>) {
        val ctx = binding.root.context
        val container = binding.clipsListContainer
        container.removeAllViews()
        val filtered = when (clipFilter) {
            1 -> clips.filter { it.isSentry }
            2 -> clips.filter { !it.isSentry }
            else -> clips
        }
        if (filtered.isEmpty()) {
            container.addView(TextView(ctx).apply {
                text = "Nenhum clipe encontrado neste filtro."
                setTextColor(ObsidianTokens.ON_SURFACE_VARIANT)
                textSize = 12f
                setPadding(8, 14, 8, 14)
            })
            return
        }

        val dtFmt = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))
        filtered.forEach { clip ->
            val extra = CarRemoteClient.getClipExtraMeta(clip.name)
            val isInvalid = clip.sizeBytes <= 0L || (extra != null && !extra.isValidMp4)
            val hasAudio = extra?.hasAudio == true
            val durText = extra?.let { CarRemoteClient.formatDurationMs(it.durationMs) }.orEmpty()

            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_seg_container)
                setPadding(20, 14, 20, 14)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
                if (!isInvalid) {
                    setOnClickListener { onWatchClip(clip) }
                } else {
                    setOnClickListener {
                        Toast.makeText(ctx, "Clipe incompleto ou inválido para reprodução.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            val badge = when {
                isInvalid -> "INCOMPLETO"
                clip.isSentry -> "PROTEGIDO"
                else -> "LOOP"
            }
            val badgeColor = when {
                isInvalid -> ObsidianTokens.ERROR
                clip.isSentry -> ObsidianTokens.SECONDARY
                else -> ObsidianTokens.EV_CYAN
            }
            val metaParts = mutableListOf(badge, dtFmt.format(Date(clip.timestampMs)), clip.formattedSize())
            if (durText.isNotEmpty()) metaParts.add(durText)
            if (hasAudio && !isInvalid) metaParts.add("ÁUDIO")

            card.addView(TextView(ctx).apply {
                text = metaParts.joinToString(" · ")
                setTextColor(badgeColor)
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(ctx).apply {
                text = clip.name
                setTextColor(if (isInvalid) ObsidianTokens.ON_SURFACE_VARIANT else ObsidianTokens.ON_SURFACE)
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setPadding(0, 2, 0, 8)
            })
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            fun actionPill(label: String, color: Int, enabled: Boolean = true, onClick: () -> Unit): TextView = TextView(ctx).apply {
                text = label
                setTextColor(color)
                alpha = if (enabled) 1f else 0.45f
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_pill_unselected)
                setPadding(20, 10, 20, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 8 }
                isEnabled = enabled
                setOnClickListener { onClick() }
            }
            if (!isInvalid) {
                actions.addView(actionPill("Assistir", ObsidianTokens.EV_CYAN) { onWatchClip(clip) })
                actions.addView(actionPill("Exportar", ObsidianTokens.ON_SURFACE) { onExportClip(clip) })
                if (!clip.isSentry) {
                    actions.addView(actionPill("Proteger", ObsidianTokens.SECONDARY) { onProtectClip(clip) })
                }
            }
            actions.addView(actionPill("Excluir", ObsidianTokens.ERROR) { onDeleteClip(clip) })
            card.addView(actions)
            container.addView(card)
        }
    }
}
