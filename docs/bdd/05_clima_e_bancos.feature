# language: pt
# ==============================================================================
# Tela / Módulo: Clima & Bancos (Oceano, Obsidian e Modal ClimateAndSeatsDialog)
# Arquivos Kotlin: ClimateAndSeatsDialog.kt (SharedClimateSeatsEngine,
#                  ClimateAndSeatsController, OceanClimateAndSeatsController),
#                  LauncherActivity.kt (dispatchLauncherClimateCommand, applyOfflineClimatePreview)
# Arquivos XML:    layout_ocean_climate_seats.xml, dialog_climate_seats.xml
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (04_live_ocean_climate.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: NÃO (todos os controles cabem na tela)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO
#   - Itens abaixo da dobra?: Nenhum.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Controle Dual Zone de Clima (A/C) e Bancos Dianteiros
  Como motorista ou passageiro do Song Plus DM-i 2024
  Quero ajustar temperaturas (17–33°C / LO–HI), ventilador (0–7), SYNC/DUAL, circulação,
  desembaçadores, filtro PM2.5 e ventilação/aquecimento apenas dos bancos dianteiros
  Para manter conforto térmico em cabine sem recursos inexistentes

  Contexto:
    Dado que o motorista abriu a seção "Clima & Bancos" a partir da navegação superior ou tile do Cockpit
    E nenhum recurso proibido (direção de fluxo, ionizador, A/C Eco, bancos traseiros, memória M1/M2) é exibido

  Cenário: Renderização completa no tema Oceano Translúcido
    Quando a tela renderiza em 1280×720dp
    Então exibe barra superior Oceano, 4 pílulas de topo ("A/C Ligado/Desligado", "Modo AUTO", "Max Cool", "Hot Day Start")
    E exibe Zona Motorista (LO/20°/22°/24°/HI, -/+ e Banco Motorista Vent. Off/V1/V2 + Aquec. Off/A1/A2)
    E exibe bloco central ("SYNC Ativo / DUAL Ativo" + "Desligar bancos")
    E exibe Zona Passageiro espelhada
    E exibe barra "VENTILADOR (0–7)" e card "CIRCULAÇÃO & DESEMBAÇADORES" ("Recirc. Interna", "Desemb. Diant.", "Desemb. Tras.", "PM2.5: Purificar")
    E exibe o dock flutuante inferior Oceano

  @resolvido @AUD-006
  Cenário: Botão "PM2.5: Purificar" não possui aparência de botão clicável
    Dado que "btnOcAirPurifier" (e "btnAirPurifier" no Obsidian) está no canto superior direito do card de Circulação
    Quando o motorista olha para a tela em movimento
    Então o texto "PM2.5: Purificar" parece apenas um rótulo estático sem borda, ícone ou pílula de toque

  @resolvido @AUD-026
  Cenário: Espaço vertical ocioso entre a barra superior e as pílulas de clima no tema Oceano
    Quando a tela "04_live_ocean_climate.png" é observada
    Então há cerca de 130px de espaço vazio entre "oceanClimateTopBar" (y=115) e "btnOcAcPower" (y=245)

  @resolvido @AUD-007
  Cenário: Inconsistência no footer do tema Obsidian na tela de Clima
    Dado que o tema ativo é "OBSIDIAN_DETAILED" e a seção ativa é "CLIMATE"
    Quando "LauncherActivity.setActiveSection" renderiza o footer
    Então oculta os botões "btnOverlays" e "btnQuickBassToggle", diferindo do Cockpit Obsidian

  Cenário: Ajuste de temperatura com debounce e limites 17–33°C (LO/HI)
    Quando o motorista toca em "−" repetidamente na Zona Motorista
    Então a temperatura reduz até 17°C exibindo "LO" e nunca abaixo de 17°C
    Quando toca em "+" repetidamente
    Então sobe até 33°C exibindo "HI" e nunca acima de 33°C
    E os toques rápidos são agrupados por debounce de 160ms antes de enviar ao CANFD/autoservice

  Cenário: Ajuste da Zona Passageiro ativa modo DUAL automaticamente
    Dado que "SYNC Ativo" está ligado (acDualZone = false)
    Quando o motorista toca em "+" ou em um preset (ex.: "24°") na Zona Passageiro
    Então "acDualZone" muda para verdadeiro ("DUAL Ativo")
    E o badge da zona passageiro muda de "SYNC" para "DUAL"
    Quando o motorista toca em "SYNC Ativo / DUAL Ativo"
    Então sincroniza a temperatura do passageiro com a do motorista

  Cenário: Exclusividade mútua entre Ventilação e Aquecimento nos bancos dianteiros
    Dado que o Banco Motorista está em Ventilação "V2"
    Quando o motorista toca em Aquecimento "A1"
    Então a Ventilação do Motorista volta automaticamente para "Off"
    E o badge do banco exibe "Aquec. A1"
    Quando o motorista toca em "Desligar bancos"
    Então ventilação e aquecimento de Motorista e Passageiro retornam para "Off"

  Cenário: Controle de velocidade do ventilador (0–7) com descritor dinâmico
    Esquema do Cenário: Selecionar nível do ventilador
      Quando o motorista toca no nível "<nivel>"
      Então "SetFanLevel(<nivel>)" é enviado
      E o rótulo exibe "Nível <nivel> · <descritor>"
      E nível 0 desliga o A/C mantendo o indicador coerente

      Exemplos:
        | nivel | descritor |
        | 0     | Desligado |
        | 2     | Suave     |
        | 3     | Conforto  |
        | 4     | Moderado  |
        | 6     | Forte     |
        | 7     | Máximo    |

  Cenário: Modos rápidos (A/C Ligado, AUTO, Max Cool, Hot Day Start, Recirc. e Desembaçadores)
    Quando o motorista toca em "Max Cool"
    Então A/C liga em 17°C ("LO")
    Quando o motorista toca em "Recirc. Interna"
    Então alterna para "Ar Externo" ("AcCycleMode.EXTERNAL")
    Quando o motorista toca em "Desemb. Diant." ou "Desemb. Tras."
    Então alterna o estado e destaca o botão em ciano (Oceano) ou âmbar (Obsidian)
    Quando o motorista toca em "Hot Day Start"
    Então executa a rotina de resfriamento rápido (A/C max + fresta)

  Cenário: Preview offline sem serviço conectado
    Dado que "companionService" é nulo (ex.: testes Robolectric)
    Quando o motorista ajusta temperatura, ventilador ou bancos
    Então "applyOfflineClimatePreview" atualiza o estado local imediatamente
