# Song Plus Companion v3.2.x (`3.2.10` · DiLink 3.0 · `13.1.32.2608`)

Aplicativo Android (Kotlin) **local-first, open-source e sem nuvem obrigatória**, desenvolvido para o **BYD Song Plus DM-i 2024 (Brasil · Branco)** rodando **DiLink 3.0 / firmware `13.1.32.2608`** (Android 10 / API 29, `1920×1080`, `240 dpi`, single-OS).

> **Matriz canônica de capacidades:** veja [`CAPABILITIES_SONG_PLUS_2024.md`](CAPABILITIES_SONG_PLUS_2024.md) e [`SongPlus2024Capabilities.kt`](app/src/main/java/br/com/songplus/companion/automation/SongPlus2024Capabilities.kt).
> **Padrão visual HMI:** veja [`DESIGN.md`](DESIGN.md) · **Suíte BDD & Auditoria:** veja [`docs/bdd/README.md`](docs/bdd/README.md).

## Principais Recursos (`v3.2.x`)

### 1. Cockpit Dual-Theme, Modo Estrada (`D`) Real & Sol Forte
- **Oceano Translúcido (Padrão) & Obsidian Detalhado (Secundário):** ambos com estados honestos de telemetria (`LIVE` / `STALE` / `OFFLINE` — `--` sem valores falsos quando desconectado), alvos mínimos **`car_min_touch=48dp`** (`car_road_touch=56dp` em estrada, `car_compact_touch=40dp` em trilhos), háptico `VIRTUAL_KEY` e bloqueio de duplo-toque em ações enviadas ao carro.
- **Modo Estrada (`D`) real reativado:** troca automática por marcha `D` ou `speedKmh >= 5 km/h` (debounce `1,2 s`) para HUD superior e console ergonômico inferior (sem YouTube em `D`), além de preview opcional no seletor de tema.
- **Preset Sol Forte / Dia Alto-Contraste:** paletas `PALETTE_OCEAN_DAY` e `PALETTE_OBSIDIAN_DAY` (`AppPrefs.highContrastDayMode`, sem `#000000`/`#FFFFFF` puros) e cards anti-reflexo.
- **Clima com semântica térmica:** **âmbar quente** (`#FFB95F`) para aquecimento de bancos dianteiros, desembaçador diant./tras. e `HI`; ciano para A/C/ventilação; menta para `AUTO`/PM2.5.
- **Grade Customizável + Dock Editável:** widgets com `DiffUtil` (`Estacionado`, `Dirigindo`, `Carregando`) e dock com Adicionar, Renomear, Mover e Remover.

### 2. Física DM-i Brasil, Recarga AC Automática, SOH LFP & Rotas
- **Física energética brasileira:** fatores `E30 = 8,08 kWh/L` e `E32 = 7,95 kWh/L` (`AppPrefs.fuelEnergyKwhPerL`), buffer útil LFP (`DEFAULT_LFP_USABLE_RATIO = 0,88`), eficiência de carregador embarcado (`AppPrefs.etaObc = 0,90`) e split real EV vs. HEV (`TripSessionTracker` com `electricKwhNet` assinalado e `activeMovingSec`).
- **Recarga AC automática (`ChargeSessionTracker`):** detecta sessões `isCharging false → true → false` (AC-only **≤ 6,6 kW**, diferencia `BMS_PACK` vs. `MEDIDOR_TOMADA`/portátil ≤ 2,2 kW com perda OBC) e salva de forma atômica.
- **SOH LFP com gate de confiança:** exige ΔSoC ≥ 60% e `endSoc >= 99%` para confiança `ALTA` (≥ 50% `BAIXA`), filtro de outlier ±6% e mediana móvel das últimas 5 sessões.
- **Histórico em camadas & armazenamento atômico:** `AutonomyHistoryRepository` (7 d bruto + rollups horários 90 d e diários), `TripAndBatteryRepository` em `filesDir/trips/*.json`.
- **Mapa & Rotas (`osmdroid`):** `LocationListener` em `HandlerThread`, `Polyline` único com `PolychromaticPaintList` + simplificação `simplifyRdp()`, exportação **GPX** e **GeoJSON (RFC 7946)** e correção de altitude via **Open-Meteo DEM 90 m**.

