# language: pt
# ==============================================================================
# Tela / Módulo: Mapa & Autonomia — Aba "Autonomia" (Oceano & Obsidian)
# Arquivos Kotlin: AutonomyPanel.kt, AutonomyDualGaugeView.kt,
#                  AutonomyTrendChartView.kt, AutonomyHistoryRepository.kt,
#                  TripAndBatteryRepository.kt, TripDialogs.kt
# Arquivos XML:    activity_autonomy.xml (embedado dentro de autonomyPanelHost
#                  em RouteMapActivity.kt com NestedScrollView fillViewport=true)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (06_live_ocean_autonomy.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM — porém atualmente o container raiz
#     aperta a Linha 1 (248dp) + Linha 2 (weight=1) dentro do viewport fixo
#     de ~716px, fazendo com que os subtítulos dos 4 KPIs sejam CORTADOS em
#     5–8px e a base do gráfico / lista seja empurrada para fora/coberta!
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: SIM (gráfico de tendência e lista de
#     atividades/projeção ficam cortados logo acima do dock/footer — AUD-009).
#   - Itens abaixo da dobra?: SIM (rodapé do gráfico com mín/méd/máx e itens
#     inferiores da lista Atividade e Projeção & Custo).
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Estúdio de Autonomia, Consumo, Tendências e Projeção DM-i
  Como motorista acompanhando autonomia EV/combustível e custo por km
  Quero ver gauge duplo, 4 KPIs completos, controles DM-i, gráfico interativo,
  histórico de viagens/recargas AC e projeção de custos sem cortes
  Para maximizar economia e saúde da bateria Blade de 18,3 kWh

  Contexto:
    Dado que RouteMapActivity está aberta na aba "Autonomia" (EXTRA_VIEW_AUTONOMY = true ou clique em "Autonomia")

  @resolvido @AUD-009
  Cenário: Corte vertical severo nos subtítulos dos 4 cards KPI
    Dado que AutonomyPanel é exibido em 1280×720dp ou 1920×1080 @ 213dpi
    Quando o layout mede a Linha 1 fixa em 248dp com 2 linhas de KPIs + barra DM-i (64dp)
    Então "tvKpiNowSub" é cortado para apenas ~6px de altura ("[743,334][931,340]")
    E "tvKpiByd50Sub" é cortado para ~8px de altura ("[1339,332][1536,340]")
    E "tvKpiUserAvgSub" é cortado pela metade
    E "tvKpiTripSub" é cortado para ~5px de altura ("[1339,445][1487,450]")

  @resolvido @AUD-010
  Cenário: Gráfico de tendência e painel lateral cortados na base pelo espaço insuficiente
    Dado que "autonomyPanelHost" envolve "activity_autonomy.xml" em um NestedScrollView com fillViewport=true
    E a Linha 2 usa "layout_height=0dp, layout_weight=1"
    Quando o usuário tenta rolar "06b_live_ocean_autonomy_scroll.png"
    Então o scroll não revela o conteúdo inferior porque o próprio painel foi comprimido na altura do host
    E o eixo X / resumo mín-méd-máx do "AutonomyTrendChartView" e os cards inferiores de "Atividade" / "Projeção & Custo" ficam cortados

  Cenário: Controles do cabeçalho da aba Autonomia
    Quando o motorista observa o cabeçalho
    Então "btnBackAutonomy" e "btnAutonomyOpenMap" estão ocultos no modo embarcado (embedded = true)
    E permanecem visíveis: "km/L ⇄", "Histórico", "↻ Sync" e "⚙ Calibrar"
    Quando toca em "km/L ⇄"
    Então alterna todos os KPIs e chips entre "km/L" e "L/100"
    Quando toca em "Histórico"
    Então abre TripDialogs.showConsumptionHistoryDialog
    Quando toca em "↻ Sync"
    Então dispara refreshLiveTelemetryNow(priority = true)
    Quando toca em "⚙ Calibrar"
    Então abre diálogo para ajustar tanque (60 L), bateria (18,3 kWh), gasolina e tarifa AC (sem tarifa DC!)

  Cenário: Gauge duplo (EV / Combustível) e chips de detalhamento
    Então "AutonomyDualGaugeView" exibe arco EV em ciano e arco Combustível em âmbar com autonomia total central
    E os chips inferiores exibem "X km EV (Y% · Z kWh)" e "W km Comb. (P% · Q L)"

  Cenário: Controles rápidos DM-i dentro do estúdio de Autonomia
    Quando o motorista toca em "EV"/"HEV", "Eco"/"Norm"/"Sport"/"Neve", "Off"/"30%"/"50%"/"70%" ou "Padr."/"Elev."
    Então a ação correspondente é enviada ao VehicleController e os estados visuais atualizam

  @resolvido @AUD-028
  Cenário: Abreviações inconsistentes ("Norm", "Padr.", "Elev.") frente ao Cockpit
    Então o painel usa "Norm", "Padr.", "Elev." enquanto o Cockpit usa "Normal", "Padrão", "Alto" / "Regen Alta"

  Cenário: Gráfico interativo "Evolução & Tendência" (6 métricas × 4 períodos)
    Quando o motorista alterna entre "km/L", "Total km", "EV km", "SoC %", "kWh/100", "12V"
    E alterna entre "24h", "7d", "30d", "Tudo"
    Então "AutonomyTrendChartView" recalcula a série, linhas de referência e exibe o tooltip ao arrastar

  Cenário: Aba lateral "Atividade" (estado vazio e populado)
    Quando não há viagens nem recargas salvas
    Então exibe o card vazio "Sem registros ainda" com orientação sobre gravação automática D → P
    Quando toca em "+ Abastec. / Viagem"
    Então abre diálogo para registrar distância/litros/kWh (com validação de distância > 0)
    Quando toca em "+ Recarga AC"
    Então abre diálogo para registrar recarga AC Tipo 2 (até 6,6 kW, validando SoC final > inicial e kWh > 0)
    Quando toca em "CSV"
    Então exporta o histórico em CSV e exibe toast com o caminho salvo
    Quando toca em "Ver tudo ↗"
    Então abre o diálogo completo de histórico de consumo

  Cenário: Aba lateral "Projeção & Custo"
    Quando o motorista toca em "Projeção & Custo"
    Então exibe barras comparativas de custo/km (EV, Híbrido 50 km, Gasolina comum), projeção tanque cheio, bateria 100% EV, SOH estimado e dica inteligente de eficiência

  Cenário: Zerar viagem atual
    Quando o motorista toca em "Zerar" no KPI "VIAGEM ATUAL · AUTO D→P"
    Então reinicia os contadores da sessão atual e exibe toast "Viagem atual zerada!"
