# Obsidian Graphite HMI — Design System Standard

> Fonte canônica: Stitch Project **App UI Modernization Overhaul** (`12367769268150284243`).
> Este documento define o padrão visual obrigatório para **todas** as telas, diálogos, widgets, overlays e módulos (`:app` e `:mobile`) do **Song Plus Companion** (BYD Song Plus DM-i 2024 · DiLink 3.0).

## Princípios

- **Automotivo anti-reflexo (Noturno padrão + Sol Forte opt-in):** Tema padrão dark-only para evitar ofuscamento à noite (nunca `#000000` puro). Em incidência solar direta, o usuário pode ativar o preset **Sol Forte / Dia Alto-Contraste** (`AppPrefs.highContrastDayMode` / `PALETTE_OCEAN_DAY` / `PALETTE_OBSIDIAN_DAY`, nunca `#FFFFFF` puro).
- **Hierarquia tonal plana:** Separação via camadas (`surface` → `surface-container-low` → `surface-container` → `surface-container-high`) com bordas hairline de `1dp` (`#2E3036`). Sem sombras pesadas, sem glows radiais e sem glassmorphism borrado.
- **Precision Chamfer:** `12dp` para cards/painéis, `8dp` para botões/controles/tiles, `6dp` para itens internos de abas/segmentados e `999dp` para chips, status pills e switches.
- **Alvos de toque seguros (`res/values/dimens.xml`):**
  - `car_min_touch = 48dp` (ações primárias em tela veicular)
  - `car_road_touch = 56dp` (ações críticas em Modo Estrada `D`)
  - `car_compact_touch = 40dp` (controles segmentados agrupados em trilhos)
- **Estados honestos & zero otimismo falso:** indicador de frescor de telemetria (`vOceanStatusDot`) alternando `LIVE` (verde), `STALE` (âmbar) e `OFFLINE` (cinza); em `OFFLINE`, números exibem `--` (sem dados mock). Botões de comando exibem `ENVIANDO`, bloqueiam duplo-toque (`inFlightActions`) e disparam háptico `VIRTUAL_KEY`.
- **Zero drift:** Sempre referencie `@color/obsidian_*`, `@dimen/car_*`/`@dimen/obsidian_*`, `@style/Widget.SongPlus.*`, `@drawable/bg_*` ou `ObsidianTokens.*` / `HmiFonts.*` em Kotlin (sem hex hardcoded em overlays/popovers e sem `px` crus no lugar de `dp`).

## Paleta Semântica

| Token | Hex | Resource (`colors.xml`) | Uso |
| :--- | :--- | :--- | :--- |
| Primary | `#4EDEA3` | `obsidian_primary` | Sistemas ativos, CTAs principais, prontidão elétrica, `AUTO`/PM2.5 |
| On Primary | `#003824` | `obsidian_on_primary` | Texto/ícone sobre fundo `primary` |
| Primary Container | `#10B981` | `obsidian_primary_container` | Estado hover/pressed ou tile travado ativo |
| On Primary Container | `#002B1B` | `obsidian_on_primary_container` | Texto/ícone sobre `primary_container` |
| Secondary (Térmico Quente) | `#FFB95F` | `obsidian_secondary` | Combustível DM-i, **aquecimento de bancos dianteiros, desembaçador diant./tras., preset `HI`**, status `STALE` |
| On Secondary | `#472A00` | `obsidian_on_secondary` | Texto/ícone sobre `secondary` |
| Secondary Container | `#EE9800` | `obsidian_secondary_container` | Estado ativo quente (`bg_ocean_btn_amber_sm`) |
| On Secondary Container | `#3B2300` | `obsidian_on_secondary_container` | Texto/ícone sobre `secondary_container` |
| EV Cyan (Térmico Frio) | `#38BDF8` | `obsidian_ev_cyan` | A/C, ventilação, alcance elétrico, regeneração |
| On EV Cyan | `#082F49` | `obsidian_on_ev_cyan` | Texto/ícone sobre `ev_cyan` |
| Tertiary | `#FFB3AF` | `obsidian_tertiary` | Acentos suaves de alerta |
| Success | `#22C55E` | `obsidian_success` | `LIVE`, online, saudável, econômico |
| Warning | `#F59E0B` | `obsidian_warning` | Atenção, `STALE`, standby, demo |
| Error | `#FFB4AB` | `obsidian_error` | Erros, ações destrutivas (desligar bancos, excluir) |
| Error Container | `#93000A` | `obsidian_error_container` | Fundo de alerta crítico |
| Background | `#0B0E13` | `obsidian_bg` | Fundo global / barra superior e dock |
| Surface | `#111319` | `obsidian_surface` | Palco principal |
| Surface Container Low | `#191C21` | `obsidian_surface_low` | Trilhos de abas, inputs, tiles em repouso |
| Surface Container | `#1D2025` | `obsidian_surface_card` | Cards padrão e painéis |
| Surface Container High | `#272A30` | `obsidian_surface_high` | Botões secundários, controles +/-, hover |
| Surface Container Highest | `#32353A` | `obsidian_surface_highest` | Trilhos de progresso, switches desligados |
| On Surface | `#E1E2E9` | `obsidian_on_surface` | Texto principal |
| On Surface Variant | `#A9ABB2` | `obsidian_on_surface_variant` | Texto secundário, rótulos |
| Outline | `#75777D` | `obsidian_outline` | Ícones neutros / contorno focado |
| Outline Variant | `#2E3036` | `obsidian_outline_variant` | Bordas hairline `1dp` e divisores |

