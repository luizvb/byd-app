# language: pt
# ==============================================================================
# Tela / Módulo: Painel Web Local (:8787) — WebDashboardServer.kt
# Arquivos Kotlin: WebDashboardServer.kt (buildMobileHtml + endpoints HTTP)
# Resoluções:      Navegador mobile/desktop responsivo (viewport width=device-width)
# Tema:            Obsidian Graphite inline CSS (#0B0E13 / #1D2025 / #4EDEA3 / #38BDF8)
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (5 cards empilhados em página web única).
#   - Scroll horizontal necessário?: NÃO (grid 2 colunas responsivo).
#   - Sobreposição com dock/footer?: NÃO.
#   - Itens abaixo da dobra?: SIM — Sistema de Faixa, Clima & Bancos e Log.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Painel Web Local (:8787) para controle pela rede local ou túnel
  Como proprietário acessando o carro pelo navegador sem instalar o app mobile
  Quero ver telemetria e enviar comandos seguros via HTTP com suporte a token opcional
  Para operar travas, vidros, teto, clima, condução e exportações

  Contexto:
    Dado que o servidor Web Local está ligado em "http://<IP>:8787"

  Cenário: Carregamento da página HTML e polling automático de telemetria
    Quando o navegador acessa "GET /" ou "GET /index.html"
    Então recebe página PT-BR dark Obsidian com 5 cards: Cabeçalho/Status, Ações Rápidas, Sistema de Faixa & Assistência, Clima & Bancos (Granular) e Log
    E executa polling "GET /api/status" a cada 4 segundos

  Cenário: Controle de ações rápidas e exportação de histórico
    Quando o usuário clica em "Travar Portas", "Destravar Portas", "Fresta Vidros", "Fechar Vidros", "Abrir/Fechar Teto Solar", "Porta-Malas", "A/C Máximo", "Modo Eco/Normal/Sport", "Regen Elevado", "Freio Normal/Sport"
    Então envia "POST /api/action?cmd=..." e exibe resposta em "#log"
    Quando clica em "Exportar CSV" ou "Exportar JSON"
    Então baixa via "/api/history/export?format=csv|json"

  @resolvido @AUD-041
  Cenário: Falta botão "Modo Neve", estado visual dos botões e tratamento de erro/token na Web UI
    Quando o painel HTML é usado com API Token configurado em "WebDashboardServer"
    Então "fetch('/api/status')" e "fetch('/api/action?...')" não enviam header "X-SongPlus-Token" nem "Authorization: Bearer", fazendo a página falhar com HTTP 401/Offline quando protegida por token
    E falta botão "Modo Neve", botão de "Câmera ao vivo" e destaque visual dos botões ativos no HTML
