# Matriz de Capacidades — BYD Song Plus DM-i 2024 (Brasil)

**Versão alvo:** `BYD Song Plus DM-i 2024 (Brasil · Bateria Blade LFP 18.3 kWh · DiLink 3.0 13.1.32.2608 · single-OS)`

Este documento espelha o registro canônico em código ([`SongPlus2024Capabilities.kt`](app/src/main/java/br/com/songplus/companion/automation/SongPlus2024Capabilities.kt)). **Todas as features do aplicativo devem existir exclusivamente dentro da lista de capacidades suportadas abaixo.**

---

## Funcionalidades Suportadas

| Categoria | Funcionalidade | Status |
| :--- | :--- | :--- |
| **Telemetria Real** | SoC %, autonomia EV/Combustível/Total, tanque %, potência (kW), bateria 12V, TPMS 4 rodas (`bar`/`PSI`), temp. externa, marcha (`P`/`R`/`N`/`D`), velocidade, consumo (`L/100km`, `km/L`, `kWh/100km`), odômetro (`odometerKm`), status de carregamento AC | Validado em hardware (`13.1.32.2608`) |
| **Telemetria Estendida (read-only)** | `bodyworkPowerLevel`, `roadSlopePercent`, `pm25InsideUgM3`/`pm25OutsideUgM3`, `epbState`, `batterySohPercent`, `batteryTempHigh/Low/AvgC`, `chargingRestMinutes`, `chargingAcCoverOpen`, `chargingGunState`, `chargingBatteryVoltV`, `chargingCurrentA`, `chargingPowerKw` (somente AC) | Sondas read-only com guarda de reflexão e cooldown nos 4 lotes |
| **Condução & Energia** | Modos de condução (`Eco`, `Normal`, `Sport`, `Neve`) | Validado em hardware (`dev 1006, fid 734003229`: `1=Normal, 2=Eco, 3=Sport, 4=Neve`) |
| **Condução & Energia** | Modo Híbrido (`EV` / `HEV`) | Validado em hardware (`dev 1006, fid 734003254`) |
| **Condução & Energia** | Meta de SoC / Save Battery (`Desligado`, `30%`, `50%`, `70%`) | Validado em hardware (`dev 1023, fid 1311768632`) |
| **Condução & Energia** | Freio Regenerativo (`Padrão` / `Elevado`) | Validado via SDK (`dev 1023, fid 1311768613`) |
| **Condução & Energia** | Direção elétrica C-EPS (`Conforto` / `Desportivo`) | Validado via SDK (`dev 1023, fid 1311768610`) |
| **Condução & Energia** | Sensação do freio IPB (`Normal` / `Sport`) | Validado via SDK (`dev 1038, fid 944766988`: `2=Normal, 1=Sport`) |
| **Carroceria & Conforto** | 4 vidros elétricos (abrir, fresta 15%, fechar todos, toggle FL/FR/RL/RR) | Validado em hardware (`requiresParkRemotely = true` nos toggles individuais) |
| **Carroceria & Conforto** | Teto solar panorâmico e cortina elétrica | Validado em hardware (`requiresParkRemotely = true` em `SUNROOF_TILT`) |
| **Carroceria & Conforto** | Porta-malas elétrico | Validado via SDK (`dev 1023, fid 1125122080`; exige `P`) |
| **Carroceria & Conforto** | Travas elétricas das portas | Validado via SDK (`dev 1023, fid 515647`: `1=travar, 0=destravar`; destravar exige `P`) |
| **Carroceria & Conforto** | Faróis / localizar veículo | Validado via SDK (`dev 1004, fid 960495667`) |
| **Clima (A/C Dual Zone)** | Ligar/Desligar, Modo `AUTO`, `Max Cool`, temperatura motorista (17–33°C), ventilador (0–7), desembaçador dianteiro, Hot Day Start | Validado em hardware (`13.1.32.2608`) |
| **Clima (A/C Dual Zone)** | Zona dupla (`SYNC`/`DUAL`), temperatura passageiro (17–33°C), compressor A/C, recirculação interna/externa, desembaçador traseiro, purificador PM2.5 | Validado via SDK (`dev 1000`: fids `501219344..376`, `1330642960`) |
| **Bancos Dianteiros** | Ventilação e aquecimento (níveis 0/1/2) — **apenas Motorista e Passageiro** | Validado (`dev 1023`: motorista `1125122064/68`, passageiro `1125122072/76`) |
| **ADAS** | Assistente de faixa (`Off`, `Avisos`, `Manutenção`; `Normal` / `Sport`) | Validado via SDK (`dev 1038`: `944767016`, `944767012`) |
| **ADAS** | Alerta de limite de velocidade (SLW / TSR) | Validado via SDK (`dev 1038, fid 850452531`: `1=Off, 2=On`) |
| **ADAS** | Ponto cego (BSD) e sensores de estacionamento (preferências) | Equipamento de série (reflexão SDK) |
| **Recarga & Física BR** | Recarga **AC Tipo 2 (até 6,6 kW)** detectada automaticamente (`ChargeSessionTracker`), fator `E30=8,08` / `E32=7,95 kWh/L`, perda OBC (`0,90`), SOH LFP (`0,88` útil + gate ΔSoC ≥ 60% / `endSoc ≥ 99%`) | Validado em hardware + software local |
| **Features Brasil (`features/` & Tendências)** | Garagem ("Esqueci de Plugar!"), **Onde Parei?** (foto única JPEG AVM no `D→P`), Clima/UV/Chuva (`Open-Meteo` — fecha vidros/teto só em `P`, ventila apenas banco motorista), Estratégia de Serra (`Open-Meteo Elevation` / `routeSlopePercent`), ANEEL/ANP/`BrasilAPI` (break-even + adulteração + combustível velho), Postos **AC Tipo 2** (`Overpass`, anti-CCS2), Modo Lava-Rápido & Manobrista (PIN + geofence enquanto ligado), `EvccSolarAdvisor` (MQTT `evcc`), tendências 12V (14 d) e TPMS térmico (30 d), Manutenção BYD (12k/12 m + TCO) | Software nativo + APIs abertas gratuitas |
| **Central DiLink 3.0** | Split livre (Freeform Mode 5), `DynamicsProcessing` single-engine + `MediaSessionHub` + SVC/GALA opt-in + AutoEq, botão Home via Acessibilidade + barra **`BYD_DRIVER_8`** (sem `category.HOME`), Modo Estrada (`D`) real, Sol Forte / Dia Alto-Contraste, perfis de software, overlays, viagens D→P, mapa `osmdroid` (`PolychromaticPaintList`/RDP/GPX/GeoJSON/DEM), Dashcam **`D→P` + Protegidos/Clipes Salvos** (AVM), `DiAuto`/CarPlay, Web fail-closed (SSE + MJPEG), MQTT TLS/LWT/`SUBSCRIBE`, Telegram, backup atômico, OTA fail-closed, voz PT-BR, Gemini Live, TTS OkHttp/AudioTrack e **21 tools MCP (`2025-11-25`)** | Nativo Android 10 / DiLink 3.0 |

