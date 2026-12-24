# Song Plus Companion v3.2.x (DiLink 3.0 · `13.1.32.2608`)

Aplicativo Android (Kotlin) **100% local, open-source e sem nuvem obrigatória**, desenvolvido para o **BYD Song Plus DM-i 2024 (Brasil · Branco)** rodando **DiLink 3.0 / firmware `13.1.32.2608`** (Android 10 / API 29, `1920×1080`, `240 dpi`, single-OS).

> **Matriz canônica de capacidades:** veja [`CAPABILITIES_SONG_PLUS_2024.md`](CAPABILITIES_SONG_PLUS_2024.md) e [`SongPlus2024Capabilities.kt`](app/src/main/java/br/com/songplus/companion/automation/SongPlus2024Capabilities.kt) para a lista estrita de funcionalidades suportadas e removidas nesta versão do veículo.
> **Suíte BDD & Auditoria Completa:** veja [`docs/bdd/README.md`](docs/bdd/README.md) e [`docs/bdd/AUDIT_BACKLOG.md`](docs/bdd/AUDIT_BACKLOG.md).

## Principais Recursos (`v3.2.x`)

### 1. Cockpit Dual-Theme (Oceano Translúcido & Obsidian Detalhado) + Grade Customizável
- **Oceano Translúcido (Padrão):** palco espacial 3D em tela cheia com **Estacionado (`P`/`R`/`N`)** (alcance expansível, TPMS `bar ⇄ PSI`, Meta SoC, LKA 3-posições, direção, pílula Perfil/Voz e propulsão DM-i) e **Modo Estrada (`D`)** minimalista com console ergonômico inferior.
- **Obsidian Detalhado (Secundário):** cockpit em 3 colunas com gráfico sparkline de consumo, TPMS (`bar ⇄ PSI`), bateria 12V, 8 atalhos de carroceria e controles completos de condução/ADAS/Meta SoC.
- **Central de Controle Máximo de Autonomia & Consumo (`km/L`):** alternância direta `km/L ⇄ L/100km`, gráfico sparkline de consumo, registro manual de abastecimentos na bomba para cálculo real de `km/L`, calibração de tanque (**60 L**) / bateria Blade (**18.3 kWh**) / tarifas de energia e gasolina, além de controle rápido de **Modo de Condução (`Eco`/`Normal`/`Sport`/`Neve`)**, **Modo Híbrido (`EV`/`HEV`)** e **Meta de SoC (0–70%)**.
- **Atalhos Diretos de Carroceria & Conforto:** controle dos **4 vidros** (fresta 15%, abrir/fechar todos com espaçamento de 400 ms e toggle individual `FL`/`FR`/`RL`/`RR`), **Teto Solar Panorâmico**, **Cortina do Teto**, **Porta-Malas**, **Travas**, **Clima (`A/C`, `AUTO`, `Max Cool`, `SYNC/DUAL`, `Ventilador 0–7`, `Recirculação`, `Desembaçador Diant./Tras.`, `PM2.5`, `Hot Day Start`)**, **Bancos Dianteiros (Ventilação/Aquecimento)** e **Farol/Buzina**.
- **Grade Customizável + Dock Editável:** alternância entre o Cockpit Luxury e o painel editável de widgets (`Estacionado`, `Dirigindo`, `Carregando` — arrastar, redimensionar `1x`/`2x`, renomear, adicionar/remover entre 13 categorias) e barra inferior (Dock) customizável.

### 2. Ponte Real BYD DiLink 3.0 (`autoservice` CANFD)
- Integração nativa via `service call autoservice` (`tx 5/6/7`, usando exclusivamente `tx 6` para escrita segura) combinada com reflexão sobre as **7.193 constantes de `BYDAutoFeatureIds`**.
- **FIDs e enums validados em hardware DiLink 3.0 `13.1.32.2608`** (Eco/Normal/Sport/Neve, EV/HEV, Meta SoC, Vidros, Teto Solar, Cortina, Bancos, A/C, TPMS, Bateria 12V e kW em tempo real).
- Validação honesta de resposta (`parseWriteReply` detectando recusas `-10011`/`-10014`) + auditoria completa de mapeamento de botões no diagnóstico.

