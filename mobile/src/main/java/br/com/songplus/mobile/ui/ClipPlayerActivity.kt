package br.com.songplus.mobile.ui

import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.MediaController
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import br.com.songplus.mobile.databinding.ActivityClipPlayerBinding
import br.com.songplus.mobile.export.MobileExportManager
import java.io.File

class ClipPlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CLIP_PATH = "extra_clip_path"
        const val EXTRA_CLIP_NAME = "extra_clip_name"
    }

    private lateinit var binding: ActivityClipPlayerBinding
    private lateinit var exportManager: MobileExportManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityClipPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        exportManager = MobileExportManager(this)
        val path = intent.getStringExtra(EXTRA_CLIP_PATH).orEmpty()
        val name = intent.getStringExtra(EXTRA_CLIP_NAME).orEmpty().ifBlank { "clipe.mp4" }
        val file = File(path)

        binding.tvClipPlayerTitle.text = name
        binding.btnClipBack.setOnClickListener { finish() }
        binding.btnClipShare.setOnClickListener {
            if (file.exists()) {
                runCatching {
                    exportManager.shareFile(this, file, "video/mp4", "Exportar vídeo MP4")
                }.onFailure {
                    Toast.makeText(this, "Salvo em ${file.absolutePath}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        if (!file.exists() || file.length() == 0L) {
            binding.tvClipError.visibility = View.VISIBLE
            binding.tvClipError.text = "Arquivo MP4 não encontrado:\n$path"
            return
        }

        val controller = MediaController(this)
        controller.setAnchorView(binding.clipVideoView)
        binding.clipVideoView.setMediaController(controller)
        binding.clipVideoView.setVideoURI(Uri.fromFile(file))
        binding.clipVideoView.setOnPreparedListener { binding.clipVideoView.start() }
        binding.clipVideoView.setOnErrorListener { _, _, _ ->
            binding.tvClipError.visibility = View.VISIBLE
            binding.tvClipError.text = "Não foi possível reproduzir este vídeo."
            true
        }
    }
}
