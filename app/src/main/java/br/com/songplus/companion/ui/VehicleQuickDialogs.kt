package br.com.songplus.companion.ui

import android.app.Activity
import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import br.com.songplus.companion.R
import br.com.songplus.companion.automation.VehicleAction
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.data.CockpitTheme
import br.com.songplus.companion.data.DriverProfile
import br.com.songplus.companion.data.DriverProfileRepository
import br.com.songplus.companion.data.NavBarRepository
import br.com.songplus.companion.data.SunroofState
import br.com.songplus.companion.data.VehicleSnapshot
import br.com.songplus.companion.data.WindowState
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Single canonical source for vehicle & system quick-action dropdown popovers shared across
 * LauncherActivity, MainActivity, and RouteMapActivity (Mapa & Autonomia).
 *
 * When an [anchorView] is supplied, renders a translucent anchored dropdown popover
 * (above bottom dock buttons / below top bar buttons) following the Oceano Translúcido design.
 * Falls back to [ObsidianDialogs.showOptionList] only when no anchor view is available.
 */
object VehicleQuickDialogs {

    fun showWindowsDialog(
        context: Context,
        anchorView: View? = null,
        snapshot: VehicleSnapshot? = null,
        onAction: (VehicleAction) -> Unit
    ) {
        if (anchorView != null) {
            ActionPopover.toggle(
                context = context,
                anchorView = anchorView,
                widthDp = 296,
                highlightAnchor = true
            ) { _, root, palette ->
                val density = context.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).roundToInt()

                val initialState = snapshot?.windowsState ?: WindowState.CLOSED
                val statusLabel = when (initialState) {
                    WindowState.OPEN -> "4 Abertos"
                    WindowState.VENTED -> "Modo Fresta"
                    WindowState.CLOSED -> "4 Fechados"
                }
                val statusView = ActionPopover.addHeaderRow(
                    context = context,
                    container = root,
                    palette = palette,
                    title = "Vidros do Veículo",
                    statusText = statusLabel,
                    statusColor = palette.mint
                )

                val actionRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                val unitValues = mutableMapOf<String, TextView>()
                val unitLevels = (snapshot?.windowLevels ?: mapOf("FL" to 0, "FR" to 0, "RL" to 0, "RR" to 0)).toMutableMap()

                lateinit var btnOpen: LinearLayout
                lateinit var btnVent: LinearLayout
                lateinit var btnClose: LinearLayout

                fun refreshQuickButtons(active: WindowState) {
                    ActionPopover.applyActionTileStyle(btnOpen, palette, active == WindowState.OPEN)
                    ActionPopover.applyActionTileStyle(btnVent, palette, active == WindowState.VENTED)
                    ActionPopover.applyActionTileStyle(btnClose, palette, active == WindowState.CLOSED)
                    statusView?.text = when (active) {
                        WindowState.OPEN -> "4 Abertos"
                        WindowState.VENTED -> "Modo Fresta"
                        WindowState.CLOSED -> "4 Fechados"
                    }
                    val pct = when (active) {
                        WindowState.OPEN -> 100
                        WindowState.VENTED -> 15
                        WindowState.CLOSED -> 0
                    }
                    listOf("FL", "FR", "RL", "RR").forEach { key ->
                        unitLevels[key] = pct
                        unitValues[key]?.text = "${pct}%"
                    }
                }

                btnOpen = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Abrir",
                    iconRes = R.drawable.ic_arrow_down,
                    active = initialState == WindowState.OPEN
                ) {
                    refreshQuickButtons(WindowState.OPEN)
                    onAction(VehicleAction.WINDOWS_OPEN_ALL)
                }
                btnVent = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Fresta",
                    iconRes = R.drawable.ic_air,
                    active = initialState == WindowState.VENTED
                ) {
                    refreshQuickButtons(WindowState.VENTED)
                    onAction(VehicleAction.WINDOWS_VENT)
                }
                btnClose = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Fechar",
                    iconRes = R.drawable.ic_arrow_up,
                    active = initialState == WindowState.CLOSED
                ) {
                    refreshQuickButtons(WindowState.CLOSED)
                    onAction(VehicleAction.WINDOWS_CLOSE_ALL)
                }

                actionRow.addView(btnOpen, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                actionRow.addView(btnVent, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                actionRow.addView(btnClose, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                root.addView(actionRow)

                ActionPopover.addDivider(context, root)

                fun addUnitPair(
                    leftKey: String,
                    leftLabel: String,
                    leftAction: VehicleAction,
                    rightKey: String,
                    rightLabel: String,
                    rightAction: VehicleAction,
                    bottomMarginDp: Int
                ) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = dp(bottomMarginDp)
                        }
                    }

                    val (leftCell, leftTv) = ActionPopover.createUnitCell(
                        context = context,
                        palette = palette,
                        label = leftLabel,
                        valueText = "${unitLevels[leftKey] ?: 0}%"
                    ) {
                        val nextPct = if ((unitLevels[leftKey] ?: 0) > 0) 0 else 100
                        unitLevels[leftKey] = nextPct
                        unitValues[leftKey]?.text = "${nextPct}%"
                        onAction(leftAction)
                    }
                    unitValues[leftKey] = leftTv

                    val (rightCell, rightTv) = ActionPopover.createUnitCell(
                        context = context,
                        palette = palette,
                        label = rightLabel,
                        valueText = "${unitLevels[rightKey] ?: 0}%"
                    ) {
                        val nextPct = if ((unitLevels[rightKey] ?: 0) > 0) 0 else 100
                        unitLevels[rightKey] = nextPct
                        unitValues[rightKey]?.text = "${nextPct}%"
                        onAction(rightAction)
                    }
                    unitValues[rightKey] = rightTv

                    row.addView(leftCell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                    row.addView(rightCell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    root.addView(row)
                }

                addUnitPair("FL", "Diant. Esq.", VehicleAction.WINDOW_FL_TOGGLE, "FR", "Diant. Dir.", VehicleAction.WINDOW_FR_TOGGLE, bottomMarginDp = 6)
                addUnitPair("RL", "Tras. Esq.", VehicleAction.WINDOW_RL_TOGGLE, "RR", "Tras. Dir.", VehicleAction.WINDOW_RR_TOGGLE, bottomMarginDp = 0)
            }
            return
        }

        val p = ObsidianTokens.palette(context)
        val items = listOf(
            ObsidianDialogs.Option("Fresta 15% (Ventilar)", "Abre levemente os 4 vidros para circulação", "15%", p.cyan) to VehicleAction.WINDOWS_VENT,
            ObsidianDialogs.Option("Abrir Todos os Vidros", "Abertura completa das 4 janelas", "ABRIR", p.mint) to VehicleAction.WINDOWS_OPEN_ALL,
            ObsidianDialogs.Option("Fechar Todos os Vidros", "Fechamento completo das 4 janelas", "FECHAR", p.secondary) to VehicleAction.WINDOWS_CLOSE_ALL,
            ObsidianDialogs.Option("Dianteiro Esquerdo", "Alterna abertura do vidro do motorista", "DE", p.onSurfaceVariant) to VehicleAction.WINDOW_FL_TOGGLE,
            ObsidianDialogs.Option("Dianteiro Direito", "Alterna abertura do vidro do passageiro", "DD", p.onSurfaceVariant) to VehicleAction.WINDOW_FR_TOGGLE,
            ObsidianDialogs.Option("Traseiro Esquerdo", "Alterna abertura do vidro traseiro esquerdo", "TE", p.onSurfaceVariant) to VehicleAction.WINDOW_RL_TOGGLE,
            ObsidianDialogs.Option("Traseiro Direito", "Alterna abertura do vidro traseiro direito", "TD", p.onSurfaceVariant) to VehicleAction.WINDOW_RR_TOGGLE
        )
        ObsidianDialogs.showOptionList(
            context = context,
            title = "Controle de Vidros",
            subtitle = "Song Plus DM-i 2024 · Acionamento via autoservice BYD",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            onAction(items[which].second)
        }
    }

    fun showSunroofDialog(
        context: Context,
        anchorView: View? = null,
        snapshot: VehicleSnapshot? = null,
        onAction: (VehicleAction) -> Unit
    ) {
        if (anchorView != null) {
            ActionPopover.toggle(
                context = context,
                anchorView = anchorView,
                widthDp = 296,
                highlightAnchor = true
            ) { _, root, palette ->
                val density = context.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).roundToInt()

                val initialState = snapshot?.sunroofState ?: SunroofState.CLOSED
                val statusView = ActionPopover.addHeaderRow(
                    context = context,
                    container = root,
                    palette = palette,
                    title = "Teto Solar",
                    statusText = initialState.labelPt,
                    statusColor = palette.mint
                )

                val actionRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }

                lateinit var btnOpen: LinearLayout
                lateinit var btnTilt: LinearLayout
                lateinit var btnClose: LinearLayout

                fun refreshSunroofButtons(active: SunroofState) {
                    ActionPopover.applyActionTileStyle(btnOpen, palette, active == SunroofState.OPEN)
                    ActionPopover.applyActionTileStyle(btnTilt, palette, active == SunroofState.TILTED)
                    ActionPopover.applyActionTileStyle(btnClose, palette, active == SunroofState.CLOSED)
                    statusView?.text = active.labelPt
                }

                btnOpen = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Abrir",
                    iconRes = R.drawable.ic_arrow_up,
                    active = initialState == SunroofState.OPEN
                ) {
                    refreshSunroofButtons(SunroofState.OPEN)
                    onAction(VehicleAction.SUNROOF_OPEN)
                }
                btnTilt = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "25%",
                    iconRes = R.drawable.ic_air,
                    active = initialState == SunroofState.TILTED
                ) {
                    refreshSunroofButtons(SunroofState.TILTED)
                    onAction(VehicleAction.SUNROOF_TILT)
                }
                btnClose = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Fechar",
                    iconRes = R.drawable.ic_arrow_down,
                    active = initialState == SunroofState.CLOSED
                ) {
                    refreshSunroofButtons(SunroofState.CLOSED)
                    onAction(VehicleAction.SUNROOF_CLOSE)
                }

                actionRow.addView(btnOpen, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                actionRow.addView(btnTilt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                actionRow.addView(btnClose, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                root.addView(actionRow)

                ActionPopover.addDivider(context, root)

                ActionPopover.addHeaderRow(
                    context = context,
                    container = root,
                    palette = palette,
                    title = "Cortina Elétrica",
                    statusText = if (snapshot?.sunshadeOpen == true) "Aberta" else "Fechada",
                    statusColor = palette.onSurfaceVariant
                )

                val shadeRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                }
                val shadeOpenBtn = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Abrir",
                    iconRes = R.drawable.ic_sunshade,
                    active = snapshot?.sunshadeOpen == true
                ) {
                    onAction(VehicleAction.SUNSHADE_OPEN)
                }
                val shadeCloseBtn = ActionPopover.createActionTile(
                    context = context,
                    palette = palette,
                    label = "Fechar",
                    iconRes = R.drawable.ic_sunshade,
                    active = snapshot?.sunshadeOpen != true
                ) {
                    onAction(VehicleAction.SUNSHADE_CLOSE)
                }
                shadeRow.addView(shadeOpenBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                shadeRow.addView(shadeCloseBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                root.addView(shadeRow)
            }
            return
        }

        val p = ObsidianTokens.palette(context)
        val items = listOf(
            ObsidianDialogs.Option("Abrir Teto Solar (Sky Window)", "Desliza o vidro panorâmico totalmente", "ABRIR", p.mint) to VehicleAction.SUNROOF_OPEN,
            ObsidianDialogs.Option("Bascular Teto Solar (Tilt 25%)", "Eleva a traseira do vidro para ventilação", "25%", p.cyan) to VehicleAction.SUNROOF_TILT,
            ObsidianDialogs.Option("Fechar Teto Solar", "Fecha completamente o vidro panorâmico", "FECHAR", p.secondary) to VehicleAction.SUNROOF_CLOSE,
            ObsidianDialogs.Option("Abrir Cortina do Teto", "Recolhe a cortina elétrica solar", "ABRIR", p.mint) to VehicleAction.SUNSHADE_OPEN,
            ObsidianDialogs.Option("Fechar Cortina do Teto", "Fecha a cortina elétrica solar", "FECHAR", p.secondary) to VehicleAction.SUNSHADE_CLOSE
        )
        ObsidianDialogs.showOptionList(
            context = context,
            title = "Teto Solar Panorâmico",
            subtitle = "Sky Window & Cortina elétrica BYD",
            options = items.map { it.first },
            cancelText = "Fechar"
        ) { which ->
            onAction(items[which].second)
        }
    }

    fun showDriverProfileDialog(
        context: Context,
        scope: LifecycleCoroutineScope,
        prefs: AppPrefs,
        profileRepo: DriverProfileRepository,
        companionService: CompanionService?,
        anchorView: View? = null,
        onProfileApplied: (chosen: DriverProfile, summary: String?) -> Unit
    ) {
        val profiles = profileRepo.loadAll()
        val activeId = profileRepo.getActive(prefs).id
        val applyChosen = { chosen: DriverProfile ->
            profileRepo.setActive(chosen.id, prefs)
            if (companionService != null) {
                scope.launch {
                    val report = companionService.vehicleController.applyDriverProfile(chosen)
                    companionService.audioManager.applyPreset(chosen.eqPreset)
                    companionService.audioManager.setBassStrength(chosen.bassBoostStrength)
                    onProfileApplied(chosen, report.summary)
                }
            } else {
                onProfileApplied(chosen, "Perfil ativo: ${chosen.name}")
            }
        }

        if (anchorView != null) {
            ActionPopover.toggle(
                context = context,
                anchorView = anchorView,
                widthDp = 310,
                highlightAnchor = true
            ) { popup, root, palette ->
                val density = context.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).roundToInt()

                val activeIdx = profiles.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
                ActionPopover.addHeaderRow(
                    context = context,
                    container = root,
                    palette = palette,
                    title = "Perfil de Motorista",
                    statusText = "P${activeIdx + 1}",
                    statusColor = palette.mint
                )

                profiles.forEachIndexed { idx, prof ->
                    val regenLabel = if (prof.highRegen) "Regen Alto" else "Regen Padrão"
                    val isSelected = prof.id == activeId
                    val row = ActionPopover.createOptionRow(
                        context = context,
                        palette = palette,
                        title = prof.name,
                        subtitle = "${prof.driveMode} · $regenLabel · Faixa ${prof.laneAssistMode}",
                        badge = if (isSelected) "P${idx + 1} · ATIVO" else "P${idx + 1}",
                        badgeColor = if (isSelected) palette.mint else palette.onSurfaceVariant,
                        selected = isSelected
                    ) {
                        popup.dismiss()
                        applyChosen(prof)
                    }
                    root.addView(
                        row,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx < profiles.lastIndex) bottomMargin = dp(6)
                        }
                    )
                }
            }
            return
        }

        val p = ObsidianTokens.palette(context)
        val options = profiles.mapIndexed { idx, prof ->
            val regenLabel = if (prof.highRegen) "Regen Alto" else "Regen Padrão"
            val isSelected = prof.id == activeId
            ObsidianDialogs.Option(
                title = prof.name,
                subtitle = "${prof.driveMode} · $regenLabel · Faixa ${prof.laneAssistMode} · EQ ${prof.eqPreset}",
                badge = if (isSelected) "P${idx + 1} · ATIVO" else "P${idx + 1}",
                badgeColor = if (isSelected) p.mint else p.onSurfaceVariant,
                selected = isSelected
            )
        }
        ObsidianDialogs.showOptionList(
            context = context,
            title = "Selecionar Perfil de Motorista",
            subtitle = "Aplica modo de condução, regen, assistentes, EQ e Bass Boost",
            options = options,
            cancelText = "Cancelar"
        ) { which ->
            applyChosen(profiles[which])
        }
    }

    fun showCockpitThemeDialog(
        context: Context,
        prefs: AppPrefs,
        showRoadPreviewToggle: Boolean = false,
        inRoadMode: Boolean = false,
        anchorView: View? = null,
        onThemeSelected: (CockpitTheme) -> Unit,
        onToggleRoadPreview: (() -> Unit)? = null
    ) {
        val current = prefs.activeCockpitTheme
        val themes = CockpitTheme.entries

        if (anchorView != null) {
            ActionPopover.toggle(
                context = context,
                anchorView = anchorView,
                widthDp = 316,
                highlightAnchor = false
            ) { popup, root, palette ->
                val density = context.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).roundToInt()

                ActionPopover.addHeaderRow(
                    context = context,
                    container = root,
                    palette = palette,
                    title = "Tema do Cockpit",
                    statusText = if (current == CockpitTheme.OCEAN_SPATIAL) "Oceano" else "Obsidian",
                    statusColor = palette.cyan
                )

                themes.forEachIndexed { idx, theme ->
                    val selected = theme == current
                    val row = ActionPopover.createOptionRow(
                        context = context,
                        palette = palette,
                        title = theme.titlePt,
                        subtitle = theme.descriptionPt,
                        badge = if (selected) "ATIVO" else theme.badgePt,
                        badgeColor = if (theme == CockpitTheme.OCEAN_SPATIAL) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.PRIMARY,
                        selected = selected
                    ) {
                        popup.dismiss()
                        prefs.cockpitTheme = theme.key
                        onThemeSelected(theme)
                    }
                    root.addView(
                        row,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            bottomMargin = dp(6)
                        }
                    )
                }

                if (showRoadPreviewToggle && current == CockpitTheme.OCEAN_SPATIAL && onToggleRoadPreview != null) {
                    ActionPopover.addDivider(context, root)
                    val toggleRow = ActionPopover.createOptionRow(
                        context = context,
                        palette = palette,
                        title = if (inRoadMode) "Voltar ao Modo Estacionado (P)" else "Testar Modo Estrada (D)",
                        subtitle = "Alterna automaticamente ao engatar D ou P",
                        badge = if (inRoadMode) "EM D" else "EM P",
                        badgeColor = ObsidianTokens.OCEAN_MINT,
                        selected = false
                    ) {
                        popup.dismiss()
                        onToggleRoadPreview()
                    }
                    root.addView(toggleRow)
                }
            }
            return
        }

        val options = buildList {
            themes.forEach { theme ->
                val selected = theme == current
                add(
                    ObsidianDialogs.Option(
                        title = theme.titlePt,
                        subtitle = theme.descriptionPt,
                        badge = if (selected) "ATIVO" else theme.badgePt,
                        badgeColor = if (theme == CockpitTheme.OCEAN_SPATIAL) ObsidianTokens.OCEAN_CYAN else ObsidianTokens.PRIMARY,
                        selected = selected
                    )
                )
            }
            if (showRoadPreviewToggle && current == CockpitTheme.OCEAN_SPATIAL && onToggleRoadPreview != null) {
                add(
                    ObsidianDialogs.Option(
                        title = if (inRoadMode) "Voltar ao Modo Estacionado (P)" else "Testar Modo Estrada (Marcha D)",
                        subtitle = "No carro real alterna automaticamente ao engatar D ou P",
                        badge = if (inRoadMode) "EM D" else "EM P",
                        badgeColor = ObsidianTokens.OCEAN_MINT
                    )
                )
            }
        }
        ObsidianDialogs.showOptionList(
            context = context,
            title = "Tema do Cockpit",
            subtitle = "Alterne entre o palco espacial padrão e o painel detalhado",
            options = options,
            cancelText = "Fechar"
        ) { which ->
            if (which < themes.size) {
                val chosen = themes[which]
                prefs.cockpitTheme = chosen.key
                onThemeSelected(chosen)
            } else {
                onToggleRoadPreview?.invoke()
            }
        }
    }

    fun showOverlaysDialog(
        activity: Activity,
        rootView: View,
        scope: LifecycleCoroutineScope,
        prefs: AppPrefs,
        companionService: CompanionService?,
        includeNavBarOptions: Boolean = true,
        anchorView: View? = null,
        onChanged: (message: String?) -> Unit = {}
    ) {
        val offset = if (includeNavBarOptions) 0 else 2
        val handleSelection = { rawWhich: Int ->
            when (rawWhich + offset) {
                0 -> {
                    val next = !prefs.customNavBarEnabled
                    if (companionService != null) {
                        scope.launch {
                            val (_, msg) = companionService.setCustomNavBarEnabled(next)
                            SystemNavBarController.applyActivityBottomBarInsets(activity, rootView, prefs)
                            onChanged(msg)
                        }
                    } else {
                        prefs.customNavBarEnabled = next
                        SystemNavBarController.applyActivityBottomBarInsets(activity, rootView, prefs)
                        onChanged("Barra inferior atualizada.")
                    }
                }
                1 -> {
                    val repo = companionService?.navBarRepo ?: NavBarRepository(activity)
                    NavBarConfigDialog.show(activity, prefs, repo) {
                        companionService?.syncCustomNavBar(applySystemHide = true)
                        SystemNavBarController.applyActivityBottomBarInsets(activity, rootView, prefs)
                        onChanged(null)
                    }
                }
                2 -> {
                    prefs.floatingQuickButtonEnabled = !prefs.floatingQuickButtonEnabled
                    companionService?.syncOverlays()
                    onChanged("Overlays atualizados.")
                }
                3 -> {
                    prefs.floatingTelemetryEnabled = !prefs.floatingTelemetryEnabled
                    companionService?.syncOverlays()
                    onChanged("Overlays atualizados.")
                }
                4 -> {
                    prefs.splitResizeHandleEnabled = !prefs.splitResizeHandleEnabled
                    companionService?.syncOverlays()
                    onChanged("Overlays atualizados.")
                }
                else -> {}
            }
        }

        val p = ObsidianTokens.palette(activity)
        val options = buildList {
            if (includeNavBarOptions) {
                add(
                    ObsidianDialogs.Option(
                        title = "Barra Inferior do Android",
                        subtitle = "Substituir botões do sistema",
                        badge = if (prefs.customNavBarEnabled) "ON" else "OFF",
                        badgeColor = if (prefs.customNavBarEnabled) p.mint else p.onSurfaceVariant,
                        selected = prefs.customNavBarEnabled
                    )
                )
                add(
                    ObsidianDialogs.Option(
                        title = "Personalizar Barra Inferior",
                        subtitle = "Editar botões e ordem",
                        badge = "EDITAR",
                        badgeColor = p.cyan
                    )
                )
            }
            add(
                ObsidianDialogs.Option(
                    title = "Quick Button Flutuante",
                    subtitle = "Botão rápido sobre outros apps",
                    badge = if (prefs.floatingQuickButtonEnabled) "ON" else "OFF",
                    badgeColor = if (prefs.floatingQuickButtonEnabled) p.mint else p.onSurfaceVariant,
                    selected = prefs.floatingQuickButtonEnabled
                )
            )
            add(
                ObsidianDialogs.Option(
                    title = "Mini-Janela Telemetria",
                    subtitle = "SoC e autonomia em overlay",
                    badge = if (prefs.floatingTelemetryEnabled) "ON" else "OFF",
                    badgeColor = if (prefs.floatingTelemetryEnabled) p.mint else p.onSurfaceVariant,
                    selected = prefs.floatingTelemetryEnabled
                )
            )
            add(
                ObsidianDialogs.Option(
                    title = "Alça de Redimensionamento",
                    subtitle = "Divisor arrastável do Split",
                    badge = if (prefs.splitResizeHandleEnabled) "ON" else "OFF",
                    badgeColor = if (prefs.splitResizeHandleEnabled) p.mint else p.onSurfaceVariant,
                    selected = prefs.splitResizeHandleEnabled
                )
            )
        }

        if (anchorView != null) {
            ActionPopover.toggle(
                context = activity,
                anchorView = anchorView,
                widthDp = 310,
                highlightAnchor = true
            ) { popup, root, palette ->
                val density = activity.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * density).roundToInt()

                ActionPopover.addHeaderRow(
                    context = activity,
                    container = root,
                    palette = palette,
                    title = if (includeNavBarOptions) "Overlays & Barra" else "Overlays Flutuantes"
                )

                options.forEachIndexed { idx, opt ->
                    val row = ActionPopover.createOptionRow(
                        context = activity,
                        palette = palette,
                        title = opt.title,
                        subtitle = opt.subtitle,
                        badge = opt.badge,
                        badgeColor = opt.badgeColor,
                        selected = opt.selected
                    ) {
                        popup.dismiss()
                        handleSelection(idx)
                    }
                    root.addView(
                        row,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx < options.lastIndex) bottomMargin = dp(6)
                        }
                    )
                }
            }
            return
        }

        ObsidianDialogs.showOptionList(
            context = activity,
            title = if (includeNavBarOptions) "Janelas Flutuantes & Barra Inferior" else "Overlays Flutuantes",
            subtitle = "Requer permissão 'Sobrepor a outros apps'",
            options = options,
            cancelText = "Fechar"
        ) { rawWhich ->
            handleSelection(rawWhich)
        }
    }
}
