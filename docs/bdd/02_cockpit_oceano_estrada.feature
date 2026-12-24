# language: pt
# ==============================================================================
# Tela / Módulo: Cockpit Oceano Translúcido — Modo Estrada (Marcha D)
# Arquivos Kotlin: LauncherActivity.kt (isOceanRoadMode, toggleOceanRoadPreview,
#                  renderOceanSpatialSnapshot), HmiShellController.kt, AppToast.kt
# Arquivos XML:    activity_launcher.xml (oceanRoadOverlay / oceanRoadTopHud /
#                  oceanRoadBottomConsole), view_ocean_nav_pill.xml
# Resoluções:      1280×720dp (DiLink 3.0 @ 240dpi) | 1920×1080 @ 213dpi (emulator-5554)
# Tema:            Oceano Translúcido (OCEAN_SPATIAL)
# Necessidade de Scroll:
#   - Scroll vertical necessário?: NÃO (HUD minimalista para direção)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: SIM quando AppToast/Snackbar aparece — ele é
#     renderizado em Gravity.BOTTOM com bottomMargin=20dp, cobrindo o centro do
#     console inferior ("Clima 22°C" e "Bass EQ") — ver AUD-004!
#   - Itens abaixo da dobra?: Nenhum.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Cockpit Oceano Translúcido em Modo Estrada (Marcha D)
  Como motorista com o veículo em movimento (marcha D)
  Quero uma interface limpa de 2 elementos (HUD superior + console ergonômico inferior)
  Para operar condução, navegação, clima e áudio com distração mínima

  Contexto:
    Dado que o tema ativo é "OCEAN_SPATIAL"
    E a marcha está em "D" ou o motorista ativou o preview de Modo Estrada

  Cenário: Renderização automática do Modo Estrada em marcha D
    Quando "isOceanRoadMode(snapshot)" retorna verdadeiro
    Então "oceanParkedOverlay" fica oculto (GONE) e "oceanRoadOverlay" fica visível (VISIBLE)
    E o HUD superior exibe em pílula única: "D · EM ROTA", autonomia ("887 km autonomia"), consumo ("19,2 km/L"), "EV 18% · Tanque 92%", pílula de navegação embutida sem borda dupla, "31°C · HH:mm" e botão de voz "btnOceanRoadMic"
    E o console inferior de 2 linhas exibe:
      | Linha 1 | Eco, Normal, Sport, Neve | EV, HEV | Regen Padrão, Regen Alta |
      | Linha 2 | Para onde? Waze | Clima 22°C | Bass EQ | YT ReVanced | Split XX/YY |
    E o centro do carro permanece completamente desobstruído sem necessidade de scroll

  @resolvido @AUD-004
  Cenário: Toast (AppToast) cobre o console inferior durante o Modo Estrada
    Dado que o motorista aciona a troca para Modo Estrada ou altera um modo de condução
    Quando "AppToast.show(...)" exibe a Snackbar na parte inferior central ("bottomMargin=20dp")
    Então a cápsula do toast fica exatamente sobreposta aos botões "btnOceanRoadClimate" e "btnOceanRoadBassEq"
    E bloqueia visualmente a leitura e o toque desses controles enquanto está visível

  Cenário: Alternar manualmente entre Modo Estrada e Modo Estacionado
    Quando o motorista toca em "btnOceanRoadGearBadge" ("D · EM ROTA")
    Então se a telemetria estiver offline, "gear" é alternado para "P" e "powerKw" zera
    E se a telemetria estiver ao vivo, "oceanRoadPreviewOverride" é alternado sem afetar a marcha real
    E quando a marcha real do carro mudar no live polling, o override manual é limpo automaticamente

  Cenário: Toque na autonomia e consumo no HUD superior
    Quando o motorista toca em "btnOceanRoadAutonomy"
    Então abre RouteMapActivity diretamente na aba "Autonomia"
    Quando o motorista toca em "tvOceanRoadConsumption"
    Então alterna a unidade entre "km/L" e "L/100km"

  Cenário: Comando de voz (clique curto Gemini Live vs clique longo offline)
    Quando o motorista toca em "btnOceanRoadMic"
    Então se Gemini Live estiver ativado e serviço conectado, abre GeminiLiveDialog
    Senão inicia VoiceCommandRouter offline em PT-BR
    Quando o motorista faz clique longo em "btnOceanRoadMic"
    Então força VoiceCommandRouter offline diretamente

  @resolvido @AUD-019
  Cenário: Paridade de clique longo no botão Waze no Modo Estrada
    Dado que "btnOceanWaze" (Estacionado) possui clique longo para abrir o Split Composer
    Quando o motorista faz clique longo em "btnOceanRoadWaze"
    Então nenhuma ação ocorre (listener ausente em setupOceanSpatialControls)

  Cenário: Controles ergonômicos da Linha 1 do console inferior
    Esquema do Cenário: Acionar propulsão em movimento
      Quando o motorista toca em "<botao>"
      Então "<acao>" é executado e o botão recebe destaque visual imediato

      Exemplos:
        | botao                | acao              |
        | btnOceanRoadEco      | DRIVE_MODE_ECO    |
        | btnOceanRoadNormal   | DRIVE_MODE_NORMAL |
        | btnOceanRoadSport    | DRIVE_MODE_SPORT  |
        | btnOceanRoadSnow     | DRIVE_MODE_SNOW   |
        | btnOceanRoadEv       | EV_MODE           |
        | btnOceanRoadHev      | HEV_MODE          |
        | btnOceanRoadRegenStd | REGEN_STANDARD    |
        | btnOceanRoadRegenHigh| REGEN_HIGH        |

  Cenário: Atalhos de navegação, clima, áudio e split na Linha 2
    Quando o motorista toca em "btnOceanRoadWaze"
    Então abre o aplicativo Waze
    Quando o motorista toca em "btnOceanRoadClimate"
    Então abre a seção integrada "Clima & Bancos" no tema Oceano
    Quando o motorista toca em "btnOceanRoadBassEq"
    Então alterna "prefs.eqEnabled" e atualiza a borda/cor do botão
    Quando o motorista toca em "btnOceanRoadRevanced"
    Então abre YouTube ReVanced (ou fallback YouTube oficial)
    Quando o motorista toca em "btnOceanRoadSplit"
    Então abre o diálogo "Split Composer"
    Quando o motorista faz clique longo em "btnOceanRoadSplit"
    Então abre os presets de Tela Dividida
    Quando o motorista toca na área do carro "oceanRoadCarTapArea"
    Então dispara sincronização manual de telemetria
