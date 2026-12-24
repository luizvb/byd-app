package br.com.songplus.mobile.ui

import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import br.com.songplus.mobile.R
import br.com.songplus.mobile.data.CarSyncBundle
import br.com.songplus.mobile.data.ClipItem
import br.com.songplus.mobile.data.MobilePrefs
import br.com.songplus.mobile.databinding.TabMobileCamerasBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    private var clipFilter: Int = 0 // 0=All, 1=Sentry, 2=Loop
    private var syncingSwitches = false

    init {
        binding.btnCamRefreshFrame.setOnClickListener { onRefreshFrame() }
        binding.btnCamSavePhoto.setOnClickListener { onExportPhoto() }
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
        binding.switchRemoteSentry.setOnCheckedChangeListener { _, checked ->
            if (!syncingSwitches) onControlCamera("sentry", checked)
        }
        binding.btnCamSaveEvent.setOnClickListener { onSaveEvent() }

        listOf(binding.pillClipsAll to 0, binding.pillClipsSentry to 1, binding.pillClipsLoop to 2).forEach { (pill, idx) ->
            pill.setOnClickListener {
                clipFilter = idx
                updateFilterPills()
                currentBundle?.let { renderClips(it.clips) }
            }
        }
    }

    fun render(bundle: CarSyncBundle) {
        currentBundle = bundle
        val cam = bundle.cameras
        val ptBr = Locale("pt", "BR")

        renderSnapshot(bundle.latestSnapshotJpeg, cam.snapshotTimestampMs, cam.cameraStatus)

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
            binding.switchRemoteSentry.isChecked = cam.sentryArmed
        } finally {
            syncingSwitches = false
        }

        binding.tvClipsTitle.text = "Clipes Salvos (${bundle.clips.size})"
        updateFilterPills()
        renderClips(bundle.clips)
    }

    fun renderSnapshot(jpegBytes: ByteArray?, timestampMs: Long, statusText: String) {
        binding.tvCameraOverlayStatus.text = statusText
        if (jpegBytes != null && jpegBytes.isNotEmpty()) {
            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size)
            if (bmp != null) {
                binding.ivCameraPreview.setImageBitmap(bmp)
                binding.ivCameraPreview.visibility = View.VISIBLE
                binding.tvCameraPreviewEmpty.visibility = View.GONE
            } else {
                binding.ivCameraPreview.visibility = View.GONE
                binding.tvCameraPreviewEmpty.visibility = View.VISIBLE
            }
        } else {
            binding.ivCameraPreview.visibility = View.GONE
            binding.tvCameraPreviewEmpty.visibility = View.VISIBLE
        }
        if (timestampMs > 0L) {
            val dt = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale("pt", "BR")).format(Date(timestampMs))
            binding.tvCameraTimestamp.text = "Último frame: $dt"
        } else {
            binding.tvCameraTimestamp.text = "Último frame: aguardando câmera do carro"
        }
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
                textSize = 12.5f
                setPadding(8, 16, 8, 16)
            })
            return
        }

        val dtFmt = SimpleDateFormat("dd/MM HH:mm", Locale("pt", "BR"))
        filtered.forEach { clip ->
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_seg_container)
                setPadding(24, 18, 24, 18)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
            }
            val badge = if (clip.isSentry) "SENTINELA" else "LOOP"
            val badgeColor = if (clip.isSentry) ObsidianTokens.SECONDARY else ObsidianTokens.EV_CYAN
            card.addView(TextView(ctx).apply {
                text = "$badge · ${dtFmt.format(Date(clip.timestampMs))} · ${clip.formattedSize()}"
                setTextColor(badgeColor)
                textSize = 11.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            card.addView(TextView(ctx).apply {
                text = clip.name
                setTextColor(ObsidianTokens.ON_SURFACE)
                textSize = 12f
                setPadding(0, 4, 0, 10)
            })
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            fun actionPill(label: String, color: Int, onClick: () -> Unit): TextView = TextView(ctx).apply {
                text = label
                setTextColor(color)
                textSize = 11.5f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_pill_unselected)
                setPadding(24, 12, 24, 12)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 10 }
                setOnClickListener { onClick() }
            }
            actions.addView(actionPill("Assistir", ObsidianTokens.EV_CYAN) { onWatchClip(clip) })
            actions.addView(actionPill("Exportar", ObsidianTokens.ON_SURFACE) { onExportClip(clip) })
            if (!clip.isSentry) {
                actions.addView(actionPill("Proteger", ObsidianTokens.SECONDARY) { onProtectClip(clip) })
            }
            actions.addView(actionPill("Excluir", ObsidianTokens.ERROR) { onDeleteClip(clip) })
            card.addView(actions)
            container.addView(card)
        }
    }
}
