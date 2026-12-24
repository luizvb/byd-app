# Obsidian Graphite HMI — Design System Standard

> Fonte canônica: Stitch Project **App UI Modernization Overhaul** (`12367769268150284243`).
> Este documento define o padrão visual obrigatório para **todas** as telas, diálogos, widgets, overlays e módulos (`:app` e `:mobile`) do **Song Plus Companion** (BYD Song Plus DM-i 2024 · DiLink 3.0).

## Princípios

- **Dark-only automotivo:** Reduz reflexos e ofuscamento na cabine. Nunca use `#000000` puro.
- **Hierarquia tonal plana:** Separação via camadas de grafite-carbono (`surface` → `surface-container-low` → `surface-container` → `surface-container-high`) com bordas hairline de `1dp` (`#2E3036`). Sem sombras pesadas, sem glows radiais e sem glassmorphism borrado.
- **Precision Chamfer:** `12dp` para cards/painéis, `8dp` para botões/controles/tiles, `6dp` para itens internos de abas/segmentados e `999dp` para chips, status pills e switches.
- **Alvos de toque seguros:** Mínimo `48dp` para ações primárias em tela veicular (controles segmentados compactos `40–44dp` quando agrupados em trilhos).
- **Zero drift:** Sempre referencie `@color/obsidian_*`, `@dimen/obsidian_*`, `@style/Widget.SongPlus.*`, `@drawable/bg_*` ou `ObsidianTokens.*` em Kotlin.

## Paleta Semântica

| Token | Hex | Resource (`colors.xml`) | Uso |
| :--- | :--- | :--- | :--- |
| Primary | `#4EDEA3` | `obsidian_primary` | Sistemas ativos, CTAs principais, prontidão elétrica, segmentado ativo |
| On Primary | `#003824` | `obsidian_on_primary` | Texto/ícone sobre fundo `primary` |
| Primary Container | `#10B981` | `obsidian_primary_container` | Estado hover/pressed ou tile travado ativo |
| On Primary Container | `#002B1B` | `obsidian_on_primary_container` | Texto/ícone sobre `primary_container` |
| Secondary | `#FFB95F` | `obsidian_secondary` | Combustível DM-i, aquecimento de bancos, calor térmico |
| On Secondary | `#472A00` | `obsidian_on_secondary` | Texto/ícone sobre `secondary` |
| Secondary Container | `#EE9800` | `obsidian_secondary_container` | Estado ativo quente (desembaçador, aquecimento) |
| On Secondary Container | `#3B2300` | `obsidian_on_secondary_container` | Texto/ícone sobre `secondary_container` |
| EV Cyan | `#38BDF8` | `obsidian_ev_cyan` | A/C, ventilação, alcance elétrico, regeneração |
| On EV Cyan | `#082F49` | `obsidian_on_ev_cyan` | Texto/ícone sobre `ev_cyan` |
| Tertiary | `#FFB3AF` | `obsidian_tertiary` | Acentos suaves de alerta |
| Success | `#22C55E` | `obsidian_success` | Online, saudável, econômico |
| Warning | `#F59E0B` | `obsidian_warning` | Atenção, standby, demo |
| Error | `#FFB4AB` | `obsidian_error` | Erros, ações destrutivas (desligar bancos, excluir) |
| Error Container | `#93000A` | `obsidian_error_container` | Fundo de alerta crítico |
| Background | `#0B0E13` | `obsidian_bg` | Fundo global / barra superior e dock (`surface_container_lowest`) |
| Surface | `#111319` | `obsidian_surface` | Palco principal |
| Surface Container Low | `#191C21` | `obsidian_surface_low` | Trilhos de abas, inputs, tiles em repouso |
| Surface Container | `#1D2025` | `obsidian_surface_card` | Cards padrão e painéis |
| Surface Container High | `#272A30` | `obsidian_surface_high` | Botões secundários, controles +/-, hover |
| Surface Container Highest | `#32353A` | `obsidian_surface_highest` | Trilhos de progresso, switches desligados |
| On Surface | `#E1E2E9` | `obsidian_on_surface` | Texto principal |
| On Surface Variant | `#A9ABB2` | `obsidian_on_surface_variant` | Texto secundário, rótulos |
| Outline | `#75777D` | `obsidian_outline` | Ícones neutros / contorno focado |
| Outline Variant | `#2E3036` | `obsidian_outline_variant` | Bordas hairline `1dp` e divisores |

