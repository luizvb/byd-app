package br.com.songplus.companion.ui

import android.content.Context
import android.content.res.ColorStateList
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import br.com.songplus.companion.R
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.WindowState
import br.com.songplus.companion.databinding.ViewObsidianFooterBarBinding
import br.com.songplus.companion.databinding.ViewObsidianTopBarBinding
import br.com.songplus.companion.databinding.ViewOceanFloatingDockBinding
import br.com.songplus.companion.databinding.ViewOceanNavPillBinding
import br.com.songplus.companion.databinding.ViewOceanTopBarBinding
import java.util.Locale

enum class HmiNavDestination {
    COCKPIT,
    WIDGETS,
    CLIMATE,
    MAP,
    SENTRY,
    SETTINGS
}

enum class TelemetryFreshness {
    LIVE,
    STALE,
    OFFLINE
}

/**
 * Reusable shell binder for ALL top navigation bars and bottom docks/footers across
 * both Oceano Translúcido and Obsidian Graphite templates.
 */
object HmiShellController {

    private val PT_BR = Locale("pt", "BR")
    const val TELEMETRY_STALE_MS = 30_000L

    @Volatile
    private var lastLiveSeenWallMs: Long = 0L

    fun haptic(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /**
     * Evaluates LIVE / STALE / OFFLINE honesty directly from typed [VehicleSnapshot] fields.
     * Returns the freshness enum and age in milliseconds (null if never synced).
     */
    fun resolveTelemetryFreshness(
        snapshot: VehicleSnapshot,
        nowMs: Long = System.currentTimeMillis(),
        staleAfterMs: Long = TELEMETRY_STALE_MS
    ): Pair<TelemetryFreshness, Long?> {
        val reportedSyncMs = snapshot.lastTelemetrySyncMs
        val hasRealData = snapshot.hasRealData || snapshot.telemetryLive
        if (snapshot.telemetryLive && reportedSyncMs <= 0L) {
            lastLiveSeenWallMs = nowMs
        }
        val effectiveSyncMs = when {
            reportedSyncMs > 0L -> reportedSyncMs
            lastLiveSeenWallMs > 0L -> lastLiveSeenWallMs
            else -> 0L
        }
        val ageMs = if (effectiveSyncMs > 0L) (nowMs - effectiveSyncMs).coerceAtLeast(0L) else null
        return when {
            snapshot.telemetryLive && (ageMs == null || ageMs <= staleAfterMs) -> TelemetryFreshness.LIVE to ageMs
            hasRealData || (ageMs != null && ageMs > staleAfterMs) -> TelemetryFreshness.STALE to ageMs
            else -> TelemetryFreshness.OFFLINE to null
        }
    }

    fun formatAgeLabel(ageMs: Long?): String = when {
        ageMs == null -> "sem leitura"
        ageMs < 60_000L -> "há ${ageMs / 1000L} s"
        ageMs < 3_600_000L -> "há ${ageMs / 60_000L} min"
        else -> "há ${ageMs / 3_600_000L} h"
    }

    data class NavCallbacks(
        val onCockpit: () -> Unit,
        val onWidgets: () -> Unit,
        val onClimate: () -> Unit,
        val onMap: () -> Unit,
        val onSentry: () -> Unit,
        val onSettings: () -> Unit,
        val onCockpitLongPress: (() -> Unit)? = null,
        val onCockpitLongPressAnchor: ((View) -> Unit)? = null
    )

    data class TopBarCallbacks(
        val nav: NavCallbacks,
        val onLeftPillClick: (() -> Unit)? = null,
        val on12vSyncClick: (() -> Unit)? = null,
        val onProfileClick: (() -> Unit)? = null,
        val onProfileAnchorClick: ((View) -> Unit)? = null,
        val onVoiceClick: (() -> Unit)? = null,
        val onVoiceLongClick: (() -> Unit)? = null,
        val onBydHomeClick: (() -> Unit)? = null,
        val onBackClick: (() -> Unit)? = null
    )

    data class DockCallbacks(
        val onWindows: () -> Unit,
        val onWindowsAnchor: ((View) -> Unit)? = null,
        val onSunroof: () -> Unit,
        val onSunroofAnchor: ((View) -> Unit)? = null,
        val onTrunk: () -> Unit,
        val onLocks: () -> Unit,
        val onWaze: () -> Unit,
        val onWazeLongClick: (() -> Unit)? = null,
        val onYouTube: (() -> Unit)? = null,
        val onToggleBassEq: () -> Unit,
        val onBassEqLongClick: (() -> Unit)? = null,
        val onSplit: () -> Unit,
        val onSplitLongClick: (() -> Unit)? = null,
        val onOverlays: (() -> Unit)? = null,
        val onOverlaysAnchor: ((View) -> Unit)? = null
    )

    fun bindOceanNavPill(pill: ViewOceanNavPillBinding, callbacks: NavCallbacks) {
        pill.btnOceanNavCockpit.setOnClickListener { v -> haptic(v); callbacks.onCockpit() }
        if (callbacks.onCockpitLongPressAnchor != null) {
            pill.btnOceanNavCockpit.setOnLongClickListener { view ->
                haptic(view)
                callbacks.onCockpitLongPressAnchor.invoke(view)
                true
            }
        } else {
            callbacks.onCockpitLongPress?.let { lp ->
                pill.btnOceanNavCockpit.setOnLongClickListener { view ->
                    haptic(view)
                    lp()
                    true
                }
            }
        }
        pill.btnOceanNavWidgets.setOnClickListener { v -> haptic(v); callbacks.onWidgets() }
        pill.btnOceanNavClimate.setOnClickListener { v -> haptic(v); callbacks.onClimate() }
        pill.btnOceanNavMap.setOnClickListener { v -> haptic(v); callbacks.onMap() }
        pill.btnOceanNavSentry.setOnClickListener { v -> haptic(v); callbacks.onSentry() }
        pill.btnOceanNavSettings.setOnClickListener { v -> haptic(v); callbacks.onSettings() }
    }

    fun renderOceanNavPill(
        pill: ViewOceanNavPillBinding,
        active: HmiNavDestination,
        snapshot: VehicleSnapshot
    ) {
        val climateLabel = if (snapshot.acOn) "Clima ${snapshot.acTargetTempC}°C" else "Clima OFF"
        pill.btnOceanNavClimate.text = climateLabel

        val palette = ObsidianTokens.palette(pill.root.context)
        fun styleOceanTab(tv: TextView, selected: Boolean) {
            if (selected) {
                tv.setBackgroundResource(R.drawable.bg_ocean_pill_cyan)
                tv.setTextColor(ObsidianTokens.OCEAN_DEEP)
                tv.typeface = HmiFonts.SANS_BOLD
            } else {
                tv.background = null
                tv.setTextColor(palette.onSurface)
                tv.typeface = HmiFonts.SANS_REGULAR
            }
        }

        styleOceanTab(pill.btnOceanNavCockpit, active == HmiNavDestination.COCKPIT)
        styleOceanTab(pill.btnOceanNavWidgets, active == HmiNavDestination.WIDGETS)
        styleOceanTab(pill.btnOceanNavClimate, active == HmiNavDestination.CLIMATE)
        styleOceanTab(pill.btnOceanNavSettings, active == HmiNavDestination.SETTINGS)

        val mapActive = active == HmiNavDestination.MAP
        if (snapshot.routeRecording && !mapActive) {
            val slopeTxt = snapshot.routeSlopePercent?.let {
                " ${if (it >= 0f) "+" else ""}${"%.0f".format(PT_BR, it)}%"
            }.orEmpty()
            pill.btnOceanNavMap.text = "● Rota$slopeTxt"
            pill.btnOceanNavMap.setBackgroundResource(R.drawable.bg_seg_warm_active)
            pill.btnOceanNavMap.setTextColor(ObsidianTokens.ON_SECONDARY)
            pill.btnOceanNavMap.typeface = HmiFonts.SANS_BOLD
        } else {
            pill.btnOceanNavMap.text = "Mapa"
            styleOceanTab(pill.btnOceanNavMap, mapActive)
        }

        val camerasActive = active == HmiNavDestination.SENTRY
        if (snapshot.dashcamRecording && !camerasActive) {
            pill.btnOceanNavSentry.text = "● REC"
            pill.btnOceanNavSentry.setBackgroundResource(R.drawable.bg_ocean_pill_mint)
            pill.btnOceanNavSentry.setTextColor(ObsidianTokens.OCEAN_DEEP)
            pill.btnOceanNavSentry.typeface = HmiFonts.SANS_BOLD
        } else {
            pill.btnOceanNavSentry.text = "Câmeras"
            styleOceanTab(pill.btnOceanNavSentry, camerasActive)
        }
    }

    fun bindOceanTopBar(topBar: ViewOceanTopBarBinding, callbacks: TopBarCallbacks) {
        bindOceanNavPill(topBar.oceanNavPill, callbacks.nav)
        callbacks.onLeftPillClick?.let { cb ->
            topBar.oceanHeaderLeftPill.setOnClickListener { v -> haptic(v); cb() }
        }
        callbacks.on12vSyncClick?.let { cb ->
            topBar.tvOcean12v.setOnClickListener { v -> haptic(v); cb() }
        }
        if (callbacks.onProfileAnchorClick != null) {
            topBar.btnOceanProfilePill.setOnClickListener { view ->
                haptic(view)
                callbacks.onProfileAnchorClick.invoke(view)
            }
        } else {
            callbacks.onProfileClick?.let { cb ->
                topBar.btnOceanProfilePill.setOnClickListener { v -> haptic(v); cb() }
            }
        }
        callbacks.onVoiceClick?.let { cb ->
            topBar.btnOceanVoice.setOnClickListener { v -> haptic(v); cb() }
        }
        callbacks.onVoiceLongClick?.let { cb ->
            topBar.btnOceanVoice.setOnLongClickListener { view ->
                haptic(view)
                cb()
                true
            }
        }
        if (callbacks.onBydHomeClick != null) {
            topBar.btnOceanBydHome.visibility = View.VISIBLE
            topBar.btnOceanBydHome.setOnClickListener { v -> haptic(v); callbacks.onBydHomeClick.invoke() }
        } else {
            topBar.btnOceanBydHome.visibility = View.GONE
        }
        if (callbacks.onBackClick != null) {
            topBar.btnOceanNavBack.visibility = View.VISIBLE
            topBar.btnOceanNavBack.setOnClickListener { v -> haptic(v); callbacks.onBackClick.invoke() }
        } else {
            topBar.btnOceanNavBack.visibility = View.GONE
            topBar.btnOceanNavBack.setOnClickListener(null)
        }
    }

    fun setOceanBackVisible(topBar: ViewOceanTopBarBinding, visible: Boolean) {
        topBar.btnOceanNavBack.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun renderOceanTopBar(
        topBar: ViewOceanTopBarBinding,
        active: HmiNavDestination,
        snapshot: VehicleSnapshot,
        profileShortCode: String = "P1"
    ) {
        val (freshness, ageMs) = resolveTelemetryFreshness(snapshot)
        val dotRes = when (freshness) {
            TelemetryFreshness.LIVE -> R.drawable.bg_ocean_dot_mint
            TelemetryFreshness.STALE -> R.drawable.bg_ocean_dot_amber
            TelemetryFreshness.OFFLINE -> R.drawable.bg_ocean_dot_muted
        }
        topBar.vOceanStatusDot.setBackgroundResource(dotRes)
        topBar.vOceanStatusDot.contentDescription = when (freshness) {
            TelemetryFreshness.LIVE -> "Telemetria ao vivo"
            TelemetryFreshness.STALE -> "Telemetria desatualizada (${formatAgeLabel(ageMs)})"
            TelemetryFreshness.OFFLINE -> "Telemetria offline"
        }

        val stateSuffix = when (freshness) {
            TelemetryFreshness.LIVE -> ""
            TelemetryFreshness.STALE -> " · ${formatAgeLabel(ageMs)}"
            TelemetryFreshness.OFFLINE -> " · Offline"
        }
        topBar.tvOceanStatusTelemetry.text = "${snapshot.gear} · ${snapshot.outsideTempC}°C$stateSuffix · "
        topBar.tvOcean12v.text = if (freshness == TelemetryFreshness.OFFLINE) {
            "12V --"
        } else {
            "12V ${"%.1f".format(PT_BR, snapshot.battery12vVolts)}V"
        }
        val palette = ObsidianTokens.palette(topBar.root.context)
        topBar.tvOcean12v.setTextColor(
            when (freshness) {
                TelemetryFreshness.LIVE -> palette.mint
                TelemetryFreshness.STALE -> palette.warning
                TelemetryFreshness.OFFLINE -> palette.onSurfaceVariant
            }
        )
        topBar.btnOceanProfilePill.text = profileShortCode
        renderOceanNavPill(topBar.oceanNavPill, active, snapshot)
    }

    fun bindOceanFloatingDock(dock: ViewOceanFloatingDockBinding, callbacks: DockCallbacks) {
        dock.btnOceanWindows.setOnClickListener { view ->
            haptic(view)
            if (callbacks.onWindowsAnchor != null) callbacks.onWindowsAnchor.invoke(view) else callbacks.onWindows()
        }
        dock.btnOceanSunroof.setOnClickListener { view ->
            haptic(view)
            if (callbacks.onSunroofAnchor != null) callbacks.onSunroofAnchor.invoke(view) else callbacks.onSunroof()
        }
        dock.btnOceanTrunk.setOnClickListener { v -> haptic(v); callbacks.onTrunk() }
        dock.btnOceanLocks.setOnClickListener { v -> haptic(v); callbacks.onLocks() }
        dock.btnOceanWaze.setOnClickListener { v -> haptic(v); callbacks.onWaze() }
        callbacks.onWazeLongClick?.let { cb ->
            dock.btnOceanWaze.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
        dock.btnOceanEq.setOnClickListener { v -> haptic(v); callbacks.onToggleBassEq() }
        callbacks.onBassEqLongClick?.let { cb ->
            dock.btnOceanEq.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
        dock.btnOceanSplit.setOnClickListener { v -> haptic(v); callbacks.onSplit() }
        callbacks.onSplitLongClick?.let { cb ->
            dock.btnOceanSplit.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
        if (callbacks.onOverlaysAnchor != null || callbacks.onOverlays != null) {
            dock.btnOceanOverlays.visibility = View.VISIBLE
            dock.btnOceanOverlays.setOnClickListener { view ->
                haptic(view)
                if (callbacks.onOverlaysAnchor != null) callbacks.onOverlaysAnchor.invoke(view) else callbacks.onOverlays?.invoke()
            }
        } else {
            dock.btnOceanOverlays.visibility = View.GONE
        }
    }

    fun renderOceanFloatingDock(
        dock: ViewOceanFloatingDockBinding,
        snapshot: VehicleSnapshot,
        prefs: AppPrefs
    ) {
        val windowsOpen = snapshot.windowsState != WindowState.CLOSED
        dock.btnOceanWindows.setBackgroundResource(
            if (windowsOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        dock.tvOceanWindows.text = if (windowsOpen) snapshot.windowsState.labelPt else "Vidros"
        dock.tvOceanWindows.typeface = HmiFonts.sans(windowsOpen)

        val sunroofOpen = snapshot.sunroofState != SunroofState.CLOSED
        dock.btnOceanSunroof.setBackgroundResource(
            if (sunroofOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        dock.tvOceanSunroof.text = if (sunroofOpen) snapshot.sunroofState.labelPt else "Teto"
        dock.tvOceanSunroof.typeface = HmiFonts.sans(sunroofOpen)

        dock.btnOceanTrunk.setBackgroundResource(
            if (snapshot.trunkOpen) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        dock.tvOceanTrunk.text = if (snapshot.trunkOpen) "Aberto" else "Malas"
        dock.tvOceanTrunk.typeface = HmiFonts.sans(snapshot.trunkOpen)

        dock.btnOceanLocks.setBackgroundResource(
            if (snapshot.doorsLocked) R.drawable.bg_ocean_pill_mint else R.drawable.bg_ocean_pill_ghost
        )
        val lockFg = if (snapshot.doorsLocked) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_INK
        val lockIconFg = if (snapshot.doorsLocked) ObsidianTokens.OCEAN_DEEP else ObsidianTokens.OCEAN_CYAN
        dock.tvOceanLocks.text = if (snapshot.doorsLocked) "Travado" else "Aberto"
        dock.tvOceanLocks.setTextColor(lockFg)
        dock.tvOceanLocks.typeface = HmiFonts.sans(snapshot.doorsLocked)
        dock.ivOceanLocks.imageTintList = ColorStateList.valueOf(lockIconFg)

        val eqOn = prefs.eqEnabled
        dock.btnOceanEq.setBackgroundResource(
            if (eqOn) R.drawable.bg_ocean_pill_active_outline else R.drawable.bg_ocean_pill_ghost
        )
        val eqFg = if (eqOn) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_INK
        dock.tvOceanEq.setTextColor(eqFg)
        dock.tvOceanEq.typeface = HmiFonts.sans(eqOn)
        dock.ivOceanEq.imageTintList = ColorStateList.valueOf(
            if (eqOn) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.OCEAN_MINT
        )

        dock.tvOceanSplit.text = HmiUiUtils.formatSplitButtonLabel(prefs)
    }

    fun bindObsidianTopBar(
        context: Context,
        topBar: ViewObsidianTopBarBinding,
        callbacks: TopBarCallbacks
    ) {
        HmiUiUtils.applyCompoundStartIconSize(
            context,
            listOf(
                topBar.btnNavCockpit,
                topBar.btnToggleBoard,
                topBar.btnNavClimate,
                topBar.btnOpenRouteMap,
                topBar.btnNavSentry,
                topBar.btnOpenSettings
            ),
            sizeDp = 15
        )

        topBar.btnNavCockpit.setOnClickListener { v -> haptic(v); callbacks.nav.onCockpit() }
        if (callbacks.nav.onCockpitLongPressAnchor != null) {
            topBar.btnNavCockpit.setOnLongClickListener { view ->
                haptic(view)
                callbacks.nav.onCockpitLongPressAnchor.invoke(view)
                true
            }
        } else {
            callbacks.nav.onCockpitLongPress?.let { cb ->
                topBar.btnNavCockpit.setOnLongClickListener { v ->
                    haptic(v)
                    cb()
                    true
                }
            }
        }
        topBar.btnToggleBoard.setOnClickListener { v -> haptic(v); callbacks.nav.onWidgets() }
        topBar.btnNavClimate.setOnClickListener { v -> haptic(v); callbacks.nav.onClimate() }
        topBar.btnOpenRouteMap.setOnClickListener { v -> haptic(v); callbacks.nav.onMap() }
        topBar.btnNavSentry.setOnClickListener { v -> haptic(v); callbacks.nav.onSentry() }
        topBar.btnOpenSettings.setOnClickListener { v -> haptic(v); callbacks.nav.onSettings() }

        callbacks.onLeftPillClick?.let { cb -> topBar.btnGreetingArea.setOnClickListener { v -> haptic(v); cb() } }
        if (callbacks.onProfileAnchorClick != null) {
            topBar.btnProfilePill.setOnClickListener { view -> haptic(view); callbacks.onProfileAnchorClick.invoke(view) }
        } else {
            callbacks.onProfileClick?.let { cb -> topBar.btnProfilePill.setOnClickListener { v -> haptic(v); cb() } }
        }
        callbacks.onVoiceClick?.let { cb -> topBar.btnVoice.setOnClickListener { v -> haptic(v); cb() } }
        callbacks.onVoiceLongClick?.let { cb ->
            topBar.btnVoice.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
        callbacks.onBydHomeClick?.let { cb -> topBar.btnBydHome.setOnClickListener { v -> haptic(v); cb() } }
        if (callbacks.onBydHomeClick == null) {
            topBar.btnBydHome.visibility = View.GONE
        }
        if (callbacks.onBackClick != null) {
            topBar.btnObsidianNavBack.visibility = View.VISIBLE
            topBar.btnObsidianNavBack.setOnClickListener { v -> haptic(v); callbacks.onBackClick.invoke() }
        } else {
            topBar.btnObsidianNavBack.visibility = View.GONE
            topBar.btnObsidianNavBack.setOnClickListener(null)
        }
    }

    fun setObsidianBackVisible(topBar: ViewObsidianTopBarBinding, visible: Boolean) {
        topBar.btnObsidianNavBack.visibility = if (visible) View.VISIBLE else View.GONE
    }

    fun renderObsidianTopBar(
        topBar: ViewObsidianTopBarBinding,
        active: HmiNavDestination,
        snapshot: VehicleSnapshot,
        profileShortCode: String = "P1"
    ) {
        topBar.tvTopTemp.text = "${snapshot.outsideTempC}°C"
        topBar.btnProfilePill.text = "$profileShortCode ▾"

        fun styleObsidianTab(tv: TextView, selected: Boolean) {
            tv.setBackgroundResource(if (selected) R.drawable.bg_seg_active else R.drawable.bg_seg_inactive)
            val color = if (selected) ObsidianTokens.ON_PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
            tv.setTextColor(color)
            tv.typeface = HmiFonts.SANS_BOLD
            HmiUiUtils.setCompoundTint(tv, color)
        }

        styleObsidianTab(topBar.btnNavCockpit, active == HmiNavDestination.COCKPIT)
        styleObsidianTab(topBar.btnToggleBoard, active == HmiNavDestination.WIDGETS)
        styleObsidianTab(topBar.btnNavClimate, active == HmiNavDestination.CLIMATE)
        styleObsidianTab(topBar.btnOpenSettings, active == HmiNavDestination.SETTINGS)

        val mapActive = active == HmiNavDestination.MAP
        if (snapshot.routeRecording && !mapActive) {
            val slopeTxt = snapshot.routeSlopePercent?.let {
                " ${if (it >= 0f) "+" else ""}${"%.0f".format(PT_BR, it)}%"
            }.orEmpty()
            topBar.btnOpenRouteMap.text = "● Rota$slopeTxt"
            topBar.btnOpenRouteMap.setBackgroundResource(R.drawable.bg_seg_warm_active)
            topBar.btnOpenRouteMap.setTextColor(ObsidianTokens.ON_SECONDARY)
            HmiUiUtils.setCompoundTint(topBar.btnOpenRouteMap, ObsidianTokens.ON_SECONDARY)
        } else {
            topBar.btnOpenRouteMap.text = "Mapa"
            styleObsidianTab(topBar.btnOpenRouteMap, mapActive)
        }

        val camerasActive = active == HmiNavDestination.SENTRY
        if (snapshot.dashcamRecording && !camerasActive) {
            topBar.btnNavSentry.text = "● REC"
            topBar.btnNavSentry.setBackgroundResource(R.drawable.bg_seg_active)
            val fg = ObsidianTokens.ON_PRIMARY
            topBar.btnNavSentry.setTextColor(fg)
            HmiUiUtils.setCompoundTint(topBar.btnNavSentry, fg)
        } else {
            topBar.btnNavSentry.text = "Câmeras"
            styleObsidianTab(topBar.btnNavSentry, camerasActive)
        }
    }

    fun bindObsidianFooterBar(
        context: Context,
        footer: ViewObsidianFooterBarBinding,
        callbacks: DockCallbacks
    ) {
        HmiUiUtils.applyCompoundStartIconSize(
            context,
            listOf(
                footer.btnQuickWazeSearch,
                footer.btnQuickRevanced,
                footer.btnQuickSplit,
                footer.btnQuickBassToggle
            ),
            sizeDp = 16
        )

        footer.btnQuickWazeSearch.setOnClickListener { v -> haptic(v); callbacks.onWaze() }
        callbacks.onWazeLongClick?.let { cb ->
            footer.btnQuickWazeSearch.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
        if (callbacks.onYouTube != null) {
            footer.btnQuickRevanced.visibility = View.VISIBLE
            footer.btnQuickRevanced.setOnClickListener { v -> haptic(v); callbacks.onYouTube.invoke() }
        } else {
            footer.btnQuickRevanced.visibility = View.GONE
        }

        footer.btnQuickSplit.setOnClickListener { v -> haptic(v); callbacks.onSplit() }
        callbacks.onSplitLongClick?.let { cb ->
            footer.btnQuickSplit.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }

        if (callbacks.onOverlaysAnchor != null || callbacks.onOverlays != null) {
            footer.btnOverlays.visibility = View.VISIBLE
            footer.btnOverlays.setOnClickListener { view ->
                haptic(view)
                if (callbacks.onOverlaysAnchor != null) callbacks.onOverlaysAnchor.invoke(view) else callbacks.onOverlays?.invoke()
            }
        } else {
            footer.btnOverlays.visibility = View.GONE
        }

        footer.btnQuickBassToggle.setOnClickListener { v -> haptic(v); callbacks.onToggleBassEq() }
        callbacks.onBassEqLongClick?.let { cb ->
            footer.btnQuickBassToggle.setOnLongClickListener { v ->
                haptic(v)
                cb()
                true
            }
        }
    }

    fun renderObsidianFooterBar(
        footer: ViewObsidianFooterBarBinding,
        prefs: AppPrefs,
        statusText: String? = null
    ) {
        footer.btnQuickSplit.text = HmiUiUtils.formatSplitButtonLabel(prefs)
        if (statusText != null) {
            footer.tvHeroBodyStatus.text = statusText
        }
        val eqOn = prefs.eqEnabled
        footer.btnQuickBassToggle.setBackgroundResource(
            if (eqOn) R.drawable.bg_shortcut_tile_active else R.drawable.bg_luxury_card
        )
        val bassColor = if (eqOn) ObsidianTokens.PRIMARY else ObsidianTokens.ON_SURFACE_VARIANT
        footer.btnQuickBassToggle.setTextColor(bassColor)
        HmiUiUtils.setCompoundTint(footer.btnQuickBassToggle, bassColor)
    }
}
