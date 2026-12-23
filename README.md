# Song Plus Companion v2.2.1 (DiLink 3.0 · `13.1.32.2608`)

Aplicativo Android (Kotlin) **100% local, open-source e sem nuvem obrigatória**, desenvolvido para o **BYD Song Plus DM-i 2024 (Brasil · Branco)** rodando **DiLink 3.0 / firmware `13.1.32.2608`** (Android 10 / API 29, `1920×1080`, `240 dpi`, single-OS).

> **Matriz canônica de capacidades:** veja [`CAPABILITIES_SONG_PLUS_2024.md`](CAPABILITIES_SONG_PLUS_2024.md) e [`SongPlus2024Capabilities.kt`](app/src/main/java/br/com/songplus/companion/automation/SongPlus2024Capabilities.kt) para a lista estrita de funcionalidades suportadas e removidas nesta versão do veículo.

## Principais Recursos (`v2.2.1`)

### 1. Cockpit Luxury DM-i de 3 Colunas + Grade Customizável
- **Palco Ambient Obsidian:** exibe o **BYD Song Plus DM-i 2024 Branco** integrado sobre fundo escuro translúcido, com leitura ao vivo de **SoC %**, **autonomia EV/Total**, **potência instantânea (kW)**, **TPMS nas 4 rodas (`bar ⇄ PSI`)**, **bateria 12V**, **marcha (`P`/`D`)** e **temperatura externa** (polling automático a cada 8 segundos).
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

### 5. Abertura pelo Botão Home sem Bloqueio do Instalador BYD
- O manifesto **não declara `android.intent.category.HOME`** (bloqueado pelo instalador BYD com *"Fail in installation of desktop apps"*). Em vez disso, o [`SongPlusAccessibilityService`](app/src/main/java/br/com/songplus/companion/service/SongPlusAccessibilityService.kt) intercepta o retorno à tela inicial configurada pelo usuário para abrir o cockpit automaticamente.

### 6. Ecossistema Completo de Automação e Conectividade
- **Perfis de Motorista (Software):** modos de condução, regeneração, sensação de direção/freio, ADAS, Split e EQ *(sem memória física de banco, inexistente no Song Plus 2024 Brasil)*.
- **Janelas Flutuantes (Overlays):** botão rápido arrastável e mini-painel de telemetria sobre Waze/YouTube/CarPlay.
- **Viagens, Recargas & SOH:** histórico de custos de recarga **AC (até 6,6 kW)**, economia vs. gasolina e estimativa de SOH da bateria Blade de 18.3 kWh.
- **Dashcam & Sentinela:** gravação em ring-buffer local com proteção de clipes, detecção de movimento e corte em bateria baixa (≤ 20%).
- **Carro Conectado 100% Local:** Web Dashboard (`:8787`), MQTT 3.1.1 com Auto-Discovery para Home Assistant, alertas Telegram, trava/destrava por proximidade Bluetooth, backup LAN/NAS, backup/restauração JSON, comandos de voz PT-BR e verificador de atualizações OTA via GitHub Releases.

## Permissões e Funcionamento na `13.1.32.2608`
- **Instalando apenas o APK:** Cockpit Luxury, controle de autonomia/`km/L`, edição de widgets/dock, perfis, histórico de viagens/SOH, Bass Booster & EQ 10 bandas, Web Dashboard, backup JSON, voz PT-BR e OTA.
- **Acessibilidade (habilitada no Android):** interceptação do botão Home para abrir o launcher automaticamente.
- **Sobrepor a outros apps:** botão flutuante e mini-telemetria.
- **ADB local (`127.0.0.1:5555` + *"Sempre permitir"* uma única vez):** Tela Dividida Livre (Freeform Mode 5), comandos reais via `autoservice`, *Manter Wi-Fi Ligado* e Diagnóstico avançado.

## Como Compilar e Testar

```bash
gradle assembleDebug testDebugUnitTest --no-daemon
```

- **Testes automatizados (23 testes):**
  - `SongPlusLogicTest` (10 testes)
  - `SongPlusV2FeaturesTest` (11 testes)
  - `ScreenshotRenderTest` (2 testes de renderização Robolectric com geração de PNGs em `app/build/test-screenshots/`)
- **APK gerado:** `app/build/outputs/apk/debug/app-debug.apk`

### Instalação via ADB no veículo
```bash
adb connect <IP_DO_CARRO>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
