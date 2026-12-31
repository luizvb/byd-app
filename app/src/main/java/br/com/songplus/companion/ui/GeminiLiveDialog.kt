package br.com.songplus.companion.ui

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import br.com.songplus.companion.R
import br.com.songplus.companion.ai.GeminiBootRoutineEvaluator
import br.com.songplus.companion.ai.GeminiLiveSessionManager
import br.com.songplus.companion.ai.GeminiLiveState
import br.com.songplus.companion.ai.GeminiWebSearchChip
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.databinding.DialogGeminiLiveBinding
import br.com.songplus.companion.mcp.McpAuditEntry
import br.com.songplus.companion.mcp.McpToolDefinition
import br.com.songplus.companion.mcp.SongPlusMcpTools
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Full-bleed atmospheric "Horizonte Acústico" HUD for continuous hands-free Gemini Live sessions
 * on BYD DiLink 3.0.
 */
object GeminiLiveDialog {

    private val COLOR_ABYSS = Color.parseColor("#020617")
    private val COLOR_GLASS = Color.parseColor("#B8020617")
    private val COLOR_AURORA = Color.parseColor("#38BDF8")
    private val COLOR_MINT = Color.parseColor("#2DD4BF")
    private val COLOR_CORAL = Color.parseColor("#FB7185")
    private val COLOR_AMBER = Color.parseColor("#FFB95F")
    private val COLOR_INK = Color.parseColor("#F8FAFC")
    private val COLOR_MUTED = Color.parseColor("#94A3B8")
    private val COLOR_BORDER_SUBTLE = Color.parseColor("#26FFFFFF")
    private val COLOR_BORDER_AURORA = Color.parseColor("#4D38BDF8")
    private val COLOR_BORDER_MINT = Color.parseColor("#4D2DD4BF")
    private val COLOR_BORDER_CORAL = Color.parseColor("#66FB7185")

    private val NUMERIC_HIGHLIGHT_REGEX = Regex(
        """\b\d+(?:[.,]\d+)?\s*(?:km/l|km/h|km|°C|°|%|PSI|bar|kWh|kW|V|L|min|s|vidros?)\b""",
        RegexOption.IGNORE_CASE
    )
    private val KEYWORD_HIGHLIGHT_REGEX = Regex(
        """\b(?:Song Plus|vidros?|fresta|portas?|porta-malas|teto solar|persiana|ar-condicionado|bancos?|ventilação|aquecimento|Waze|YouTube(?: Music)?|ReVanced|Google(?: Search)?|bateria|autonomia|combustível|HEV|EV|Eco|Normal|Sport|ligad[oa]s?|desligad[oa]s?|abert[oa]s?|fechad[oa]s?|travad[oa]s?|destravad[oa]s?)\b""",
        RegexOption.IGNORE_CASE
    )

    fun show(
        activity: AppCompatActivity,
        manager: GeminiLiveSessionManager,
        vehicleState: StateFlow<VehicleSnapshot>? = null,
        bootMode: Boolean = false,
        onFallbackOffline: (String) -> Unit
    ): Dialog {
        val binding = DialogGeminiLiveBinding.inflate(LayoutInflater.from(activity))
        val sessionOpenedAtMs = System.currentTimeMillis()
        val timeFmt = SimpleDateFormat("HH:mm", Locale("pt", "BR"))

        binding.tvLiveGreeting.text = "Olá, ${manager.driverDisplayName}"
        updateClockTemp(binding, timeFmt, vehicleState?.value)

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(binding.root)
            window?.setBackgroundDrawable(ColorDrawable(COLOR_ABYSS))
            window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            window?.setWindowAnimations(android.R.style.Animation_Dialog)
            setCanceledOnTouchOutside(false)
        }

