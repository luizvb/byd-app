# language: pt
# ==============================================================================
# Tela / Módulo: Cockpit Oceano Translúcido — Estacionado (P / R / N)
# Arquivos Kotlin: LauncherActivity.kt, HmiShellController.kt, HmiNavigator.kt,
#                  VehicleQuickDialogs.kt, ActionPopover.kt, AppToast.kt
# Arquivos XML:    activity_launcher.xml (oceanSpatialCockpitContainer / oceanParkedOverlay),
#                  view_ocean_nav_pill.xml, view_ocean_floating_dock.xml
# Resoluções:      1280×720dp (DiLink 3.0 @ 240dpi) | 1920×1080 @ 213dpi (emulator-5554)
# Tema:            Oceano Translúcido (OCEAN_SPATIAL — padrão)
# Necessidade de Scroll:
#   - Scroll vertical necessário?: NÃO (tela cheia espacial sem ScrollView)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO no layout nativo; SIM com overlays flutuantes
#     padrão (BYD Quick x=32,y=180 e Mini Telemetria x=32,y=260 cobrem cardOceanAutonomy)
#     — ver AUD-002 e AUD-003.
#   - Itens abaixo da dobra?: Nenhum (tudo visível no viewport 1280×720dp).
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Cockpit Oceano Translúcido em modo Estacionado (P / R / N)
  Como motorista do BYD Song Plus DM-i 2024 no DiLink 3.0
  Quero visualizar alcance, propulsão DM-i e atalhos rápidos sobre o palco 3D Oceano
  Para controlar funções essenciais sem rolar a tela

  Contexto:
    Dado que o aplicativo Song Plus Companion está aberto no LauncherActivity
    E o tema ativo em AppPrefs é "OCEAN_SPATIAL" (Oceano Translúcido)
    E a marcha atual é "P" (estacionado) sem override manual de Modo Estrada

  Cenário: Renderização inicial com card de autonomia expandido por padrão
    Quando a tela é renderizada em 1280×720dp
    Então o fundo exibe a imagem "byd_song_plus_ocean.jpg" em tela cheia (centerCrop)
    E a cápsula superior esquerda "cardOceanAutonomy" exibe "ALCANCE TOTAL", "TPMS 2,47 bar", botão expandir, autonomia total em km, consumo "km/L", barra EV/Tanque, "Consumo Elétrico", "Blade (18,3 kWh)", "Save de Bateria (Meta SoC)" e "Assistência de Faixa & Direção"
    E a pílula central "oceanNavPill" exibe as 5 abas ("Cockpit", "Widgets", "Clima 22°C", "Mapa", "Config") com "Cockpit" destacada em ciano
    E a cápsula superior direita "cardOceanDrive" exibe "PROPULSÃO DM-i", "12V: 13,7V", modos "Eco/Normal/Sport/Neve", "EV/HEV" e "Padrão/Alto"
    E o dock flutuante inferior "oceanBottomDock" exibe "Vidros", "Teto", "Malas", "Travado", "Para onde? Waze", "Bass EQ" e "Split XX/YY"
    E nenhum container possui scrollbar vertical ou horizontal

  @resolvido @AUD-014
  Cenário: Alvos de toque abaixo do mínimo automotivo no card de autonomia expandido
    Dado que "oceanAutonomyDetails" está visível em 1920×1080 @ 213dpi
    Então "btnOceanAutonomyExpand" possui 35×35 px (~26dp), abaixo do mínimo recomendado de 44–48dp
    E os botões "btnOceanSocOff/30/50/70" possuem 37 px (~28dp) de altura
    E os botões "btnOceanSteerComfort/Sport" possuem 40 px (~30dp) de altura

  @resolvido @AUD-015
  Cenário: Ausência de acesso a Voz (Mic) e Perfil de Motorista (P1) no Oceano Estacionado
    Quando o motorista observa as 3 cápsulas superiores em modo Estacionado
    Então não existe botão de microfone (comando de voz / Gemini Live) nem seletor de perfil (P1/P2)
    E esses controles só aparecem em Widgets, Clima, Mapa, Config ou Modo Estrada (D)

  @resolvido @AUD-016
  Cenário: Rótulo enganoso no pill TPMS que alterna para Modo Estrada (D)
    Dado que "btnOceanParkedGearStatus" exibe o texto "TPMS 2,47 bar"
    Quando o motorista toca em "TPMS 2,47 bar"
    Então o app alterna para o preview do "Modo Estrada (D)" em vez de alternar a unidade "bar ⇄ PSI"
    E o toast confirma "Oceano · Modo Estrada (D)"

  Cenário: Expandir e recolher detalhes do card de autonomia
    Quando o motorista toca em "btnOceanAutonomyExpand"
    Então "oceanAutonomyDetails" é ocultado e a seta rotaciona para 0°
    E a área do palco do carro ("oceanCarStageTapArea") fica mais ampla
    Quando o motorista toca novamente em "btnOceanAutonomyExpand"
    Então "oceanAutonomyDetails" volta a ficar visível e a seta rotaciona para 180°

  Cenário: Alternar unidade de consumo (km/L ⇄ L/100km)
    Dado que o consumo exibe "19,2 km/L"
    Quando o motorista toca em "tvOceanConsumption"
    Então a preferência "prefs.showKmPerLiter" é invertida
    E o texto muda para "5,2 L/100" (ou valor equivalente em L/100km)
    E um toast exibe "Consumo em L/100km"

  Cenário: Navegar do card de autonomia para a tela unificada Mapa & Autonomia
    Quando o motorista toca na área do card "cardOceanAutonomy"
    Então "HmiNavigator.navigate(MAP, autonomy = true)" abre RouteMapActivity diretamente na aba "Autonomia"
    E a transição usa fade padronizado de 160ms sem flash branco

  Esquema do Cenário: Selecionar Meta SoC (Save de Bateria) no card expandido
    Quando o motorista toca no botão "<botao>"
    Então a ação "<acao>" é despachada ao VehicleController
    E o botão "<botao>" fica destacado em ciano ("bg_ocean_btn_cyan_sm")

    Exemplos:
      | botao           | acao          |
      | btnOceanSocOff  | SOC_TARGET_OFF |
      | btnOceanSoc30   | SOC_TARGET_30 |
      | btnOceanSoc50   | SOC_TARGET_50 |
      | btnOceanSoc70   | SOC_TARGET_70 |

  @resolvido @AUD-017
  Cenário: Alternar Assistência de Faixa (LKA) — paridade reduzida frente ao Obsidian
    Quando o motorista toca em "btnOceanLkaToggle" com LKA em "Off"
    Então o app alterna diretamente para "LANE_ASSIST_KEEP" (exibindo "Ativo")
    E não permite escolher o modo intermediário "Avisos" nem a sensação "Normal / Sport" como no Obsidian

  Cenário: Alternar sensação da direção (Conforto / Sport)
    Quando o motorista toca em "btnOceanSteerSport"
    Então "STEERING_SPORT" é despachado e "btnOceanSteerSport" fica destacado em ciano
    Quando o motorista toca em "btnOceanSteerComfort"
    Então "STEERING_COMFORT" é despachado e "btnOceanSteerComfort" fica destacado em ciano

  Cenário: Sincronizar telemetria manualmente ao tocar em 12V ou no palco do carro
    Quando o motorista toca em "tvOceanBattery12v" ou em "oceanCarStageTapArea"
    Então "triggerLiveTelemetrySync()" é disparado se o serviço estiver conectado e sem sync em andamento
    E ao finalizar um toast exibe "Live: SoC ... · EV ... · Comb ... · Marcha"

  Esquema do Cenário: Selecionar modos de condução, energia e regeneração
    Quando o motorista toca em "<controle>"
    Então "<acao>" é executado e o estado visual do botão muda imediatamente para ativo

    Exemplos:
      | controle          | acao               |
      | btnOceanEco       | DRIVE_MODE_ECO     |
      | btnOceanNormal    | DRIVE_MODE_NORMAL  |
      | btnOceanSport     | DRIVE_MODE_SPORT   |
      | btnOceanSnow      | DRIVE_MODE_SNOW    |
      | btnOceanEv        | EV_MODE            |
      | btnOceanHev       | HEV_MODE           |
      | btnOceanRegenStd  | REGEN_STANDARD     |
      | btnOceanRegenHigh | REGEN_HIGH         |

  @resolvido @AUD-018
  Cenário: Inconsistência de rótulo de regeneração entre Estacionado e Modo Estrada
    Quando o motorista compara o botão de regeneração alta no Estacionado ("Alto") com o Modo Estrada ("Regen Alta")
    Então os rótulos divergem entre os dois sub-layouts do mesmo tema

  Cenário: Navegação superior e clique longo para trocar tema do Cockpit
    Quando o motorista faz clique longo em "btnOceanNavCockpit"
    Então o popover "VehicleQuickDialogs.showCockpitThemeDialog" abre ancorado no botão "Cockpit"
    E permite alternar entre "Oceano Translúcido" e "Obsidian Detalhado" ou alternar preview do Modo Estrada
    Quando o motorista toca em "Widgets", "Clima 22°C", "Mapa" ou "Config"
    Então a seção ou Activity correspondente é aberta com fade de 160ms

  Cenário: Ações do dock flutuante inferior (7 atalhos)
    Quando o motorista toca em "btnOceanWindows"
    Então o popover de Vidros abre ancorado acima do botão com "Abrir", "Fresta", "Fechar" e controles FL/FR/RL/RR
    Quando o motorista toca em "btnOceanSunroof"
    Então o popover de Teto Solar abre ancorado acima do botão
    Quando o motorista toca em "btnOceanTrunk"
    Então "TRUNK_TOGGLE" é executado e o rótulo alterna entre "Malas" e "Aberto"
    Quando o motorista toca em "btnOceanLocks"
    Então alterna entre "DOORS_UNLOCK" ("Aberto") e "DOORS_LOCK" ("Travado" em menta)
    Quando o motorista toca em "btnOceanWaze"
    Então abre o Waze (ou exibe toast caso não instalado)
    Quando o motorista faz clique longo em "btnOceanWaze"
    Então abre o diálogo "Split Composer"
    Quando o motorista toca em "btnOceanEq"
    Então alterna "prefs.eqEnabled" e exibe toast "Bass Booster & EQ ATIVO/DESATIVADO"
    Quando o motorista toca em "btnOceanSplit"
    Então abre o diálogo "Split Composer"
    Quando o motorista faz clique longo em "btnOceanSplit"
    Então abre o diálogo de presets de Tela Dividida ("showSplitPresetsDialog")

  @resolvido @AUD-002
  Cenário: Sobreposição de overlays flutuantes padrão sobre o card de autonomia
    Dado que os overlays "BYD Quick" e "Mini Telemetria" estão ativos na posição inicial (x=32, y=180/260)
    Quando o motorista abre o Cockpit Oceano Estacionado
    Então os overlays cobrem parcialmente "barOceanEvProgress", "tvOceanRangeEv" e "Consumo Elétrico"
