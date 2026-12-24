# language: pt
# ==============================================================================
# Tela / Módulo: Configurações — Aba 3: Conectividade, IA (Gemini Live/MCP) e Câmeras
# Arquivos Kotlin: MainActivity.kt (setupConnectedAndExtrasControls,
#                  setupGeminiLiveAndMcpControls, setupTripsAndCameraControls),
#                  DashcamSentryManager.kt, AvmCameraBackend.kt, CarCloudSyncManager.kt
# Arquivos XML:    activity_main.xml (tabPanelAdvanced)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (09_live_cfg_conn.png,
#                  09c_live_cfg_conn_bottom.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (4 cards densos: Acesso Remoto,
#     Gemini Live & MCP, Viagens/Recargas e Câmeras & Modo Sentinela)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO no estado totalmente rolado
#     (09c_live_cfg_conn_bottom.png tem boa folga acima do dock).
#   - Itens abaixo da dobra?: SIM — parte do card Gemini Live/MCP,
#     "Viagens, recargas e bateria" e "Câmeras e Modo Sentinela".
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Conectividade Remota, Assistente Gemini Live / MCP, Viagens e Câmeras AVM
  Como proprietário que deseja acompanhar o carro pelo celular, usar IA e gravar dashcam/sentinela
  Quero gerenciar Web/Cloud/MQTT/Telegram/Bluetooth, IA/MCP, rotas/viagens e câmeras 360°
  Para manter o ecossistema integrado e seguro

  Contexto:
    Dado que o motorista abriu "MainActivity" na aba "Conectividade & Parear"

  Cenário: Card "Acesso Remoto & App Mobile"
    Quando a tela carrega
    Então exibe tiles de status ("Painel Web Local (:8787)" e "Home Assistant (MQTT)")
    E exibe switches para Web Local, Telemetria celular, MQTT, Telegram e Bluetooth
    E exibe botões "Copiar Link de Pareamento", "Credenciais" e "Sincronizar agora"
    E exibe barra de URL/status ("Web: http://10.0.2.15:8787 · Nuvem: Inativo")

  Cenário: Card "Assistente Gemini Live & Servidor MCP"
    Quando o motorista rola para baixo
    Então encontra switches: "Ativar Gemini Live no botão de voz", "Fallback automático offline sem rede", "Confirmar em 2 passos ações sensíveis", "Expor endpoint HTTP POST /mcp"
    E botões: "Configurar Live", "Copiar /mcp" e "Testar MCP"
    E linha de auditoria "Auditoria MCP: nenhuma chamada registrada ainda."

  Cenário: Card "Viagens, recargas e bateria"
    Quando o motorista visualiza o card inferior esquerdo
    Então vê resumo de viagens, switches ("Registrar viagem automaticamente D → P", "Mostrar resumo em P", "Gravar rota GPS") e botões "Mapa", "Histórico", "+ Viagem" e "+ Recarga"

  Cenário: Card "Câmeras e Modo Sentinela" (AVM 360° BYD)
    Quando o motorista visualiza o card inferior direito
    Então vê switches "Gravação contínua (Dashcam local)" e "Sentinela (desliga se bateria ≤ 20%)"
    E botões "Câmeras" (escolher grade 2×2 ou câmera individual), "Ao vivo", "Salvar evento" e "Clipes"

  @resolvido @AUD-013
  Cenário: Armazenamento da Dashcam/Sentinela acumulou 666 clipes (2.074,9 MB) sem ação rápida de limpeza
    Dado que a barra de status em "09c_live_cfg_conn_bottom.png" exibe "666 clipe(s) (2074.9 MB)"
    Então não há indicador visual de limite de espaço/uso (%) nem alerta de quota diretamente no card
    (e o número usa ponto decimal "2074.9 MB" em vez de vírgula PT-BR "2.074,9 MB"!)

  @resolvido @AUD-032
  Cenário: Nomenclatura de modelo Gemini Live e formatação decimal no status
    Quando "tvGeminiLiveMcpStatus" exibe "models/gemini-live-1 · Voz Aoede · 90s silêncio"
    Então o identificador técnico "models/..." aparece cru para o usuário final
    E "2074.9 MB" usa separador decimal em inglês em vez de PT-BR
