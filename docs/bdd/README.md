# Suíte BDD & Auditoria Completa — BYD Song Plus Companion (`byd-app`)

Documentação Gherkin (PT-BR) cobrindo **todas as 16 áreas/telas** dos módulos `:app` (DiLink 3.0), `:mobile` (Android smartphone) e `WebDashboardServer` (`:8787`), levantada no emulador (`emulator-5554` · `1920×1080 @ 213dpi`), Robolectric e revisão integral Kotlin/XML.

> **Backlog histórico:** veja [`AUDIT_BACKLOG.md`](AUDIT_BACKLOG.md).

## Atualizações Estruturais (Wave 1 / `v3.2.10`)

- **Sentinela 24/7 aposentado:** telas, controles e APIs migraram para **Protegidos / Clipes Salvos** (gravação apenas em `D → P`, `protectedClipSeconds`) + foto única **Onde Parei?** na transição `D → P`.
- **Cockpit & HMI:** Modo Estrada (`D`) real reativado (`debounce 1,2 s`), alvos `car_min_touch=48dp` / `car_road_touch=56dp`, preset **Sol Forte / Dia Alto-Contraste**, semântica térmica **âmbar quente**, estados honestos `LIVE`/`STALE`/`OFFLINE`, `DiffUtil` nos widgets e barra inferior padrão **`BYD_DRIVER_8`**.
- **Física DM-i BR & Tendências:** `E30 = 8,08` / `E32 = 7,95 kWh/L`, `etaObc = 0,90`, `ChargeSessionTracker` AC-only (`≤ 6,6 kW`), SOH LFP com gate de confiança, `PolychromaticPaintList`/RDP + GeoJSON/DEM Open-Meteo, `Battery12vTrendRepository`, `TpmsTrendRepository` e `MaintenanceRepository`.
- **Áudio & IA/MCP:** `DynamicsProcessing` single-engine + `MediaSessionHub` + `SpeedCompensatedAudioController` (SVC opt-in) + `AutoEqParser` + A/B Bypass; **21 tools MCP (`2025-11-25`, `Origin` check, `requiresParkForArgs`)**; Gemini Live (`x-goog-api-key`, `sessionResumption`, `realtimeInput.audio`); TTS `OkHttp`/`AudioTrack`/LRU; Waze `onNotificationRemoved`.
- **Segurança & IoT:** sem `GEMINI_API_KEY` em release público, `allowBackup="false"`, `network_security_config.xml` (HTTPS/Tailscale/Cloudflare Tunnel), `WebDashboardServer` fail-closed + SSE (`/api/events`) + MJPEG (`/api/cameras/mjpeg`), `OtaUpdateChecker` fail-closed, `BackupManager` atômico, `MqttClientLite` TLS/LWT/`SUBSCRIBE` e `ProximityManager` conservador (`allowUnlock=false`).
- **Novas Features Brasil (`features/`):** `GarageReminderManager`, `ParkingSpotManager`, `OpenMeteoClient`, `WeatherSolarAutomation`, `HillStrategyAdvisor`, `BrazilTariffRepository`, `AcChargerLocator` (anti-CCS2), `ValetModeController` e `EvccSolarAdvisor`.

## Índice das Especificações BDD (`docs/bdd/`)

