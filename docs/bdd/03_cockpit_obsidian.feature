# language: pt
# ==============================================================================
# Tela / Módulo: Cockpit Obsidian Detalhado (3 Colunas)
# Arquivos Kotlin: LauncherActivity.kt (luxuryCockpitContainer,
#                  setupLuxuryCockpitControls, renderHeroSnapshot),
#                  ConsumptionSparklineView.kt, HmiShellController.kt
# Arquivos XML:    activity_launcher.xml, view_obsidian_top_bar.xml,
#                  view_obsidian_footer_bar.xml
# Resoluções:      1280×720dp (DiLink 3.0 @ 240dpi) | launcher_v2_parked.png
# Tema:            Obsidian Detalhado (OBSIDIAN_DETAILED — secundário)
# Necessidade de Scroll:
#   - Scroll vertical necessário?: NÃO (grade 3 colunas desenhada para caber em 720dp)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO (footer fixo de borda a borda em @dimen/obsidian_footer_height)
#   - Itens abaixo da dobra?: Nenhum.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Cockpit Obsidian Detalhado em 3 colunas
  Como motorista que prefere máxima densidade de telemetria e controles
  Quero visualizar autonomia, gráfico sparkline, TPMS, 12V, carroceria e condução DM-i em uma só tela
  Para acompanhar e comandar o veículo sem trocar de tela

  Contexto:
    Dado que "prefs.cockpitTheme" está definido como "OBSIDIAN_DETAILED"
    E o LauncherActivity está na seção "HomeSection.COCKPIT"

  Cenário: Renderização inicial limpa sem scroll em 1280×720dp
    Quando a tela renderiza
    Então a barra superior "obsidianTopBar" exibe saudação dinâmica ("Bom dia/Boa tarde/Boa noite, <Nome>"), subtítulo de estado ("P · ESTACIONADO · SONG PLUS DM-i 2024"), 5 abas com ícones ("Cockpit", "Widgets", "Clima", "Mapa", "Config"), temperatura + relógio, perfil "P1 ▾", voz e botão "BYD"
    E a coluna esquerda exibe o card "AUTONOMIA COMBINADA" e o card "CONSUMO EM TEMPO REAL" (com ConsumptionSparklineView)
    E o palco central exibe o Song Plus DM-i 2024 Branco, pill "12V · Sync", pill "TPMS (bar)" e 8 tiles 2×4 ("Vidros", "Teto Solar", "Cortina", "Malas", "Travado", "22°C · V2", "Bancos", "Farol")
    E a coluna direita exibe "Controles de Condução DM-i" (badge CANFD LIVE/STANDBY, Regeneração, Direção, Freio, Assistência de Faixa + Normal/Sport, Energia, Modo de Condução, Meta SoC e card "Na estrada agora" + "Zerar viagem")
    E o footer fixo exibe "Para onde? Waze", "YT ReVanced", "Split XX/YY", status da cabine, ícone Overlays e "Bass EQ"

  Cenário: Renomear nome exibido na saudação do motorista
    Quando o motorista toca na área da saudação ("btnGreetingArea")
    Então abre o diálogo "Nome na Saudação"
    Quando preenche "Luiz" e toca em "Salvar"
    Então "prefs.driverDisplayName" é salvo e o cabeçalho atualiza imediatamente

  Cenário: Alternar unidade de consumo e TPMS
    Quando o motorista toca em "btnToggleUnitKmL"
    Então alterna entre "km/L ⇄" e "L/100 ⇄" atualizando instantâneo, viagem, sua média e BYD 50 km
    Quando o motorista toca em "cardTpms"
    Então alterna entre "bar" (ex.: "2,47 · 2,47 · 2,45 · 2,47") e "PSI" (ex.: "36 · 36 · 35 · 36")

  Cenário: Abrir Autonomia a partir dos cards de hero e consumo
    Quando o motorista toca em "cardAutonomyHero", "cardConsumption" ou "btnOpenAutonomyCenter"
    Então RouteMapActivity abre diretamente na aba "Autonomia"

  Cenário: Voltar à tela original BYD
    Quando o motorista toca em "btnBydHome"
    Então o app pausa a interceptação do botão Home por 20 segundos
    E inicia a Activity Home original da central BYD (ou exibe toast caso ausente)

  Cenário: Interagir com o seletor de perfil (P1 ▾) e Overlays
    Quando o motorista toca em "btnProfilePill"
    Então o popover de Perfis de Motorista (software — sem memória física de banco) abre ancorado
    Quando o motorista toca em "btnOverlays" no footer
    Então o popover de Overlays & Barra Inferior abre ancorado

  Cenário: Acionar os 8 atalhos de carroceria e conforto do palco central
    Esquema do Cenário: Atalho no grid 2×4 do palco central
      Quando o motorista toca em "<tile>"
      Então o comportamento esperado é "<resultado>"

      Exemplos:
        | tile         | resultado                                                    |
        | tileWindows  | Abre popover de Vidros ancorado ao tile                      |
        | tileSunroof  | Abre popover de Teto Solar ancorado ao tile                  |
        | tileSunshade | Alterna SUNSHADE_OPEN / SUNSHADE_CLOSE                       |
        | tileTrunk    | Executa TRUNK_TOGGLE                                         |
        | tileLocks    | Alterna DOORS_UNLOCK / DOORS_LOCK                            |
        | tileClimate  | Abre seção Clima & Bancos (sincroniza A/C se ADB conectado)  |
        | tileSeats    | Abre seção Clima & Bancos                                    |
        | tileLights   | Executa LIGHTS_FLASH_HORN                                    |

  Cenário: Gerenciar viagem atual a partir do botão "Zerar viagem"
    Quando o motorista toca em "btnTripTimerCard"
    Então abre lista de opções com "Ver Histórico & Exportar", "Encerrar viagem atual" (ou "Exportar CSV agora") e "Zerar contador de viagem"

  @resolvido @AUD-020
  Cenário: Rótulo do botão "Zerar viagem" abre menu completo em vez de apenas zerar
    Dado que o botão exibe literalmente "Zerar viagem"
    Quando o motorista toca nele
    Então o app abre um menu com 3 ações (Histórico, Exportar/Encerrar, Zerar), diferente da ação direta do nome

  @resolvido @AUD-021
  Cenário: Botão "Widgets" no Obsidian funciona como toggle, mas no Oceano não
    Dado que o usuário está na seção Widgets
    Quando toca novamente na aba "Widgets" em Obsidian
    Então volta para o Cockpit; porém em Oceano permanece em Widgets
    (inconsistência em LauncherActivity.kt linha 971)

  Cenário: Rótulo "Bancos" quando desligado e redundância de atualização de views
    Quando nenhum banco dianteiro está ativo
    Então "tvTileSeatsState" exibe "Bancos" sem indicar explicitamente "Off" (contrasta com "22°C · V2" do clima)
    E durante polling de 8 segundos "renderHeroSnapshot" reatribui textos e cores mesmo em seções ocultas (ver @AUD-022)