        // Subtle atmospheric animations (dot pulse, eq breathe, backdrop slow drift)
        val dotPulse = ObjectAnimator.ofPropertyValuesHolder(
            binding.viewLiveStatusDot,
            PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.35f),
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.32f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.32f)
        ).apply {
            duration = 950L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        val eqPulse = ObjectAnimator.ofPropertyValuesHolder(
            binding.ivLiveStateEq,
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.72f, 1.18f),
            PropertyValuesHolder.ofFloat(View.ALPHA, 0.78f, 1f)
        ).apply {
            duration = 620L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        val backdropBreathe = ObjectAnimator.ofPropertyValuesHolder(
            binding.ivLiveBackdrop,
            PropertyValuesHolder.ofFloat(View.SCALE_X, 1.0f, 1.045f),
            PropertyValuesHolder.ofFloat(View.SCALE_Y, 1.0f, 1.045f)
        ).apply {
            duration = 14_000L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            start()
        }

        val jobs = mutableListOf<Job>()
        var hasBeenActive = false
        var lastAssistantText = ""

        // Initial MCP + Google Search chip state
        renderMcpChips(
            container = binding.liveMcpChipsRow,
            entries = emptyList(),
            totalToolCount = manager.mcpToolCount,
            searchChips = emptyList(),
            googleSearchEnabled = manager.isGoogleSearchEnabled,
            registeredTools = manager.mcpTools
        )

        jobs += activity.lifecycleScope.launch {
            while (isActive) {
                updateClockTemp(binding, timeFmt, vehicleState?.value)
                delay(15_000L)
            }
        }

        if (vehicleState != null) {
            jobs += activity.lifecycleScope.launch {
                vehicleState.collectLatest { snap ->
                    updateClockTemp(binding, timeFmt, snap)
                }
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.state.collectLatest { st ->
                if (st.isActive) hasBeenActive = true
                applyVisualState(binding, st, eqPulse, manager.bootCountdownSec.value)

                if (st is GeminiLiveState.FallbackOffline) {
                    dialog.dismiss()
                    onFallbackOffline(st.reason)
                } else if (hasBeenActive && st is GeminiLiveState.Idle && dialog.isShowing) {
                    dialog.dismiss()
                }
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.bootCountdownSec.collectLatest { countdownSec ->
                if (manager.state.value is GeminiLiveState.Listening) {
                    applyVisualState(binding, GeminiLiveState.Listening, eqPulse, countdownSec)
                }
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.proactiveModeActive.collectLatest { active ->
                applyProactiveBadge(binding, active)
            }
        }

        binding.tvLiveModeBadge.isClickable = true
        binding.tvLiveModeBadge.isFocusable = true
        binding.tvLiveModeBadge.setOnClickListener {
            if (!manager.isSessionActive()) return@setOnClickListener
            val next = !manager.proactiveModeActive.value
            manager.setProactiveMode(enabled = next, announceNow = next)
        }

        jobs += activity.lifecycleScope.launch {
            manager.micLevel.collectLatest { lvl ->
                binding.horizonWaveView.setAudioLevel(lvl)
            }
        }

        jobs += activity.lifecycleScope.launch {
            manager.transcript.collectLatest { items ->
                val recentAssistant = items.filter { it.role == "assistant" }.takeLast(2)
                val latestAssistant = recentAssistant.lastOrNull()?.text?.trim().orEmpty()
                val latestUser = items.lastOrNull { it.role == "user" }?.text?.trim().orEmpty()

                if (latestAssistant.isNotEmpty()) {
                    val quoted = if (latestAssistant.startsWith("“")) latestAssistant else "“$latestAssistant”"
                    val isNewReply = lastAssistantText.isEmpty() || !latestAssistant.startsWith(lastAssistantText.take(12))
                    lastAssistantText = latestAssistant
                    binding.tvLiveHeroCaption.text = buildHighlightedCaption(quoted)
                    if (isNewReply) {
                        binding.tvLiveHeroCaption.animate().cancel()
                        binding.tvLiveHeroCaption.alpha = 0.25f
                        binding.tvLiveHeroCaption.translationY = 12f
                        binding.tvLiveHeroCaption.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(260L)
                            .setInterpolator(DecelerateInterpolator())
                            .start()
                    }
                } else if (latestUser.isEmpty()) {
                    binding.tvLiveHeroCaption.text = buildHighlightedCaption("“Como posso ajudar você e o Song Plus agora?”")
                }

                val prevAssistant = if (recentAssistant.size >= 2) recentAssistant.first().text.trim() else ""
                binding.tvLiveUserCaption.text = when {
                    latestUser.isNotEmpty() -> "Você: “$latestUser”"
                    prevAssistant.isNotEmpty() -> "Anterior: “${prevAssistant.take(90)}”"
                    else -> "Fale naturalmente — pergunte qualquer coisa ou peça ações no carro sem tocar na tela."
                }
            }
        }

        jobs += activity.lifecycleScope.launch {
            combine(manager.mcpAuditLog, manager.webSearchChips) { entries, searchChips ->
                entries to searchChips
            }.collectLatest { (entries, searchChips) ->
                val sessionEntries = entries.filter {
                    it.source == "gemini_live" && it.timestampMs >= sessionOpenedAtMs - 1_000L
                }
                renderMcpChips(
                    container = binding.liveMcpChipsRow,
                    entries = sessionEntries.take(4),
                    totalToolCount = manager.mcpToolCount,
                    searchChips = searchChips.take(2),
                    googleSearchEnabled = manager.isGoogleSearchEnabled,
                    registeredTools = manager.mcpTools
                )
            }
        }

        binding.pillLiveListening.setOnClickListener {
            if (manager.state.value is GeminiLiveState.Speaking) {
                manager.interruptAndListen()
            }
        }
        binding.btnLiveInterrupt.setOnClickListener {
            if (manager.state.value is GeminiLiveState.Speaking) {
                manager.interruptAndListen()
            }
        }
        binding.btnLiveOfflineFallback.setOnClickListener {
            manager.stopSession()
            dialog.dismiss()
            onFallbackOffline("Alternado para voz offline.")
        }
        binding.btnLiveClose.setOnClickListener {
            manager.stopSession()
            dialog.dismiss()
        }

        // Smooth entrance animation
        binding.liveTopBar.alpha = 0f
        binding.liveTopBar.translationY = -14f
        binding.liveTopBar.animate().alpha(1f).translationY(0f).setDuration(300L).start()
        binding.liveCaptionContainer.alpha = 0f
        binding.liveCaptionContainer.translationY = 18f
        binding.liveCaptionContainer.animate().alpha(1f).translationY(0f).setStartDelay(60L).setDuration(340L).start()

        dialog.setOnDismissListener {
            dotPulse.cancel()
            eqPulse.cancel()
            backdropBreathe.cancel()
            jobs.forEach { it.cancel() }
            if (manager.isSessionActive()) {
                manager.stopSession()
            }
        }

        dialog.show()
        // Re-assert fullscreen dimensions on DiLink 3.0 after show()
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        @Suppress("DEPRECATION")
        dialog.window?.decorView?.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )

        if (bootMode) {
            val prefs = AppPrefs(activity)
            val bootCtx = GeminiBootRoutineEvaluator.buildCurrentContext(
                context = activity,
                prefs = prefs,
                snapshot = vehicleState?.value ?: VehicleSnapshot()
            )
            val decision = GeminiBootRoutineEvaluator.evaluate(bootCtx)
            manager.startSession(
                bootMode = true,
                bootPrompt = decision.bootTurnPrompt,
                bootSilenceTimeoutSec = prefs.geminiLiveBootSilenceSec,
                bootSystemAddendum = decision.systemContextAddendum
            )
        } else {
            manager.startSession()
        }
        return dialog
    }

    /**
     * Populates a [DialogGeminiLiveBinding] with sample or static state for visual tests.
     */
    internal fun bindVisualPreview(
        binding: DialogGeminiLiveBinding,
        state: GeminiLiveState,
        heroCaption: String,
        userCaption: String,
        driverName: String,
        clockTemp: String,
        chips: List<McpAuditEntry>,
        totalToolsCount: Int = SongPlusMcpTools.CANONICAL_TOOL_COUNT
    ) {
        binding.tvLiveGreeting.text = "Olá, $driverName"
        binding.tvLiveClockTemp.text = clockTemp
        binding.tvLiveHeroCaption.text = buildHighlightedCaption(heroCaption)
        binding.tvLiveUserCaption.text = userCaption
        applyVisualState(binding, state, null)
        applyProactiveBadge(binding, false)
        renderMcpChips(binding.liveMcpChipsRow, chips, totalToolsCount)
        binding.horizonWaveView.setStaticPreview(
            phase = if (state is GeminiLiveState.Speaking) 1.6f else 0.72f,
            amp = if (state is GeminiLiveState.Speaking) 1.3f else 0.92f
        )
    }

    private fun applyProactiveBadge(binding: DialogGeminiLiveBinding, active: Boolean) {
        val density = binding.root.resources.displayMetrics.density
        if (active) {
            binding.tvLiveModeBadge.text = "PROATIVO"
            binding.tvLiveModeBadge.setTextColor(COLOR_MINT)
            binding.tvLiveModeBadge.background = pillDrawable(
                fill = Color.parseColor("#332DD4BF"),
                stroke = COLOR_BORDER_MINT,
                density = density
            )
        } else {
            binding.tvLiveModeBadge.text = "CONTÍNUO"
            binding.tvLiveModeBadge.setTextColor(COLOR_AURORA)
            binding.tvLiveModeBadge.setBackgroundResource(R.drawable.bg_ocean_badge_cyan)
        }
    }

    private fun applyVisualState(
        binding: DialogGeminiLiveBinding,
        st: GeminiLiveState,
        eqPulse: ObjectAnimator?,
        bootCountdownSec: Int? = null
    ) {
        val speaking = st is GeminiLiveState.Speaking
        val accentColor = when (st) {
            GeminiLiveState.Listening -> COLOR_MINT
            GeminiLiveState.Speaking -> COLOR_AURORA
            GeminiLiveState.Thinking,
            is GeminiLiveState.ToolExecuting,
            GeminiLiveState.Connecting,
            is GeminiLiveState.Reconnecting -> COLOR_AMBER
            is GeminiLiveState.Error, is GeminiLiveState.FallbackOffline -> COLOR_CORAL
            GeminiLiveState.Idle -> COLOR_MUTED
        }

        val stateText = if (st is GeminiLiveState.Listening && bootCountdownSec != null && bootCountdownSec > 0) {
            "Ouvindo… (fecha em ${bootCountdownSec}s se não falar)"
        } else {
            st.displayLabelPt()
        }
        binding.tvLiveState.text = stateText.uppercase(Locale("pt", "BR"))
        binding.tvLiveState.setTextColor(accentColor)
        binding.ivLiveStateEq.setColorFilter(accentColor)
        binding.viewLiveStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentColor)
        }

        val density = binding.root.resources.displayMetrics.density
        if (speaking) {
            binding.pillLiveListening.background = null
            binding.pillLiveListening.setTextColor(COLOR_MUTED)
            binding.pillLiveListening.setTypeface(null, Typeface.NORMAL)

            binding.pillLiveSpeaking.background = pillDrawable(COLOR_AURORA, Color.TRANSPARENT, density)
            binding.pillLiveSpeaking.setTextColor(COLOR_ABYSS)
            binding.pillLiveSpeaking.setTypeface(null, Typeface.BOLD)
        } else {
            binding.pillLiveListening.background = pillDrawable(COLOR_MINT, Color.TRANSPARENT, density)
            binding.pillLiveListening.setTextColor(COLOR_ABYSS)
            binding.pillLiveListening.setTypeface(null, Typeface.BOLD)

            binding.pillLiveSpeaking.background = null
            binding.pillLiveSpeaking.setTextColor(COLOR_MUTED)
            binding.pillLiveSpeaking.setTypeface(null, Typeface.NORMAL)
        }

        binding.btnLiveInterrupt.isEnabled = speaking
        binding.btnLiveInterrupt.alpha = if (speaking) 1f else 0.55f

        val waveMode = when (st) {
            GeminiLiveState.Listening -> HorizonWaveView.WaveMode.LISTENING
            GeminiLiveState.Speaking -> HorizonWaveView.WaveMode.SPEAKING
            GeminiLiveState.Connecting,
            is GeminiLiveState.Reconnecting,
            GeminiLiveState.Thinking,
            is GeminiLiveState.ToolExecuting -> HorizonWaveView.WaveMode.THINKING
            is GeminiLiveState.Error, is GeminiLiveState.FallbackOffline -> HorizonWaveView.WaveMode.ERROR
            GeminiLiveState.Idle -> HorizonWaveView.WaveMode.CALM
        }
        binding.horizonWaveView.setWaveMode(waveMode)
        eqPulse?.duration = if (speaking) 340L else 620L
    }

    private fun updateClockTemp(
        binding: DialogGeminiLiveBinding,
        timeFmt: SimpleDateFormat,
        snapshot: VehicleSnapshot?
    ) {
        val clock = timeFmt.format(Date())
        val temp = snapshot?.outsideTempC?.let { "$it°C" } ?: "--°C"
        binding.tvLiveClockTemp.text = "$clock · $temp"
    }

    private fun renderMcpChips(
        container: LinearLayout,
        entries: List<McpAuditEntry>,
        totalToolCount: Int,
        searchChips: List<GeminiWebSearchChip> = emptyList(),
        googleSearchEnabled: Boolean = true,
        registeredTools: List<McpToolDefinition> = emptyList()
    ) {
        val ctx = container.context
        val density = ctx.resources.displayMetrics.density
        container.removeAllViews()
        var chipCount = 0

        searchChips.forEach { search ->
            val shortQuery = search.query.trim().take(24).let {
                if (search.query.trim().length > 24) "$it…" else it
            }
            val label = if (search.sourceCount > 0) {
                "Google: $shortQuery (${search.sourceCount})"
            } else {
                "Google: $shortQuery"
            }
            container.addView(
                buildChipView(
                    ctx = ctx,
                    text = "⌕ $label",
                    borderColor = Color.parseColor("#66FFB95F"),
                    textColor = COLOR_AMBER,
                    density = density,
                    isFirst = chipCount == 0
                )
            )
            chipCount++
        }

        entries.forEachIndexed { idx, entry ->
            val label = formatChipLabel(entry, registeredTools)
            val (borderColor, textColor) = when {
                !entry.success -> COLOR_BORDER_CORAL to COLOR_CORAL
                idx % 2 == 0 -> COLOR_BORDER_AURORA to COLOR_AURORA
                else -> COLOR_BORDER_MINT to COLOR_MINT
            }
            val prefix = if (entry.success) "✓ " else "! "
            container.addView(buildChipView(ctx, "$prefix$label", borderColor, textColor, density, isFirst = chipCount == 0))
            chipCount++
        }

        val readyText = when {
            totalToolCount > 0 && googleSearchEnabled -> "$totalToolCount tools MCP · Google Search"
            totalToolCount > 0 -> "$totalToolCount tools MCP prontas"
            googleSearchEnabled -> "MCP · Google Search"
            else -> "MCP pronto"
        }
        container.addView(
            buildChipView(
                ctx = ctx,
                text = readyText,
                borderColor = COLOR_BORDER_SUBTLE,
                textColor = COLOR_INK,
                density = density,
                isFirst = chipCount == 0
            )
        )
    }

    private fun buildChipView(
        ctx: Context,
        text: String,
        borderColor: Int,
        textColor: Int,
        density: Float,
        isFirst: Boolean
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(textColor)
        textSize = 11.5f
        typeface = Typeface.MONOSPACE
        maxLines = 1
        background = pillDrawable(COLOR_GLASS, borderColor, density)
        val padH = (14f * density).toInt()
        val padV = (6f * density).toInt()
        setPadding(padH, padV, padH, padV)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            if (!isFirst) marginStart = (8f * density).toInt()
        }
    }

    private fun pillDrawable(fill: Int, stroke: Int, density: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 999f * density
            setColor(fill)
            if (stroke != Color.TRANSPARENT) {
                setStroke((1f * density).toInt().coerceAtLeast(1), stroke)
            }
        }

    private fun formatChipLabel(
        entry: McpAuditEntry,
        registeredTools: List<McpToolDefinition> = emptyList()
    ): String {
        val rawSummary = entry.resultSummary.trim()
        if (rawSummary.isNotEmpty() && rawSummary.length <= 26) {
            return rawSummary
        }
        val friendlyTool = SongPlusMcpTools.displayLabelFor(entry.toolName, registeredTools)
        return if (rawSummary.isNotEmpty()) {
            "$friendlyTool · ${rawSummary.take(18).trim()}…"
        } else {
            friendlyTool
        }
    }

    internal fun buildHighlightedCaption(text: String): CharSequence {
        val sb = SpannableStringBuilder(text)

        KEYWORD_HIGHLIGHT_REGEX.findAll(text).forEach { match ->
            sb.setSpan(
                ForegroundColorSpan(COLOR_MINT),
                match.range.first,
                match.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }

        NUMERIC_HIGHLIGHT_REGEX.findAll(text).forEach { match ->
            // Numbers + units take aurora cyan priority (e.g. "887 km", "15%", "22°C")
            sb.setSpan(
                ForegroundColorSpan(COLOR_AURORA),
                match.range.first,
                match.range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        return sb
    }
}
