# Suíte BDD & Auditoria Completa — BYD Song Plus Companion (`byd-app`)

Documentação Gherkin (PT-BR) completa cobrindo **todas as 16 áreas/telas** dos módulos `:app` (DiLink 3.0), `:mobile` (Android smartphone) e `WebDashboardServer` (`:8787`), levantada por navegação ao vivo no emulador (`emulator-5554` · `1920×1080 @ 213dpi`), inspeção dos screenshots Robolectric (`1280×720dp` e `1080×2340`), e revisão integral de código Kotlin/XML.

> **Backlog priorizado de defeitos, otimizações e padronizações:** veja [`AUDIT_BACKLOG.md`](AUDIT_BACKLOG.md).

## Índice das Especificações BDD (`docs/bdd/`)

| # | Arquivo | Tela / Módulo | Scroll Vertical | Scroll Horizontal | Status Pós-Fase 2 (Auditoria) |
| :---: | :--- | :--- | :---: | :---: | :--- |
| 01 | [`01_cockpit_oceano_estacionado.feature`](01_cockpit_oceano_estacionado.feature) | Cockpit Oceano — Estacionado (`P`/`R`/`N`) | Não | Não | Resolvido (`AUD-002`, `014`–`018`: overlays fora do card, TPMS desacoplado, pílula Perfil/Voz, alvos ≥ 34–40dp, ciclo LKA) |
| 02 | [`02_cockpit_oceano_estrada.feature`](02_cockpit_oceano_estrada.feature) | Cockpit Oceano — Modo Estrada (`D`) | Não | Não | Resolvido (`AUD-004`, `019`: `AppToast` no topo 76dp, long-click Waze abre Split) |
| 03 | [`03_cockpit_obsidian.feature`](03_cockpit_obsidian.feature) | Cockpit Obsidian Detalhado (3 colunas) | Não | Não | Resolvido (`AUD-020`–`022`: labels, `onWidgets` unificado, polling só nas views visíveis) |
| 04 | [`04_widgets_e_dock.feature`](04_widgets_e_dock.feature) | Widgets & Contextos + Dock Editável | Sim (`RecyclerView`) | Não | Resolvido (`AUD-005`, `023`–`025`: `"Bancos: Desligados"`, alerta cota Sentry, `"Conforto"`/`"Neve"`, TPMS bar/PSI, dirty-flag adapter) |
| 05 | [`05_clima_e_bancos.feature`](05_clima_e_bancos.feature) | Clima & Bancos (Oceano + Obsidian) | Não | Não | Resolvido (`AUD-006`, `007`, `026`: gap 130px removido, purificador em pílula, footer Obsidian consistente) |
| 06 | [`06_mapa_e_rotas.feature`](06_mapa_e_rotas.feature) | Mapa & Autonomia — Aba Mapa & Rota | Opcional (sidebar) | Sim (chips métrica) | Resolvido (`AUD-001`, `008`, `027`: Jobs cancelados no destroy sem ANR, cache de histórico, paridade total Oceano ⇄ Obsidian, unidades explícitas) |
| 07 | [`07_autonomia_e_consumo.feature`](07_autonomia_e_consumo.feature) | Mapa & Autonomia — Aba Autonomia | Sim (`wrap_content`) | Não | Resolvido (`AUD-009`, `010`, `028`: KPIs sem corte, `isFillViewport=false`, termos `"Normal"`/`"Padrão"`/`"Alto"`) |
| 08 | [`08_config_split_e_conducao.feature`](08_config_split_e_conducao.feature) | Configurações — Aba 1: Split & Condução | Sim (`configScrollView`) | Não | Resolvido (`AUD-011`, `012`, `029`: `1A · FAIXA (MODO)` / `1B · ASSISTÊNCIA (SENSAÇÃO)`, botão `Neve`, fallback amigável de apps) |
| 09 | [`09_config_audio_eq_e_tts.feature`](09_config_audio_eq_e_tts.feature) | Configurações — Aba 2: Áudio, EQ & TTS | Sim (`configScrollView`) | Não | Resolvido (`AUD-030`, `031`: EQ 10 bandas em grade compacta 2×5 + preview aguardando DSP) |
| 10 | [`10_config_conectividade_ia_e_cameras.feature`](10_config_conectividade_ia_e_cameras.feature) | Configurações — Aba 3: Conectividade, IA & Câmeras | Sim (`configScrollView`) | Não | Resolvido (`AUD-013`, `032`: cota Dashcam + `"Limpar loop"` PT-BR, prefixo `"models/"` removido) |
| 11 | [`11_config_diagnostico_adb_e_ota.feature`](11_config_diagnostico_adb_e_ota.feature) | Configurações — Aba 4: Diagnóstico, ADB & OTA | Sim (log longo) | Não | Resolvido (`AUD-033`: padronização visual e checagens consistentes) |
| 12 | [`12_config_cockpit_home_e_geral.feature`](12_config_cockpit_home_e_geral.feature) | Configurações — Aba 5: Cockpit, Home & Geral | Sim (`configScrollView`) | Não | Resolvido (`AUD-034`: `switchHideSystemNavBar` desabilitado/atenuado quando barra custom está OFF) |
| 13 | [`13_dialogos_popovers_e_overlays.feature`](13_dialogos_popovers_e_overlays.feature) | Diálogos, Popovers, Toasts & Overlays (`:app`) | Conforme diálogo | Não | Resolvido (`AUD-002`, `004`, `035`: posições persistidas + clamp, toast topo 76dp, pílulas `NavBarConfigDialog` ≥ 40–42dp) |
| 14 | [`14_mobile_inicio_e_bateria.feature`](14_mobile_inicio_e_bateria.feature) | App Mobile — Abas Início & Bateria | Sim (`ScrollView`) | Sim (chips gráfico) | Resolvido (`AUD-036`, `037`: `ObsidianTokens` sem hex hardcoded, `\u00A0` antes de unidades) |
| 15 | [`15_mobile_cameras_controles_opcoes_e_detalhes.feature`](15_mobile_cameras_controles_opcoes_e_detalhes.feature) | App Mobile — Câmeras, Controles, Opções, Rota & Player | Sim (`ScrollView`) | Sim (chips rota) | Resolvido (`AUD-038`–`040`: `AC_ECO`/`Ionizador`/`acWindMode`/`dcTariffBrl` removidos, faixa `17..33°C`/`0..7`, `styleControlButton`) |
| 16 | [`16_web_dashboard_local.feature`](16_web_dashboard_local.feature) | Painel Web Local (`:8787`) | Sim (página web) | Não | Resolvido (`AUD-041`, `042`: auth via `?token=`/`localStorage`/`X-SongPlus-Token`, `authBox` 401, `Neve`/Regen/PM2.5, README v3.2.x) |

## Restrições de Hardware & Design Respeitadas

- **Matriz canônica:** [`CAPABILITIES_SONG_PLUS_2024.md`](../../CAPABILITIES_SONG_PLUS_2024.md) (sem direção de fluxo, sem memória M1/M2, sem bancos traseiros, sem ionizador, sem A/C Eco, sem DMS, sem CPD, sem Dual-OS, sem carga DC).
- **Manifesto `:app`:** nunca adicionar `android.intent.category.HOME` (rejeitado pelo DiLink 3.0 `13.1.32.2608`).
- **Design System:** [`DESIGN.md`](../../DESIGN.md) (Oceano Translúcido padrão + Obsidian Detalhado secundário + Obsidian Graphite no mobile).
