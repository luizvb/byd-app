# language: pt
# ==============================================================================
# Tela / Módulo: App Mobile (:mobile) — Abas Início & Bateria
# Arquivos Kotlin: MobileMainActivity.kt, HomeTabController.kt,
#                  BatteryAutonomyTabController.kt, AutonomyHistoryChartView.kt
# Arquivos XML:    activity_mobile_main.xml, tab_mobile_home.xml, tab_mobile_battery.xml
# Resoluções:      1080×2340 (w412dp-h915dp-port-xxhdpi) — mobile_tab_home.png,
#                  mobile_tab_battery.png
# Tema:            Obsidian Graphite (único tema no mobile)
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (ambas as abas usam ScrollView raiz).
#   - Scroll horizontal necessário?: SIM na faixa de métricas do gráfico da aba
#     Bateria ("HorizontalScrollView").
#   - Sobreposição com dock/footer?: NÃO (BottomNavigationView fixa abaixo do ScrollView).
#   - Itens abaixo da dobra?:
#       * Início: status de segurança (Dashcam/Sentinela) e última ação abaixo do card TPMS.
#       * Bateria: KPIs (Distância/Média/Economia) e listas Viagens/Recargas/Rotas abaixo dos botões CSV/JSON/Resumo.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: App Mobile — Monitoramento na aba Início e Histórico na aba Bateria
  Como proprietário fora do carro usando smartphone Android
  Quero visualizar autonomia, bateria Blade, tanque, TPMS, atalhos rápidos e histórico de viagens/recargas/rotas
  Para acompanhar meu Song Plus DM-i 2024 remotamente ou em Modo Demo

  Contexto:
    Dado que o aplicativo Song Plus Mobile está aberto no MobileMainActivity
    E o cabeçalho exibe título, badge de status ("● Modo Demo" / Online / Offline), marcha/hora e botão de atualizar

  Cenário: Aba Início — Renderização, atalhos rápidos e scroll completo
    Quando a aba "Início" é exibida
    Então apresenta banner de aviso (no Modo Demo), card hero (867 km, Song Plus branco, barras Blade e Tanque, 4 chips: temp, kW, km/h, EV/Eco)
    E exibe 6 atalhos rápidos em grade 2×3 ("Travado", "A/C OFF", "Fresta 15%", "Abrir Teto", "Porta-Malas", "Localizar")
    E ao rolar exibe o card "Carroceria & Pneus (TPMS)" (DE/DD/TE/TD em bar ou PSI), resumo de segurança e última ação

  Cenário: Alternar unidade TPMS (bar ⇄ PSI) na aba Início
    Quando o usuário toca em "cardHomeTpms"
    Então "prefs.showTpmsBar" é invertido e os 4 valores mudam entre "2,48 bar" e "36 PSI"

  Cenário: Aba Bateria — Gráfico interativo, filtros e exportação
    Quando o usuário seleciona a aba "Bateria"
    Então exibe card "BATERIA BLADE 18,3 KWH" (SoC exacto, kWh, status de carga, Meta SoC, SOH, 12V, EV km)
    E exibe "Histórico de Autonomia & Bateria" com 5 métricas ("SoC %", "Total km", "EV km", "km/L", "12V") e 4 períodos ("24h", "7d", "30d", "Tudo")
    E ao tocar/arrastar no "AutonomyHistoryChartView" atualiza "tvChartSelection" com data, SoC, EV, Total e 12V
    E exibe botões "CSV", "JSON" e "Resumo"

  Cenário: Listas de Viagens, Recargas e Rotas GPS na aba Bateria
    Quando o usuário rola até a seção inferior e alterna entre "Viagens", "Recargas" e "Rotas"
    Então exibe os respectivos cards com badges e detalhes
    Quando toca em uma rota GPS na lista "Rotas"
    Então abre "MobileRouteDetailActivity" com mapa osmdroid e gráfico de perfil

  @resolvido @AUD-036
  Cenário: Exibição de "km/L" quebrando linha no resumo do gráfico e rótulos empilhados
    Dado que em "mobile_tab_battery.png" o resumo do gráfico exibe "Total 866\nkm" quebrado em duas linhas
    Então recomenda-se texto mais compacto ou espaço não separável ("866\u00A0km")
    E as cores em "BatteryAutonomyTabController.kt" e "CamerasTabController.kt" usam hexadecimais hardcoded ("#A9ABB2", "#E1E2E9", "#38BDF8") em vez de "ObsidianTokens" (ver @AUD-037)