### 3. Novas Features Brasil (`features/` & Tendências)
- **Garagem Inteligente (`GarageReminderManager`):** alerta *"Esqueci de Plugar!"* ao estacionar em `homeWifiSsid` com `soc < X%` e `!isCharging`, mais checklist de vidros/teto/travas e TPMS antes de sair (zero dreno 12V).
- **Onde Parei? (`ParkingSpotManager`):** captura **1 único frame JPEG** da câmera AVM + último GPS válido na transição `D → P` (com fallback subterrâneo e nota manual de pilar/andar).
- **Clima & Sol (`OpenMeteoClient` + `WeatherSolarAutomation`):** conecta `sunshadeAutoMode` (`SUNSHADE_CLOSE`) e `seatAutoTempEnabled` (**apenas banco motorista**), fecha vidros/teto **somente em `P`** se chuva ≥ 60% (com aviso de segurança) e sugere desembaçador/ar externo em `D`.
- **Estratégia DM-i de Serra (`HillStrategyAdvisor`):** usa elevação Open-Meteo 90 m (ou fallback `routeSlopePercent`) para recomendar `SOC_TARGET_70 + HEV_MODE` antes de subidas ≥ +300 m e `REGEN_HIGH` nas descidas.
- **Tarifas BR & Qualidade de Combustível (`BrazilTariffRepository`):** Bandeira Tarifária ANEEL, CSV semanal ANP, *break-even* `R$/kWh vs. R$/L`, detector de queda > 20% em `avg50KmPerL` pós-abastecimento, lembrete de gasolina parada (> 45 d EV-only) e feriados `BrasilAPI` (com nota de isenção do rodízio SP para híbridos / SP156 para placas externas).
- **Postos AC Tipo 2 (`AcChargerLocator`):** Overpass API (`socket:type2`, **anti-CCS2**, exclui postos só DC), cap em `6,6 kW`, estimativa de tempo até 100% e cache 24 h.
- **Modo Lava-Rápido & Manobrista/Família (`ValetModeController`):** protegido por PIN (`MessageDigest.isEqual` + lockout 60 s), fecha vidros/teto e bloqueia aberturas (Lava-Rápido), ou força `Eco + Regen Padrão` com alerta de geofence/velocidade enquanto ligado.
- **Solar Residencial (`EvccSolarAdvisor`):** consome MQTT `evcc/site/pvPower` (e `gridPower`) e sinaliza excedente solar para carga AC.
- **Tendências & Manutenção (`data/`):** `Battery12vTrendRepository` (14 d separando repouso vs. `READY` 13,7 V), `TpmsTrendRepository` (30 d com compensação térmica 25 °C, furo lento e assimetria) e `MaintenanceRepository` (plano BYD 12k/24k/36k km ou 12 m, rodízio 10k km, PM2.5, óleo ICE, fluido de freio e TCO `R$/km`).

### 4. Ponte BYD DiLink 3.0 (`autoservice` CANFD), Split Freeform & Barra Lateral do Motorista
- **Confiabilidade CAN/ADB:** `parseWriteReply()` e `executeWriteBatch()` *fail-closed* sem confirmação, `commandMutex` serializando comandos, `getParkState()` *fail-closed* (cruza marcha `P` + `speedKmh <= 0,5`) com `requiresParkRemotely` em vidros/teto individuais, `LocalAdbClient` (`dadb:1.2.9`) com watchdog de timeout e classificação de erros, e `rebindAccessibilityIfStuck()` em `OfficialHomeManager`.
- **Telemetria estendida read-only** (dentro dos mesmos 4 lotes): `odometerKm`, `bodyworkPowerLevel`, `roadSlopePercent`, `pm25Inside/Outside`, `epbState`, `batterySohPercent`, `batteryTemp*`, `chargingRestMinutes`, `chargingAcCoverOpen`, `chargingGunState`, `chargingBatteryVoltV`, `chargingCurrentA` e `chargingPowerKw` (AC Tipo 2).
- **Split Freeform Mode 5 & Projeção:** configurações `settings put global` agrupadas em cache, mutex em `FreeformSplitManager`, `AdbWindowTool` com drenagem/timeout e suporte a `DiAuto` (`com.andrerinas.headunitrevived`) + YouTube ReVanced/NewPipe/LibreTube.
- **Botão Home & Barra Inferior (`BYD_DRIVER_8`):** o manifesto **NÃO** declara `android.intent.category.HOME` (rejeitado pelo PackageInstaller da BYD); redirecionamento via `SongPlusAccessibilityService` e barra customizada com preset padrão **`BYD_DRIVER_8`** (8 atalhos ancorados ao lado do motorista).

### 5. Áudio Single-Engine `DynamicsProcessing`, MediaSessionHub & SVC
- **Single-Engine `DynamicsProcessing`:** quando ativo, substitui efeitos legados por pipeline único (`InputGain` com `autoPreampDb` → `PreEQ` 10 bandas → `MBC` 3 bandas → `PostEQ` 10 bandas → `Limiter -1,5 dBFS`), suprime `session 0` quando há sessão específica ativa e bloqueia pacotes de voz/navegação/telefone.
- **Recursos de cabine:** 8 presets reais (`Flat`, `Bass`, `Vocal`, `Rock`, `Electronic`, `Podcast`, `Cabine`, `Estrada`), **A/B Bypass**, **`AutoEqParser`** (`GraphicEQ` e `ParametricEQ` Equalizer APO), **`SpeedCompensatedAudioController` (SVC/GALA opt-in)** e **`MediaSessionHub`** (metadados/controles reais de mídia).
- **Busca musical:** `ExternalAppNavigator` com headers InnerTube atualizados, filtro anti-Shorts/lives, cache LRU 5 min e suporte a Spotify/YouTube Music/ReVanced/NewPipe/LibreTube.

