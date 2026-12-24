package br.com.songplus.companion.ui

import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.view.Window
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.ai.GeminiLiveSessionManager
import br.com.songplus.companion.ai.GeminiLiveState
import br.com.songplus.companion.databinding.DialogGeminiLiveBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Obsidian Graphite dialog for continuous hands-free Gemini Live sessions on DiLink 3.0.
 * Displays live connection/tool state, mic RMS bar, rolling transcript, barge-in interrupt,
 * and automatic fallback trigger to the offline PT-BR voice router.
 */
object GeminiLiveDialog {

    fun show(
        activity: AppCompatActivity,
        manager: GeminiLiveSessionManager,
        onFallbackOffline: (String) -> Unit
    ): Dialog {
        val binding = DialogGeminiLiveBinding.inflate(LayoutInflater.from(activity))
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(binding.root)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setCanceledOnTouchOutside(false)
        }

        val jobs = mutableListOf<Job>()

        jobs += activity.lifecycleScope.launch {
            manager.state.collectLatest { st ->
                binding.tvLiveState.text = st.displayLabelPt()
                val dotColor = when (st) {
                    GeminiLiveState.Listening -> ObsidianTokens.PRIMARY
                    GeminiLiveState.Speaking -> ObsidianTokens.EV_CYAN
                    GeminiLiveState.Thinking, is GeminiLiveState.ToolExecuting -> ObsidianTokens.SECONDARY
                    GeminiLiveState.Connecting -> ObsidianTokens.WARNING
                    is GeminiLiveState.Error, is GeminiLiveState.FallbackOffline -> ObsidianTokens.ERROR
                    GeminiLiveState.Idle -> ObsidianTokens.OUTLINE
                }
                binding.viewLiveStatusDot.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(dotColor)
                }
                binding.tvLiveState.setTextColor(dotColor)
                binding.btnLiveInterrupt.isEnabled = st is GeminiLiveState.Speaking

                if (st is GeminiLiveState.FallbackOffline) {
                    dialog.dismiss()
                    onFallbackOffline(st.reason)
                }
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.micLevel.collectLatest { lvl ->
                binding.pbLiveMicLevel.progress = (lvl * 100f).toInt().coerceIn(0, 100)
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.transcript.collectLatest { items ->
                if (items.isNotEmpty()) {
                    binding.tvLiveTranscript.text = items.joinToString("\n\n") { item ->
                        when (item.role) {
                            "user" -> "Você: ${item.text}"
                            "assistant" -> "Gemini: ${item.text}"
                            else -> "⚙ ${item.text}"
                        }
                    }
                    binding.scrollLiveTranscript.post {
                        binding.scrollLiveTranscript.fullScroll(android.view.View.FOCUS_DOWN)
                    }
                }
            }
        }

        binding.btnLiveInterrupt.setOnClickListener { manager.interruptAndListen() }
        binding.btnLiveOfflineFallback.setOnClickListener {
            manager.stopSession()
            dialog.dismiss()
            onFallbackOffline("Alternado para voz offline.")
        }
        binding.btnLiveClose.setOnClickListener {
            manager.stopSession()
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            jobs.forEach { it.cancel() }
            if (manager.isSessionActive()) {
                manager.stopSession()
            }
        }

        dialog.show()
        val widthPx = (activity.resources.displayMetrics.widthPixels * 0.56f).toInt()
            .coerceIn(520, 820)
        dialog.window?.setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)

        manager.startSession()
        return dialog
    }
}
