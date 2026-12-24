# language: pt
# ==============================================================================
# Tela / Módulo: Configurações — Aba 1: Tela Dividida (Split) & Condução
# Arquivos Kotlin: MainActivity.kt (setupSplitControls, setupAutomationControls,
#                  refreshSplitModeStatus), SplitDialogs.kt, FreeformSplitManager.kt
# Arquivos XML:    activity_main.xml (tabPanelDriving)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (07_live_cfg_split.png,
#                  07b_live_cfg_split_bottom.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (configScrollView contém 3 artigos:
#     Motor de Split, Alça/Boot e Preferências de Condução DM-i)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO no estado final rolado (folga limpa
#     acima do dock Oceano em 07b_live_cfg_split_bottom.png); verificar paddingBottom
#     no viewport 1280×720dp.
#   - Itens abaixo da dobra?: SIM — card "Preferências de Condução DM-i" completo.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Configurações de Tela Dividida (Split) e Preferências de Condução DM-i
  Como usuário avançado do DiLink 3.0
  Quero configurar o motor de Tela Dividida, proporção, apps, alça ao vivo e automações de condução
  Para abrir apps lado a lado e padronizar o comportamento do carro na partida

  Contexto:
    Dado que o motorista abriu "MainActivity" (Configurações) na aba "Tela Dividida (Split)"

  Cenário: Renderização inicial e status de pré-requisitos do Split
    Quando a aba carrega
    Então exibe o badge do motor ativo ("SPLIT NATIVO", "SOBREPOR APPS" ou "ADB MODE 5")
    E exibe o trilho segmentado com 3 modos ("Split Nativo (BYD)", "Sobrepor Apps", "Freeform (ADB Mode 5)")
    E exibe os botões "Testar Split agora", "Escolher Apps", "Dimensões (px)" e "Permissão Sobrepor"
    E exibe nomes amigáveis dos apps configurados (ex.: "Waze + YouTube Morphe (83/17%)") e status de Acessibilidade/ADB
    E no rail esquerdo exibe "SISTEMA DILINK 3.0 · ADB: OK/aguardando · FW: 13.1.32.2608"

  @resolvido @AUD-029
  Cenário: Estado inicial do painel em Robolectric mostra package names crus antes do serviço conectar
    Quando o status é renderizado sem resolver rótulos ou em fallback XML ("settings_v2_driving_split.png")
    Então o texto exibe "com.waze + com.google.android.youtube" em vez de "Waze + YouTube"

  Cenário: Trocar motor de Tela Dividida e testar Split agora
    Quando o motorista toca em "Split Nativo (BYD)", "Sobrepor Apps" ou "Freeform (ADB Mode 5)"
    Então "prefs.splitMode" é salvo, o badge atualiza e um toast confirma o modo
    Quando toca em "Testar Split agora"
    Então executa "svc.splitManager.launchCustomSplit()" e exibe o resultado em "tvSplitLog" e toast

  Cenário: Escolher apps, dimensões livres e conceder permissão de sobreposição
    Quando toca em "Escolher Apps"
    Então abre "SplitDialogs.showSplitComposerDialog"
    Quando toca em "Dimensões (px)"
    Então abre "SplitDialogs.showCustomDimensionsDialog"
    Quando toca em "Permissão Sobrepor"
    Então se já ativa exibe toast; senão tenta conceder via ADB ("appops set ... SYSTEM_ALERT_WINDOW allow") ou abre tela do Android

  Cenário: Switches de alça arrastável e abertura automática no boot
    Quando alterna "Alça arrastável ao vivo" ("switchSplitResizeHandle")
    Então atualiza "prefs.splitResizeHandleEnabled" e chama "companionService?.syncSplitResizeOverlay()"
    Quando alterna "Abrir Split ao ligar o carro" ("switchSplitAutoBoot")
    Então salva "prefs.autoLaunchSplitOnBoot"

  Cenário: Scroll até o card "Preferências de Condução DM-i"
    Quando o motorista rola "configScrollView" para baixo
    Então visualiza completamente os switches ("Ativar modo Eco", "Somente quando estiver em P (Park)", "Freio regenerativo alto (High)", "Aplicar automaticamente ao ligar o carro")
    E os grupos "1 · SISTEMA DE FAIXA & ASSISTÊNCIA", "2 · SISTEMA DE FREIO" e "3 · SISTEMA DE MODO"
    E o botão "Aplicar agora"

  @resolvido @AUD-011
  Cenário: Linha de Assistência de Faixa mistura Modo e Sensação sem separação visual
    Dado que o motorista visualiza "1 · SISTEMA DE FAIXA & ASSISTÊNCIA" em "07b_live_cfg_split_bottom.png"
    Quando "Desligado" (modo) e "Sport" (sensação) estão ambos selecionados
    Então 5 pílulas iguais ("Desligado", "Avisos", "Manutenção", "Normal", "Sport") aparecem na mesma linha sem divisor nem rótulo de subgrupo
    E dois botões ciano ficam acesos simultaneamente, induzindo erro de leitura

  @resolvido @AUD-012
  Cenário: Modo "Neve" ausente em "3 · SISTEMA DE MODO" nas Configurações
    Quando o motorista observa os botões de modo de condução em "tabPanelDriving"
    Então apenas "Eco", "Normal" e "Sport" existem — faltando o modo "Neve" (suportado em hardware e presente no Cockpit/Autonomia/Mobile)
