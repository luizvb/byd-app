# language: pt
# ==============================================================================
# Tela / Módulo: Configurações — Aba 5: Cockpit, Home & Geral
# Arquivos Kotlin: MainActivity.kt (setupThemeControls, refreshThemeSelectionUi,
#                  setupAdbAndHomeControls, setupProfileAndOverlayControls,
#                  setupClimateControls), NavBarConfigDialog.kt
# Arquivos XML:    activity_main.xml (tabPanelGeneral)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (settings_v2_panel.png,
#                  settings_obsidian_panel.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (cards: Tema do Cockpit, Home Song Plus &
#     Botões Inferiores, Perfil e atalhos na tela, Conforto/clima e Wi-Fi)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: Verificar paddingBottom final abaixo de
#     "btnRunHotDay" / "btnWifiOnNow" em 1280×720dp!
#   - Itens abaixo da dobra?: SIM — os dois cards inferiores ("Perfil e atalhos
#     na tela" e "Conforto, clima e Wi-Fi") ficam quase totalmente abaixo da dobra.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Tema do Cockpit, Home Song Plus, Barra Inferior Customizada e Preferências Gerais
  Como proprietário personalizando a aparência e o comportamento do DiLink 3.0
  Quero alternar entre Oceano Translúcido e Obsidian Detalhado, configurar a barra inferior,
  perfis de motorista, overlays e rotinas de conforto/Wi-Fi
  Para deixar a multimídia exatamente como prefiro

  Contexto:
    Dado que o motorista abriu "MainActivity" na aba "Cockpit & Geral"

  Cenário: Alternância ao vivo entre Oceano Translúcido e Obsidian Detalhado
    Quando o motorista toca em "cardThemeObsidian"
    Então "prefs.cockpitTheme" muda para "OBSIDIAN_DETAILED"
    E toda a tela de Configurações é retematizada instantaneamente (header, rail, cards, switches e footer)
    Quando toca em "cardThemeOcean"
    Então retorna instantaneamente ao tema "OCEAN_SPATIAL" (padrão)

  Cenário: Card "Home Song Plus & Botões Inferiores do Android"
    Quando o motorista observa o status
    Então exibe o launcher atual do Android, status da Acessibilidade e status da Barra Inferior
    Quando toca em "Ativar Home Song Plus"
    Então ativa redirecionamento seguro via Acessibilidade (sem adicionar category.HOME ao Manifest!)
    Quando toca em "Restaurar Home BYD"
    Então pausa interceptação e abre seletor/Home original da BYD
    Quando toca em "Personalizar Botões"
    Então abre "NavBarConfigDialog"
    Quando toca em "Restaurar Barra Android"
    Então reverte immersive/overscan e desativa a barra customizada

  Cenário: Card "Perfil e atalhos na tela" e "Conforto, clima e Wi-Fi"
    Quando o motorista rola até o final de "tabPanelGeneral"
    Então visualiza botões "Trocar perfil" ("btnSwitchProfile"), "Gerenciar overlays" ("btnManageOverlays") e switch "Trocar contexto automaticamente"
    E visualiza switches "Hot Day Start", "Ajuste automático bancos", "Manter Wi-Fi ligado" e botões "Testar Hot Day" e "Ativar Wi-Fi agora"

  @resolvido @AUD-034
  Cenário: "switchHideSystemNavBar" exibe ON mesmo com "switchCustomNavBar" desligado
    Dado que em "settings_v2_panel.png" e "settings_obsidian_panel.png" a barra inferior está desativada
    Então o switch "Ocultar barra original do Android via ADB" permanece visualmente ligado em verde/menta, podendo confundir o usuário sobre o estado real