### 6. Dashcam `D → P` & Protegidos (Sentinela 24/7 Aposentado)
- **Sentinela estacionado 24/7 foi aposentado definitivamente** (evita dreno de bateria 12V): a gravação ocorre apenas enquanto o veículo roda (`D → P`) via `AVMCamera`, agora com labels **Protegidos / Clipes Salvos** e migração `sentryClipSeconds` → `protectedClipSeconds`.
- **Robustez & baixa latência:** `CaptureCadenceGate` (15 fps uniforme por timestamp HAL), `FrozenFeedDetector` + watchdog de reabertura pós-ré, `I_FRAME_INTERVAL=1 s`, streaming parser em `Mp4Validator` (já preparado para `fMP4` em `recoverOrCleanupTempFiles`), `Os.link()` ao proteger clipes, cache de metadados `Mp4Info`, pausa/retomada de mic para sessões de voz e encoding JPEG dedicado (1 Hz) para o stream MJPEG.

### 7. IA Proativa, Gemini Live, TTS & 21 Tools MCP
- **MCP (`2025-11-25`):** **21 tools canônicas** (novas: `#20 vehicle_get_diagnostics` e `#21 profile_apply`), validação de `Origin` (anti-DNS rebinding → HTTP `403`), header `MCP-Protocol-Version` e `requiresParkForArgs` (`toggle_trunk`, `unlock_doors`).
- **Gemini Live:** chave via header `x-goog-api-key` (fora da URL), `sessionResumption` + `contextWindowCompression`, `realtimeInput.audio`, `toolCallCancellation`, fila assíncrona de áudio com AEC/NS/AGC, `useVoiceCommAudio` opt-in, reconexão exponencial e estado `Reconnecting`.
- **TTS & Voz PT-BR:** `GeminiTtsClient` sobre `OkHttp` + cache LRU 20 MB + `AudioTrack(MODE_STATIC)` em memória (≤ 512 KB), `VoiceCommandRouter` coloquial com `requiresConfirmation` para `TRUNK_TOGGLE`/`DOORS_UNLOCK` e `ExtendedVoiceIntent`.
- **Waze:** `onNotificationRemoved` com debounce `4 s`, precedência `ACCESSIBILITY`, filtro de manobras *turn-by-turn* e coerência de ETA.

### 8. Segurança, Conectividade, Backup, OTA & CI/CD
- **Segredos & Rede:** **sem `GEMINI_API_KEY` embutida em APKs `release` públicos** *(se alguma chave antiga foi exposta em releases anteriores, rotacione-a no Google AI Studio/Cloud)*; `debugWriteLogEnabled = false` e `DEFAULT_DEBUG_SHEET_URL = ""`; `android:allowBackup="false"`; **`network_security_config.xml`** bloqueando HTTP por padrão (recomendando **HTTPS / Tailscale / WireGuard / Cloudflare Tunnel**).
- **`WebDashboardServer` (`:8787`):** autenticação **fail-closed** (`MessageDigest.isEqual`), rate limit em `401` → `429`, CORS/Origin restritos, limites de body/conexões, **`GET /api/events` (SSE)**, **`GET /api/cameras/mjpeg`**, rejeição de `mode="sentry"` (`400`) e PWA atualizada.
- **IoT & Sync:** `MqttClientLite` com **TLS (`8883`), LWT, `PINGREQ`, QoS 1 e `SUBSCRIBE`** (+ `HomeAssistantDiscovery` com `availability_topic` e entidades de controle), `CarCloudSyncManager` com deduplicação persistida, expiração `> 60 s`, backoff e payloads separados (`telemetry_light` / `snapshot`), `ProximityManager` conservador (`allowUnlock = false`, média móvel + dwell), `TelegramNotifier` com retry `429` e sanitização de token, e `LanBackupManager` com SSID doméstico + rotação.
- **OTA, Backup & `:mobile`:** `OtaUpdateChecker` **fail-closed** (SHA-256 obrigatório, verificação de assinatura, sem downgrade HTTPS→HTTP), `BackupManager` atômico (rotação de 7 snapshots + `.sha256` e bloqueio de `custom_commands_json`/segredos), `MobileExportManager` anti-CSV injection, `ClipPlayerActivity` com headers `Authorization`/`X-SongPlus-Token` e CI (`ci.yml` + `release-apk.yml`) rodando testes, lint e assinatura de `:app` e `:mobile`.

## Como Compilar e Testar

```bash
./gradlew :app:testDebugUnitTest :mobile:testDebugUnitTest --no-daemon
./gradlew :app:assembleDebug :mobile:assembleDebug --no-daemon
```

- **APKs gerados:** `app/build/outputs/apk/debug/app-debug.apk` (carro) e `mobile/build/outputs/apk/debug/mobile-debug.apk` (celular).
- **Instalação via ADB:** `adb connect <IP_DO_CARRO>:5555 && adb install -r app/build/outputs/apk/debug/app-debug.apk`.