### 3. Tela Dividida em Proporção Livre (Freeform Mode 5)
- Abre dois aplicativos lado a lado em **qualquer proporção** (ex.: **Waze + YouTube / YouTube ReVanced** `70/30`, **Waze + Spotify** `65/35`, etc.) dentro da área útil segura da tela (`80..990 px`).
- Executa [`AdbWindowTool`](app/src/main/java/br/com/songplus/companion/split/AdbWindowTool.kt) via `app_process /system/bin` (ADB local autorizado pelo usuário) acionando `IActivityTaskManager` (`setTaskResizeable` → `setTaskWindowingMode(5)` → `resizeStack` → `resizeTask`), contornando a limitação 50/50 do split nativo do Android 10 / BYD.
- Detecção automática de **YouTube ReVanced** (`app.revanced.android.youtube`) como fallback quando o YouTube oficial não está instalado.

### 4. Bass Booster & Equalizador DSP de 10 Bandas
- Motor de áudio global mantido ativo em segundo plano pelo `CompanionService`, combinando **`DynamicsProcessing` (PreEQ de 10 bandas + Limiter de alta prioridade)**, **`BassBoost`**, **`Equalizer`** e **`LoudnessEnhancer`**, com varredura e acoplamento automático às sessões ativas do `AudioFlinger` *(validado no veículo real)*.

### 5. Redirecionamento Seguro do Botão Home & Barra Inferior Personalizada
- **ATENÇÃO (DiLink 3.0 `13.1.32.2608`):** o manifesto do `:app` **NÃO** declara `android.intent.category.HOME` porque o PackageInstaller da BYD rejeita a instalação com *"Fail in installation of desktop apps"*.
- O redirecionamento do botão Home é feito de forma segura via [`SongPlusAccessibilityService`](app/src/main/java/br/com/songplus/companion/service/SongPlusAccessibilityService.kt), combinado com a **barra inferior personalizada** (via `TYPE_ACCESSIBILITY_OVERLAY` com fallback `TYPE_APPLICATION_OVERLAY`) que substitui os botões inferiores do sistema (`Voltar`, `Home`, `Recentes`, `Waze`, `YouTube`, `Spotify`, `Split`, `Apps`, `Clima`, `Vol -/+`) e oculta a barra nativa via `policy_control immersive.navigation=*` ou `wm overscan`, com restauração em 1 toque em **Configurações**.

### 6. Ecossistema Completo de Automação e Conectividade
- **Perfis de Motorista (Software):** modos de condução, regeneração, sensação de direção/freio, ADAS, Split e EQ *(sem memória física de banco, inexistente no Song Plus 2024 Brasil)*.
- **Janelas Flutuantes (Overlays):** botão rápido arrastável e mini-painel de telemetria sobre Waze/YouTube/CarPlay.
- **Viagens, Recargas & SOH:** histórico de custos de recarga **AC (até 6,6 kW)**, economia vs. gasolina e estimativa de SOH da bateria Blade de 18.3 kWh.
- **Dashcam & Sentinela:** gravação em ring-buffer local com proteção de clipes, detecção de movimento e corte em bateria baixa (≤ 20%). Nas centrais BYD (DiLink 3/4) as 4 câmeras 360° **não aparecem no Camera2**; o app usa `android.hardware.AVMCamera` (via `/system/framework/bmmcamera.jar`) e concede `BYDAUTO_PANORAMA_*` por ADB local automaticamente. Grava grade 2×2 (ou uma câmera: Frontal/Traseira/Esquerda/Direita, escolhida em *Câmeras*) em MP4 H.264 e oferece visualização **ao vivo** (botão *Ao vivo*, Web Dashboard e app mobile).
- **Mapa & Autonomia (tela única):** a antiga tela de Autonomia foi unificada ao Mapa (alternância *Mapa & Rota* ⇄ *Autonomia*, resumo ao vivo de autonomia na barra), nos designs Oceano e Obsidian, com transição única (fade 160 ms) entre Cockpit · Widgets · Clima · Mapa · Config.
- **Carro Conectado 100% Local:** Web Dashboard (`:8787`), MQTT 3.1.1 com Auto-Discovery para Home Assistant, alertas Telegram, trava/destrava por proximidade Bluetooth, backup LAN/NAS, backup/restauração JSON, comandos de voz PT-BR e verificador de atualizações OTA via GitHub Releases.