---

## Funcionalidades Removidas ou Descontinuadas (Não Suportadas)

| Funcionalidade | Motivo |
| :--- | :--- |
| **Sentinela estacionado 24/7 (câmera/movimento em `P`)** | **Descontinuado definitivamente** para evitar dreno da bateria auxiliar 12V e incompatibilidade com o sleep da DiLink 3.0. Substituído por **Protegidos / Clipes Salvos** (gravação apenas em `D → P`) e foto única **Onde Parei?** na transição `D → P`. |
| **Direção do fluxo de ar** (`AcWindMode` / `SetWindMode` / `AC_WIND_*`) | Não suportado/exposto para controle direto nesta versão do Song Plus DM-i 2024. |
| **Memórias de posição dos bancos (M1 / M2)** (`SEAT_MEMORY_1`, `SEAT_MEMORY_2`, `seatMemorySlot`) | Bancos dianteiros têm ajuste elétrico (8 vias motorista / 4 vias passageiro), **sem módulo de memória física**. Perfis de software (`profile_apply`) cobrem apenas condução/áudio/split. |
| **Aquecimento / ventilação dos bancos traseiros** (`REAR_LEFT`, `REAR_RIGHT`) | O Song Plus DM-i 2024 Brasil possui aquecimento e ventilação **apenas nos bancos dianteiros**. |
| **Ionizador / Anion** (`AC_ANION_TOGGLE`, `SetAnion`, `AC_ANION_*`) | O modelo Brasil traz filtro/purificador PM2.5, sem módulo independente de geração de íons negativos. |
| **Botão A/C Eco dedicado** (`SetAcEcoMode`, `AC_ECO_*`) | Não há toggle independente de A/C Eco no painel DiLink 3.0 2024; a eficiência é regida pelo modo ECO do veículo. |
| **Alerta de fadiga / distração por câmera DMS** (`FATIGUE_ALERT_OFF`, `fatigueAlertOff`) | O Song Plus DM-i 2024 Brasil não possui câmera de monitoramento de fadiga na coluna A. |
| **Alerta de presença infantil por radar/sensor interno CPD** (`CHILD_PRESENCE_OFF`, `childPresenceAlertOff`) | O veículo conta com ISOFIX e alerta de cinto, sem sensor/radar autônomo de presença infantil. |
| **Projeção em cluster secundário (Dual-OS)** (`ClusterProjectionManager`) | A unidade DiLink 3.0 `13.1.32.2608` é **single-OS** (apenas 1 display Android); o painel de 12,3" roda RTOS isolado. |
| **Recarga rápida DC (CCS2)** (`dcTariffBrl`, tipo `"DC"`) | O Song Plus DM-i 2024 (18.3 kWh) Brasil suporta **apenas recarga AC** (Tipo 2, até 6,6 kW). O `AcChargerLocator` exclui explicitamente postos DC-only. |
| **`android.intent.category.HOME` no manifesto `:app`** | Rejeitado pelo PackageInstaller da BYD na `13.1.32.2608` (*"Fail in installation of desktop apps"*). O botão Home usa `SongPlusAccessibilityService`. |
