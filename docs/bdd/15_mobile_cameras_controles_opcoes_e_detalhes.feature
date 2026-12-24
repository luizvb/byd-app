# language: pt
# ==============================================================================
# Tela / Módulo: App Mobile (:mobile) — Câmeras, Controles, Opções, Rota & Player
# Arquivos Kotlin: CamerasTabController.kt, ControlsTabController.kt,
#                  ExportOptionsTabController.kt, MobileRouteDetailActivity.kt,
#                  MobileRouteProfileChartView.kt, ClipPlayerActivity.kt,
#                  CarRemoteClient.kt, MobileModels.kt
# Arquivos XML:    tab_mobile_cameras.xml, tab_mobile_controls.xml,
#                  tab_mobile_options.xml, activity_mobile_route_detail.xml,
#                  activity_clip_player.xml
# Resoluções:      1080×2340 (w412dp-h915dp-port-xxhdpi)
# Tema:            Obsidian Graphite
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM em Câmeras, Controles e Opções.
#   - Scroll horizontal necessário?: SIM nas pílulas de métrica de
#     MobileRouteDetailActivity ("HorizontalScrollView").
#   - Sobreposição com dock/footer?: NÃO.
#   - Itens abaixo da dobra?:
#       * Câmeras: botão "Salvar Evento em Sentinela" e lista de clipes filtrável.
#       * Controles: Bancos completos, Condução/Energia/Meta SoC/ADAS e Carroceria.
#       * Opções: demais botões de exportação, unidades, alertas e limpeza de cache.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: App Mobile — Câmeras, Controles Remotos, Opções, Detalhe de Rota e Player
  Como proprietário usando o app no smartphone
  Quero visualizar câmeras, comandar clima/bancos/carroceria válidos para o modelo 2024,
  configurar conexão e reproduzir/exportar rotas e vídeos
  Para operar tudo remotamente com fidelidade à matriz de capacidades

  Cenário: Aba Câmeras — Preview ao vivo, controles remotos e clipes
    Quando o usuário abre a aba "Câmeras"
    Então exibe preview JPEG (ou demo), botões "Atualizar frame" e "Exportar foto", switch de auto-refresh (5s), controles de Dashcam/Sentinela e "Salvar Evento em Sentinela"
    E ao rolar exibe filtros ("Todos", "Sentinela", "Loop") e cards de clipes com "Assistir" (ClipPlayerActivity), "Exportar", "Proteger" e "Excluir"

  @resolvido @AUD-038
  Cenário: Aba Controles exibe recursos PROIBIDOS pela matriz CAPABILITIES_SONG_PLUS_2024.md
    Dado que o Song Plus DM-i 2024 Brasil não possui botão "A/C Eco" nem "Ionizador (Anion)"
    Quando o usuário abre a aba "Controles" ("mobile_tab_controls.xml")
    Então ainda aparecem os botões "Eco" ("btnAcEco" -> "AC_ECO_ON/OFF") e "Ioniz." ("btnAcAnion" -> "AC_ANION_ON/OFF")
    E "MobileModels.kt" ainda persiste os campos removidos "acWindMode" e "dcTariffBrl"
    E "CarRemoteClient.kt" ainda trata "AC_ECO_*" e "AC_ANION_*"

  @resolvido @AUD-039
  Cenário: Limites de temperatura e ventilador divergentes do veículo real no app Mobile
    Quando o usuário ajusta temperatura ou ventilador em "ControlsTabController.kt"
    Então a temperatura trava em "17..30°C" em vez de "17..33°C" (LO/HI suportados no carro)
    E o ventilador trava em "1..7" em vez de "0..7" (impedindo desligar o ventilador pelo ajuste "-")

  @resolvido @AUD-040
  Cenário: Aba Controles não destaca visualmente botões ativos (usa apenas sufixo "✓")
    Quando um modo como "Eco", "EV", "Regen+", "Freio S" ou "Manut." está ativo
    Então apenas o texto recebe " ✓" sobre fundo escuro idêntico aos demais botões
    E o botão "A/C ON" fica sempre verde mesmo quando o título diz "A/C Desligado" (ver "mobile_tab_controls.png"!)

  Cenário: Aba Opções — Conexão, Pareamento, Exportação e Alertas
    Quando o usuário abre a aba "Opções"
    Então vê modos "Direto/Túnel", "Nuvem" e "Demo", campos de URL e token, intervalos ("Manual", "5s", "10s", "30s", "60s"), botões "Testar", "Conectar" e "Parear"
    E ao rolar vê Central de Exportação (JSON completo, Viagens CSV, Autonomia CSV, Resumo TXT, Rota GPX, Foto JPG), switches de unidades/alertas e limpeza de cache

  Cenário: Detalhe de Rota GPS (MobileRouteDetailActivity)
    Quando abre uma rota salva
    Então exibe mapa osmdroid colorido por métrica, pílulas horizontais ("Consumo", "Inclinação", "Potência", "Velocidade", "SoC"), gráfico "MobileRouteProfileChartView", info do ponto selecionado e botões GPX/JSON

  Cenário: Player de Clipes (ClipPlayerActivity)
    Quando toca em "Assistir" em um clipe
    Então abre VideoView com MediaController e botão de compartilhar MP4 (ou exibe erro claro caso o arquivo não exista)