### Semântica Térmica Obrigatória (Clima & Bancos Dianteiros)
- **Âmbar quente (`bg_ocean_btn_amber_sm` / `#FFB95F`):** Aquecimento de bancos (motorista/passageiro), desembaçador dianteiro/traseiro e preset `HI`.
- **Ciano frio (`#38BDF8`):** A/C, ventilação de bancos dianteiros, `Max Cool` e regeneração.
- **Menta (`#4EDEA3`):** `AUTO` e purificador PM2.5.

### Preset Sol Forte / Dia Alto-Contraste
- Drawables dedicados: `bg_ocean_glass_card_day.xml`, `bg_ocean_glass_pill_day.xml`, `bg_ocean_stage_scrim_day.xml`, `bg_ocean_dot_amber.xml`, `bg_ocean_dot_muted.xml`.
- Cards noturnos reforçados para anti-reflexo: `bg_ocean_glass_card.xml` (92% opacidade) e `bg_ocean_glass_pill.xml` (90%).

## Tipografia

- **UI / Display:** `Manrope` (fallback nativo Android `sans-serif` / `sans-serif-light` via `HmiFonts.kt`).
- **Telemetria / Números:** `Roboto Mono` (`monospace` + `tnum` para alinhamento tabular sem tremor).

| Papel | Tamanho | Peso | Uso |
| :--- | :--- | :--- | :--- |
| Display LG | `56sp` (`32sp` mobile) | Light (300) | Autonomia total, temperaturas de zona |
| Headline LG | `28sp` | Bold (700) | KPIs de consumo |
| Headline MD | `20sp` | Bold (700) | Títulos de tela / modais |
| Title MD | `16sp` | SemiBold (600) | Cabeçalhos de card |
| Body MD | `14sp` | Medium (500) | Conteúdo descritivo |
| Label LG | `13sp` | SemiBold/Bold | Botões, abas, tiles |
| Label SM | `11–12sp` | Bold (uppercase) | Subtítulos de seção, chips de status |
| Mono LG / MD | `22sp` / `14sp` | SemiBold / Medium | Velocidade, tensão 12V, TPMS, km/L, horário |

## Formas, Espaçamento & Idioma
- **Raios:** `sm = 6dp`, `control = 8dp`, `card = 12dp`, `lg = 16dp`, `full = 999dp`.
- **Espaçamento:** `xs = 4dp`, `sm = 8dp`, `md = 12dp`, `lg = 16dp`, `xl = 24dp`, `page_margin = 20dp`.
- **PT-BR direto:** vírgula decimal (`19,2 km/L`, `13,7 V`, `2,47 bar`), `\u00A0` (NBSP) antes de unidades no mobile, e rótulo **`Protegidos / Clipes Salvos`** (sem `SENTINELA` 24/7).
- **Toasts (`AppToast`):** severidades `INFO`/`SUCCESS`/`WARNING`/`ERROR`, `topMargin` dinâmico abaixo do header (`statusBar + header + 14dp`).

## Temas do Cockpit & Barra Inferior (`:app`)

1. **Oceano Translúcido (`OCEAN_SPATIAL` — Padrão):** palco espacial 3D em tela cheia com dois sub-layouts automáticos:
   - **Estacionado (`P` / `R` / `N`):** cápsulas superiores (`Alcance Total`, navegação com `btnOceanBydHome`, `Propulsão DM-i`), dock flutuante (incl. `btnOceanOverlays`) e widgets de mídia reais (`MediaSessionHub`, barra oculta quando sem metadados).
   - **Modo Estrada (`D` — reativado):** acionado por `gear == "D"` ou `speedKmh >= 5 km/h` (debounce `1,2 s`), sem YouTube em `D`, alvos `50–56dp` e preview opcional no seletor de tema.
2. **Obsidian Detalhado (`OBSIDIAN_DETAILED` — Secundário):** cockpit 3 colunas com `ConsumptionSparklineView` (vazio em `OFFLINE`), TPMS, 12V, carroceria, condução, ADAS e Meta SoC.
3. **Barra Inferior Customizada (`BYD_DRIVER_8` padrão):** 8 atalhos ancorados ao lado do motorista à esquerda (`Voltar`, `Home`, `Waze`, `Split`, `Clima`, `Mídia`, `Voz`, `Apps`), rótulos `11sp`, colapso `48dp` (`BYD_FULL` continua disponível como preset).

## Mapeamento de Telas
1. **Cockpit DM-i** → `activity_launcher.xml`, `view_ocean_top_bar.xml`, `view_ocean_floating_dock.xml`, `LauncherActivity.kt`, `HmiShellController.kt`, `ConsumptionSparklineView.kt`
2. **Clima & Bancos Dianteiros** → `dialog_climate_seats.xml`, `layout_ocean_climate_seats.xml`, `ClimateAndSeatsDialog.kt`
3. **Widgets & Dock** → `item_launcher_widget.xml`, `LauncherWidgetAdapter.kt` (`DiffUtil`), `WidgetModels.kt`
4. **Configurações & Sistema** → `activity_main.xml`, `MainActivity.kt`, `NavBarConfigDialog.kt`, `SplitDialogs.kt`, `OtaUpdateDialog.kt`
5. **Mapa de Rotas, Inclinação & Autonomia** → `activity_route_map.xml`, `RouteMapActivity.kt`, `RouteProfileChartView.kt`, `AutonomyPanel.kt`, `AutonomyDualGaugeView.kt`, `AutonomyTrendChartView.kt`
6. **Câmeras (`D → P` & Protegidos)** → `SentryActivity.kt`, `ClipPlayerActivity.kt`, `CamerasTabController.kt`
7. **Overlays, Web & Mobile** → `CustomNavBarOverlay.kt`, `FloatingOverlayManager.kt`, `SplitAppOverlay.kt`, `SplitResizeOverlay.kt`, `ActionPopover.kt`, `AppToast.kt`, `WebDashboardServer.kt` (SSE + MJPEG) e módulo `:mobile`.