| # | Arquivo | Tela / Módulo | Scroll Vertical | Scroll Horizontal | Notas / Evoluções |
| :---: | :--- | :--- | :---: | :---: | :--- |
| 01 | [`01_cockpit_oceano_estacionado.feature`](01_cockpit_oceano_estacionado.feature) | Cockpit Oceano — Estacionado (`P`/`R`/`N`) | Não | Não | `AUD-002`/`014`–`018` + estados `LIVE`/`STALE`/`OFFLINE`, `btnOceanBydHome`/`btnOceanOverlays`, `MediaSessionHub` e Sol Forte |
| 02 | [`02_cockpit_oceano_estrada.feature`](02_cockpit_oceano_estrada.feature) | Cockpit Oceano — Modo Estrada (`D`) | Não | Não | `AUD-004`/`019` + Modo Estrada (`D`) real reativado (`debounce 1,2 s`, alvos `50–56dp`, sem YouTube em `D`) |
| 03 | [`03_cockpit_obsidian.feature`](03_cockpit_obsidian.feature) | Cockpit Obsidian Detalhado (3 colunas) | Não | Não | `AUD-020`–`022` + `ConsumptionSparklineView` vazio em `OFFLINE` e paleta `PALETTE_OBSIDIAN_DAY` |
| 04 | [`04_widgets_e_dock.feature`](04_widgets_e_dock.feature) | Widgets & Contextos + Dock Editável | Sim (`RecyclerView`) | Não | `AUD-005`/`023`–`025` + `DiffUtil`, estado `ENVIANDO` honesto e edição completa da Dock |
| 05 | [`05_clima_e_bancos.feature`](05_clima_e_bancos.feature) | Clima & Bancos Dianteiros (Oceano + Obsidian) | Não | Não | `AUD-006`/`007`/`026` + semântica térmica âmbar quente (aquecimento/desembaçador/`HI`) e badge ao vivo |
| 06 | [`06_mapa_e_rotas.feature`](06_mapa_e_rotas.feature) | Mapa & Autonomia — Aba Mapa & Rota | Opcional (sidebar) | Sim (chips métrica) | `AUD-001`/`008`/`027` + `PolychromaticPaintList`, RDP, GeoJSON, Open-Meteo DEM e base p/ Postos AC Tipo 2 |
| 07 | [`07_autonomia_e_consumo.feature`](07_autonomia_e_consumo.feature) | Mapa & Autonomia — Aba Autonomia | Sim (`wrap_content`) | Não | `AUD-009`/`010`/`028` + `E30`/`E32`, `etaObc`, SOH LFP com confiança e `ChargeSessionTracker` AC |
| 08 | [`08_config_split_e_conducao.feature`](08_config_split_e_conducao.feature) | Configurações — Aba 1: Split & Condução | Sim (`configScrollView`) | Não | `AUD-011`/`012`/`029` + `FreeformSplitManager` mutex/`settings` agrupado e `DiAuto` |
| 09 | [`09_config_audio_eq_e_tts.feature`](09_config_audio_eq_e_tts.feature) | Configurações — Aba 2: Áudio, EQ & TTS | Sim (`configScrollView`) | Não | `AUD-030`/`031` + `DynamicsProcessing` single-engine, 8 presets, A/B Bypass, AutoEq, SVC opt-in e TTS OkHttp/AudioTrack |
| 10 | [`10_config_conectividade_ia_e_cameras.feature`](10_config_conectividade_ia_e_cameras.feature) | Configurações — Aba 3: Conectividade, IA & Câmeras | Sim (`configScrollView`) | Não | `AUD-013`/`032` + 21 tools MCP (`2025-11-25`), Gemini Live `x-goog-api-key`/resumption, MQTT TLS/LWT e **Protegidos** (sem Sentinela 24/7) |
| 11 | [`11_config_diagnostico_adb_e_ota.feature`](11_config_diagnostico_adb_e_ota.feature) | Configurações — Aba 4: Diagnóstico, ADB & OTA | Sim (log longo) | Não | `AUD-033` + `LocalAdbClient` watchdog, `BydWriteLogger` off por padrão, `OtaUpdateChecker` fail-closed |
| 12 | [`12_config_cockpit_home_e_geral.feature`](12_config_cockpit_home_e_geral.feature) | Configurações — Aba 5: Cockpit, Home & Geral | Sim (`configScrollView`) | Não | `AUD-034` + barra **`BYD_DRIVER_8`** e prefs de `highContrastDayMode` / `features/` |
| 13 | [`13_dialogos_popovers_e_overlays.feature`](13_dialogos_popovers_e_overlays.feature) | Diálogos, Popovers, Toasts & Overlays (`:app`) | Conforme diálogo | Não | `AUD-002`/`004`/`035` + `AppToast` dinâmico com severidades e tokens em overlays |
| 14 | [`14_mobile_inicio_e_bateria.feature`](14_mobile_inicio_e_bateria.feature) | App Mobile — Abas Início & Bateria | Sim (`ScrollView`) | Sim (chips gráfico) | `AUD-036`/`037` + LTTB, eixo temporal, NBSP e `showKmPerLiter` |
| 15 | [`15_mobile_cameras_controles_opcoes_e_detalhes.feature`](15_mobile_cameras_controles_opcoes_e_detalhes.feature) | App Mobile — Câmeras, Controles, Opções, Rota & Player | Sim (`ScrollView`) | Sim (chips rota) | `AUD-038`–`040` + `switchRemoteSentry` oculto (`Protegidos`), `ClipPlayerActivity` com header auth, CSV seguro e `MobileRouteDetailActivity` RDP |
| 16 | [`16_web_dashboard_local.feature`](16_web_dashboard_local.feature) | Painel Web Local (`:8787`) | Sim (página web) | Não | `AUD-041`/`042` + auth fail-closed, CORS/Origin, **SSE `/api/events`**, **MJPEG `/api/cameras/mjpeg`** e rejeição de `mode=sentry` |

## Restrições de Hardware & Design Respeitadas

- **Matriz canônica:** [`CAPABILITIES_SONG_PLUS_2024.md`](../../CAPABILITIES_SONG_PLUS_2024.md) (sem direção de fluxo, sem memória M1/M2, sem bancos traseiros, sem ionizador, sem A/C Eco, sem DMS, sem CPD, sem Dual-OS, sem carga DC e sem Sentinela estacionado 24/7).
- **Manifesto `:app`:** nunca adicionar `android.intent.category.HOME` (rejeitado pelo DiLink 3.0 `13.1.32.2608`).
- **Design System:** [`DESIGN.md`](../../DESIGN.md) (Oceano Translúcido padrão, Obsidian Detalhado secundário, Sol Forte opt-in e `car_min_touch=48dp`).
