# language: pt
# ==============================================================================
# Tela / Módulo: Widgets & Contextos + Dock Editável (Oceano & Obsidian)
# Arquivos Kotlin: LauncherActivity.kt (widgetsBoardContainer, setupWidgetGrid,
#                  rebuildDock, showAddWidgetDialog, showEditDockDialog),
#                  LauncherWidgetAdapter.kt, WidgetModels.kt, DockRepository.kt
# Arquivos XML:    activity_launcher.xml (widgetsBoardContainer),
#                  item_launcher_widget.xml
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (03_live_ocean_widgets.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (RecyclerView 3 colunas com 7+ widgets)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: NÃO quando totalmente rolado (folga limpa
#     acima do widgetsDockFooter em 03b_live_ocean_widgets_scroll.png)
#   - Itens abaixo da dobra?: SIM — no contexto "Carregando", "Voz & Sistema" e
#     "Bass Booster & EQ" ficam parcialmente abaixo da dobra até rolar.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Grade customizável de Widgets (13 categorias) e Dock editável
  Como proprietário do Song Plus DM-i 2024
  Quero organizar widgets por contexto (Estacionado, Dirigindo, Carregando) e personalizar o dock
  Para montar painéis rápidos adequados a cada situação

  Contexto:
    Dado que o LauncherActivity está na seção "HomeSection.WIDGETS"

  Cenário: Renderização da barra de contextos e grade em 3 colunas (Oceano e Obsidian)
    Quando a seção Widgets é exibida
    Então no tema Oceano a barra superior "oceanWidgetsTopBar" fica visível com pílula de telemetria, navegação, 12V, Perfil e Voz
    E no tema Obsidian a barra superior "obsidianTopBar" exibe "Widgets & Contextos · GRADE CUSTOMIZÁVEL · 13 CATEGORIAS"
    E a barra de contexto exibe "Estacionado", "Dirigindo" e "Carregando"
    E as ações à direita exibem "+ Adicionar Widget", "Editar Dock", "Redefinir" e "Editar" (alterna para "Concluir")
    E o RecyclerView exibe cards com span 1× ou 2× em GridLayoutManager(3)

  @resolvido @AUD-005
  Cenário: Texto redundante "Bancos: Bancos" no widget Clima & Conforto
    Dado que o widget "CLIMATE_COMFORT" está visível e nenhum banco dianteiro está ativo
    Quando "bindClimateComfort" renderiza "Bancos: ${s.seatShortLabel()}"
    Então a interface exibe literalmente "Bancos: Bancos" (porque seatShortLabel() retorna "Bancos" quando desligado)

  @resolvido @AUD-023
  Cenário: Estado visual fraco do botão "Editar" em repouso no tema Oceano
    Quando o modo edição está desativado no tema Oceano
    Então "btnToggleEditMode" usa texto cinza sobre botão ghost discreto, dificultando leitura ao volante

  Cenário: Alternar entre contextos Estacionado, Dirigindo e Carregando
    Quando o motorista toca em "tabParked", "tabDriving" ou "tabCharging"
    Então "widgetRepo.load(ctx)" carrega o conjunto específico de widgets do contexto
    E atualiza o estado local (P / D 18.4 kW / Carga AC 6.6 kW)
    E persiste "prefs.activeLayoutContext"

  Cenário: Scroll vertical da grade de widgets
    Dado que o contexto "Carregando" está ativo com 7 widgets (2× Telemetria, 1× Sentinela, 1× Conectado, 2× Clima, 1× Voz, 1× Bass)
    Quando o motorista rola "rvWidgets" para baixo
    Então os widgets "Voz & Sistema" e "Bass Booster & EQ" ficam totalmente visíveis acima de "widgetsDockFooter" sem corte

  Cenário: Modo de edição (arrastar, redimensionar 1×/2×, renomear e remover)
    Quando o motorista toca em "Editar"
    Então "adapter.editMode" torna-se verdadeiro e o botão muda para "Concluir" em destaque
    E cada card exibe alça "≡", borda destacada e barra inferior ("1× Coluna"/"2× Colunas", "Renomear", "✕")
    Quando o motorista arrasta um card pela alça "≡"
    Então "ItemTouchHelper" reordena os itens e salva no "widgetRepo" ao soltar
    Quando o motorista toca em "1× Coluna" / "2× Colunas"
    Então o span alterna entre 1 e 2 e o layout é salvo
    Quando o motorista toca em "Renomear"
    Então abre diálogo para editar o título do widget e atualiza apenas a posição alterada
    Quando o motorista toca em "✕"
    Então o widget é removido e o layout salvo

  Cenário: Adicionar widget entre as 13 categorias suportadas
    Quando o motorista toca em "+ Adicionar Widget"
    Então abre lista ObsidianDialogs com exatamente 13 categorias (Economia, Modos, Faixa, Sensores, Alertas SLW/TSR, Split, Bass EQ, Clima, Telemetria/SOH, Dashcam/Sentinela, Conectado, CarPlay/AA, Voz/Backup/OTA)
    E nenhum recurso removido (memória de banco, ionizador, A/C Eco, DMS, CPD, DC) existe na lista

  Cenário: Redefinir widgets do contexto atual
    Quando o motorista toca em "Redefinir"
    Então abre diálogo de confirmação destrutivo "Redefinir layout?"
    Quando confirma "Redefinir"
    Então os widgets padrão do contexto são restaurados

  Cenário: Editar atalhos do Dock inferior
    Quando o motorista toca em "Editar Dock"
    Então abre diálogo "Editar Barra Inferior (Dock)" com opção "Restaurar Padrão"
    Quando toca em um atalho e salva um novo rótulo
    Então o dock inferior é reconstruído com o novo nome

  @resolvido @AUD-024
  Cenário: Otimização de performance — notifyDataSetChanged() excessivo em LauncherActivity
    Quando o usuário troca de tema, perfil ou retorna ao onResume
    Então "adapter.notifyDataSetChanged()" reconstrói todos os ViewHolders e Views dinâmicos do widgetBody
    (podendo ser otimizado com atualização seletiva apenas quando tema/dados realmente mudaram)

  @resolvido @AUD-025
  Cenário: Rótulo "Sentinela" exibe contagem enorme de clipes sem alerta de espaço
    Dado que o widget "SENTRY_DASHCAM" exibe "662 clipes gravados localmente"
    Então o card não informa o espaço em disco consumido (> 2 GB) nem botão rápido para abrir/limpar clipes