### 7. App Mobile Android (`:mobile` — *Song Plus Mobile*)
Aplicativo Android dedicado para smartphone (Kotlin, `minSdk 26`, tema Obsidian Luxury) que se conecta ao carro pela internet ou rede local para exibir toda a telemetria, câmeras, histórico de autonomia e controles remotos:
- **Dois modos de conexão pela Internet + Modo Demo:**
  - **Direto / Túnel HTTP(S):** conecta diretamente ao `WebDashboardServer` do carro (LAN, Tailscale ou Cloudflare Tunnel) com suporte opcional a autenticação por token (`X-SongPlus-Token` / `Authorization: Bearer`). Suporta telemetria, frame ao vivo, controles, download de MP4 e detalhes completos de rotas GPS.
  - **Nuvem / Relay (`CarCloudSyncManager`):** o carro conectado à internet envia periodicamente o pacote completo (`telemetry` — bateria, histórico de autonomia, viagens, recargas, rotas, status de câmeras, lista de clipes e snapshot JPEG) para um endpoint REST genérico ou Firebase Realtime Database, e executa comandos enfileirados pelo celular com confirmação (`command_ack`).
  - **Modo Demo:** permite explorar todas as telas, gráficos, rotas e controles antes de parear com o veículo.
- **Pareamento rápido em 1 toque:** no app do carro (aba *Avançado → Parear*), copie o link `songplus://pair?...` e cole no app celular (ou abra diretamente o link).
- **5 abas completas:**
  - **Início:** autonomia Total/EV/Combustível, barras de Bateria Blade e Tanque, chips live, atalhos rápidos remotos (travas, A/C, vidros, teto solar, porta-malas, farol/buzina), carroceria e TPMS 4 rodas (`bar ⇄ PSI`).
  - **Bateria & Autonomia:** gráfico interativo (`SoC %`, `Total km`, `EV km`, `km/L`, `12V`) com filtros (`24h`, `7d`, `30d`, `Tudo`), KPIs de consumo/economia e listas de Viagens, Recargas e Rotas GPS (com mapa `osmdroid` e gráfico de elevação/inclinação).
  - **Câmeras:** preview JPEG ao vivo com auto-refresh opcional, controles remotos de Dashcam/Sentinela, disparo de *Salvar Evento Agora* e gerenciamento de clipes (reproduzir, exportar MP4, proteger e excluir).
  - **Controles:** clima granular (temperaturas motorista/passageiro, ventilador, AUTO, Eco, SYNC, recirculação, desembaçadores, purificador, ionizador), bancos, modos de condução/energia/meta SoC e carroceria.
  - **Opções & Exportação:** configuração de conexão e alertas, unidades (`km/L ⇄ L/100km`, `bar ⇄ PSI`), cache local e exportação/compartilhamento (`FileProvider` + SAF) em JSON completo, CSV Excel (viagens/recargas e autonomia), Resumo Executivo TXT, GPX/JSON de rota e foto JPG da câmera.

## Permissões e Funcionamento na `13.1.32.2608`
- **Instalando apenas o APK:** Cockpit Luxury, controle de autonomia/`km/L`, edição de widgets/dock, perfis, histórico de viagens/SOH, Bass Booster & EQ 10 bandas, Web Dashboard, backup JSON, voz PT-BR e OTA.
- **Acessibilidade (habilitada no Android):** interceptação do botão Home para abrir o launcher automaticamente.
- **Sobrepor a outros apps:** botão flutuante e mini-telemetria.
- **ADB local (`127.0.0.1:5555` + *"Sempre permitir"* uma única vez):** Tela Dividida Livre (Freeform Mode 5), comandos reais via `autoservice`, *Manter Wi-Fi Ligado* e Diagnóstico avançado.

## Como Compilar e Testar

```bash
./gradlew :app:assembleDebug :mobile:assembleDebug --no-daemon
./gradlew :app:testDebugUnitTest :mobile:testDebugUnitTest --no-daemon
```

- **APKs gerados:**
  - Carro (DiLink 3.0): `app/build/outputs/apk/debug/app-debug.apk`
  - Celular (Android Mobile): `mobile/build/outputs/apk/debug/mobile-debug.apk`
- **Screenshots de teste:**
  - `app/build/test-screenshots/`
  - `mobile/build/test-screenshots/`

### Instalação via ADB no veículo e no celular
```bash
# No veículo
adb connect <IP_DO_CARRO>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk

# No celular Android
adb install -r mobile/build/outputs/apk/debug/mobile-debug.apk
```