## Tipografia

- **UI / Display:** `Manrope` (fallback nativo Android `sans-serif` / `sans-serif-light` sem depender de Google Play Services).
- **Telemetria / Números:** `Roboto Mono` (fallback nativo Android `monospace` + `android:fontFeatureSettings="tnum"` para alinhamento tabular sem tremor).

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

## Formas & Espaçamento

- **Raios:** `obsidian_radius_sm = 6dp`, `obsidian_radius_control = 8dp`, `obsidian_radius_card = 12dp`, `obsidian_radius_lg = 16dp`, `obsidian_radius_full = 999dp`.
- **Espaçamento:** `xs = 4dp`, `sm = 8dp`, `md = 12dp`, `lg = 16dp`, `xl = 24dp`, `page_margin = 20dp`.
- **Borda padrão:** `1dp` solid `#2E3036`.

## Voz, Idioma e Unidades

- Português (PT-BR), verbos diretos e curtos (`Testar Split`, `Zerar viagem`, `Salvar evento`).
- Vírgula decimal (`19,2 km/L`, `13,7 V`, `2,47 bar`).

## Mapeamento de Telas (Stitch → Repositório)

1. **Cockpit DM-i (Principal)** → `activity_launcher.xml` (`luxuryCockpitContainer`) + `LauncherActivity.kt` + `ConsumptionSparklineView.kt`
2. **Clima & Bancos** → `dialog_climate_seats.xml` + `ClimateAndSeatsDialog.kt`
3. **Widgets & Dock** → `activity_launcher.xml` (`widgetsBoardContainer`) + `item_launcher_widget.xml` + `LauncherWidgetAdapter.kt` + `WidgetModels.kt`
4. **Configurações & Sistema** → `activity_main.xml` + `MainActivity.kt` + `SplitDialogs.kt` + `NavBarConfigDialog.kt` + `OtaUpdateDialog.kt`
5. **Mapa de Rotas & Inclinação** → `activity_route_map.xml` + `RouteMapActivity.kt` + `RouteProfileChartView.kt` + `RouteModels.kt`
6. **Telas complementares padronizadas** → `activity_autonomy.xml` + `AutonomyActivity.kt` + `AutonomyDualGaugeView.kt` + `AutonomyTrendChartView.kt` + `TripDialogs.kt` + overlays (`CustomNavBarOverlay.kt`, `FloatingOverlayManager.kt`, `SplitAppOverlay.kt`, `SplitResizeOverlay.kt`) + `WebDashboardServer.kt` + módulo `:mobile`.

## Temas do Cockpit (`:app`)

O launcher suporta dois temas persistentes (`AppPrefs.cockpitTheme` / `CockpitTheme`):

1. **Oceano Translúcido (`OCEAN_SPATIAL` — Padrão):** Palco espacial 3D em tela cheia (`byd_song_plus_ocean.jpg`) sobre base `#061325`, com dois sub-layouts automáticos conforme a marcha:
   - **Estacionado (`P` / `R` / `N`):** 3 cápsulas superiores (`Alcance Total`, navegação central em pílula e `Propulsão DM-i`) + dock flutuante de 6 atalhos (`Vidros`, `Teto`, `Malas`, `Travado`, `Waze`, `EQ`).
   - **Modo Estrada (`D`):** HUD superior único em pílula (`D · EM ROTA`, autonomia, `km/L`, `EV % · Tanque %`, navegação inline, clima/hora e microfone de voz) + console inferior ergonômico de 2 linhas com alvos grandes (`Eco`/`Normal`/`Sport`/`Neve`, `EV`/`HEV`, `Regen Padrão`/`Regen Alta`, `Para onde? Waze`, `Clima`, `Bass EQ`, `YT ReVanced` e `Split`).
2. **Obsidian Detalhado (`OBSIDIAN_DETAILED` — Secundário):** Cockpit original em 3 colunas (gráfico sparkline de consumo, TPMS, 12V, 8 atalhos de carroceria e controles completos de condução/ADAS/Meta SoC).

A troca de tema fica disponível em **Configurações → Geral → Tema do Cockpit** e por toque longo no botão **Cockpit** da navegação superior.
