# language: pt
# ==============================================================================
# Tela / Módulo: Mapa & Autonomia — Aba "Mapa & Rota" (Oceano & Obsidian)
# Arquivos Kotlin: RouteMapActivity.kt, RouteProfileChartView.kt,
#                  RouteModels.kt, RouteRepository.kt, LiveRouteTracker.kt
# Arquivos XML:    activity_route_map.xml
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (05_live_ocean_map.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM apenas na sidebar direita (ScrollView) em
#     telas menores; em 1920×1080 e 1280×720 cabe quase inteiro.
#   - Scroll horizontal necessário?: SIM nas pílulas de métrica do mapa
#     (HorizontalScrollView sobre osmdroid) se estreitar.
#   - Sobreposição com dock/footer?: NÃO no layout; SIM com overlays flutuantes
#     padrão (AUD-002) cobrindo "btnViewMap" e chip "Consumo".
#   - Itens abaixo da dobra?: Nenhum item crítico escondido no estado padrão.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Mapa de Rotas GPS, Telemetria por Ponto e Inclinação
  Como motorista analisando eficiência em subidas, descidas e regeneração
  Quero visualizar a rota sobre mapa OpenStreetMap colorida por métrica e inspecionar cada ponto
  Para entender onde o Song Plus DM-i 2024 gasta ou regenera mais energia

  Contexto:
    Dado que o motorista abriu "RouteMapActivity" na aba "Mapa & Rota"

  @resolvido @AUD-001
  Cenário: Timeout / ANR ao destruir RouteMapActivity após alternar entre Mapa, Autonomia e outras telas
    Dado que RouteMapActivity foi aberta e alternada com Autonomia e LauncherActivity
    Quando o Android tenta destruir a Activity
    Então ocorre "Activity destroy timeout for ActivityRecord{.../.ui.RouteMapActivity}" no logcat
    E a janela exibe o diálogo ANR "Song Plus Companion isn't responding"
    (investigar bloqueio síncrono em osmMapView.onDetach() / AutonomyPanel / I/O JSON na main thread)

  @resolvido @AUD-008
  Cenário: Lacuna de paridade de recursos entre Oceano e Obsidian na aba Mapa & Rota
    Dado que o tema ativo é "OCEAN_SPATIAL"
    Quando "RouteMapActivity.applyCockpitTheme()" configura a tela
    Então oculta o chip de métrica "Velocidade" ("chipMetricSpeed")
    E oculta o botão "Mapa Escuro / Claro" ("btnMapTheme")
    E oculta o gráfico inferior amplo "RouteProfileChartView", exibindo apenas o mini sparkline sem rótulos de eixo ou altitude ("oceanInlineProfileChart")

  @resolvido @AUD-027
  Cenário: Resumo de autonomia na barra superior sem unidades completas
    Quando "renderAutonomyStrip" exibe "⚡ 887 km · EV 6 · Comb 881 · 14,2 kWh/100 ▸ Autonomia"
    Então "EV 6" e "Comb 881" estão sem "km" e "14,2 kWh/100" está sem "km"
    E os textos do card de resumo usam "21,8 km/L" com casa decimal no Obsidian ("14,80 km", "26m 0s") mas "14,8 km", "26 min" no Oceano

  Cenário: Trocar métrica de coloração da rota no mapa
    Quando o motorista toca em "Consumo", "Inclinação", "Potência kW", "Velocidade" (Obsidian) ou "SoC %"
    Então a polyline no mapa osmdroid e o gráfico de perfil são recoloridos conforme a métrica selecionada
    E a legenda no canto inferior esquerdo do mapa é atualizada

  Cenário: Controles flutuantes do mapa (Seguir carro, Enquadrar rota, Mapa Escuro)
    Quando o motorista toca em "Seguir carro"
    Então alterna "prefs.routeFollowCar" e centraliza no último ponto ao ativar
    Quando o motorista toca em "Enquadrar rota"
    Então ajusta o zoom/bounding box para exibir toda a rota gravada
    Quando o motorista toca em "Mapa Escuro" (Obsidian)
    Então alterna filtro de cores escuro/claro nos tiles osmdroid

  Cenário: Inspecionar pontos da rota (◀ / ▶, toque no mapa ou gráfico)
    Quando o motorista toca em "◀" ("btnPrevPoint"), "▶" ("btnNextPoint"), em um ponto da polyline ou arrasta o gráfico de perfil
    Então o inspetor exibe número "#N", consumo grande, inclinação, altitude, velocidade, potência kW, SoC % e horário do ponto

  Cenário: Calibrar zero do inclinômetro
    Quando o motorista toca em "tvLiveInclinometer" (ex.: "Inclinação: +2,4%") ou no rodapé Obsidian
    Então "calibrateInclinometerNow()" define a inclinação atual como zero relativo
    E exibe toast confirmando calibração ou avisando caso o acelerômetro esteja indisponível

  Cenário: Iniciar e parar rastreio de rota GPS com verificação de permissão
    Quando o motorista toca em "● Rastrear"
    Então se não houver permissão de localização, solicita ACCESS_FINE_LOCATION
    E ao iniciar o rastreio, a aba "Mapa" em todas as barras superiores muda para pílula âmbar "● Rota +X%"
    Quando toca novamente para parar
    Então salva a sessão no RouteRepository e exibe toast com resumo

  Cenário: Escolher rota salva e exportar GPX/JSON
    Quando o motorista toca em "Rotas"
    Então abre diálogo listando sessões salvas (com opção de excluir)
    Quando o motorista toca em "GPX" / "Exportar GPX"
    Então abre diálogo para exportar ou compartilhar GPX/JSON via FileProvider

  Cenário: Alternar entre "Mapa & Rota" e "Autonomia"
    Quando o motorista toca em "btnViewAutonomy" ou na faixa "tvAutonomyStrip"
    Então "mapMainArea" oculta, "autonomyPanelHost" exibe AutonomyPanel com fade de 160ms
    Quando toca em "btnViewMap" ou na aba "Mapa" da barra superior
    Então retorna ao mapa sem recriar a Activity
