# language: pt
# ==============================================================================
# Tela / Módulo: Configurações — Aba 4: Diagnóstico, ADB Local & OTA
# Arquivos Kotlin: MainActivity.kt (setupDiagnosticsControls, setupAdbAndHomeControls,
#                  renderAdbState, showEditCommandsDialog), OtaUpdateDialog.kt, BackupManager.kt
# Arquivos XML:    activity_main.xml (tabPanelDiag)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (settings_ocean_diag.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM/NÃO (depende do tamanho da saída de diagnóstico)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO no estado padrão (2 cards compactos).
#   - Itens abaixo da dobra?: Nenhum no estado inicial; saída extensa de
#     diagnóstico cresce dentro do configScrollView.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Diagnóstico Técnico BYD, Conexão ADB Local e Atualizações OTA
  Como técnico ou proprietário depurando FIDs e atualizando o APK
  Quero rodar diagnóstico autoservice, fazer backup/restore JSON, detectar CarPlay/AA,
  conectar ADB local e verificar atualizações OTA no GitHub Releases
  Para manter a integração com o DiLink 3.0 saudável e atualizada

  Contexto:
    Dado que o motorista abriu "MainActivity" na aba "Diagnóstico & OTA"

  Cenário: Renderização dos dois cards principais
    Quando a aba carrega
    Então exibe o card "Diagnóstico Técnico & Atualizações" com versão atual ("DiLink 3.0 · Firmware 13.1.32.2608 · Song Plus Companion v3.2.0"), botões "Verificar OTA", "Rodar Diagnóstico", "Copiar saída", "Backup JSON", "Restaurar", "CarPlay / AA" e console monoespaçado
    E exibe o card "Conexão com o Carro (ADB Local)" com status, botões "Conectar agora", "Ativar Casa", "Calibrar Comandos" e switch "Abrir este painel ao tocar no botão Casa (Home)"

  Cenário: Rodar e copiar diagnóstico autoservice
    Quando toca em "Rodar Diagnóstico"
    Então executa auditoria de FIDs/comandos e exibe relatório no console monoespaçado
    Quando toca em "Copiar saída"
    Então copia o relatório para a área de transferência e exibe toast

  Cenário: Backup e Restauração JSON
    Quando toca em "Backup JSON"
    Então salva arquivo JSON local com todas as preferências e layouts
    Quando toca em "Restaurar"
    Então abre seletor de backup para restaurar configurações

  Cenário: Detectar receptores CarPlay / Android Auto e verificar OTA
    Quando toca em "CarPlay / AA"
    Então lista apps instalados (DiPlay, DiAuto, CarLink)
    Quando toca em "Verificar OTA"
    Então consulta GitHub Releases e abre "OtaUpdateDialog" se houver versão mais nova

  Cenário: Conexão ADB Local e Calibrar Comandos
    Quando toca em "Conectar agora"
    Então tenta conectar em "prefs.adbHost:prefs.adbPort" (127.0.0.1:5555)
    Quando toca em "Ativar Casa"
    Então executa ativação do serviço de Acessibilidade/Home via ADB
    Quando toca em "Calibrar Comandos"
    Então abre diálogo "showEditCommandsDialog" para ajustar comandos shell customizados

  @resolvido @AUD-033
  Cenário: Switch "Abrir este painel ao tocar no botão Casa" aparece duplicado conceitualmente com a aba Cockpit & Geral
    Então o usuário encontra configurações de "Home / Casa" tanto na aba "Diagnóstico & OTA" ("btnEnableHomeAdb", "switchHomeInterceptor") quanto na aba "Cockpit & Geral" ("btnSetOfficialHome", "btnRestoreBydHome")
