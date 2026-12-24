# language: pt
# ==============================================================================
# Tela / Módulo: Diálogos, Popovers, Toasts e Overlays do Módulo :app
# Arquivos Kotlin: ActionPopover.kt, VehicleQuickDialogs.kt, ObsidianDialogs.kt,
#                  SplitDialogs.kt, TripDialogs.kt, NavBarConfigDialog.kt,
#                  GeminiLiveDialog.kt, OtaUpdateDialog.kt, AppToast.kt,
#                  CustomNavBarOverlay.kt, FloatingOverlayManager.kt,
#                  SplitResizeOverlay.kt, SplitAppOverlay.kt, SystemNavBarController.kt
# Arquivos XML:    dialog_gemini_live.xml
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - ActionPopover (Vidros/Teto/Perfil/Tema/Overlays): NÃO (compacto 296dp).
#   - SplitDialogs / TripDialogs / NavBarConfigDialog / ObsidianDialogs: SIM
#     (listas/formulários com altura variável em telas 720dp — garantir ScrollView
#     em todos para não cortar botões de confirmação no rodapé!).
#   - GeminiLiveDialog: SIM (transcript usa ScrollView com auto-scroll para o fim).
#   - Overlays: NÃO (janelas flutuantes compactas).
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Diálogos, Popovers ancorados, Toasts e Overlays flutuantes do :app
  Como motorista interagindo com ações rápidas e modais no DiLink 3.0
  Quero popovers coesos com o tema ativo, diálogos sem cortes e overlays que não atrapalhem a tela
  Para operar com rapidez e clareza em qualquer tela

  Cenário: Popovers ancorados (Vidros, Teto Solar, Perfil, Tema, Overlays)
    Quando o motorista toca em um botão com âncora ("Vidros", "Teto", "P1", "Overlays" ou clique longo em "Cockpit")
    Então "ActionPopover" abre acima (para dock inferior) ou abaixo (para barra superior) sem sair dos limites da tela
    E aplica fundo translúcido Oceano ou sólido Obsidian conforme o tema ativo
    E destaca o botão âncora enquanto aberto
    E fecha ao tocar fora ou pressionar novamente o mesmo botão

  Cenário: Split Composer e Dimensões Livres (px)
    Quando abre "SplitDialogs.showSplitComposerDialog"
    Então permite escolher App 1, App 2, orientação horizontal/vertical, proporção via SeekBar e presets
    Quando abre "SplitDialogs.showCustomDimensionsDialog"
    Então exibe preview visual ("SplitPreviewView"), checkbox de modo livre e campos X/Y/Largura/Altura em px para App 1 e App 2

  Cenário: Histórico de Consumo e Exportação (TripDialogs)
    Quando abre "TripDialogs.showConsumptionHistoryDialog"
    Então exibe totais, lista rolável de viagens/recargas com exclusão, exportação CSV/JSON e cópia para área de transferência
    Quando encerra viagem D → P com resumo habilitado
    Então "showTripSummaryDialog" exibe distância, duração, consumo, autonomia delta e economia vs. gasolina

  Cenário: Personalização da Barra Inferior (NavBarConfigDialog)
    Quando abre "NavBarConfigDialog"
    Então permite aplicar predefinições ("Completa BYD", "3 Botões", "Minimalista"), reordenar (↑/↓), remover (✕), adicionar botão, ajustar altura (48/56/64dp), legendas e modo de ocultar barra Android

  Cenário: Gemini Live Dialog (voz contínua) e OTA Update Dialog
    Quando abre "GeminiLiveDialog"
    Então mostra indicador de estado colorido, nível do microfone, transcrição com auto-scroll, botões "Interromper", "Voz offline" e "Fechar"
    Quando abre "OtaUpdateDialog"
    Então exibe notas da versão, barra de progresso, download limpo de APKs antigos e instalação segura

  @resolvido @AUD-002
  Cenário: Posição padrão dos overlays BYD Quick e Mini Telemetria colide com elementos essenciais
    Dado que "FloatingOverlayManager.showQuickButton" inicia em (x=32, y=180) e "showTelemetryMini" em (x=32, y=260)
    Quando o motorista navega pelo app com overlays ativos
    Então ambos cobrem o card de Autonomia (Oceano Estacionado), "A/C Ligado" (Clima), "Mapa & Rota" / "Consumo" (Mapa), título "Autonomia" e abas laterais de Configurações
    E além disso não persistem a posição arrastada pelo usuário entre sessões

  @resolvido @AUD-004
  Cenário: AppToast (Snackbar) em Gravity.BOTTOM sobrepõe o console inferior do Modo Estrada e o dock flutuante
    Quando qualquer toast é exibido enquanto o console do Modo Estrada está visível
    Então "bottomMargin = 20dp" coloca o toast diretamente sobre "Clima 22°C" e "Bass EQ"

  @resolvido @AUD-035
  Cenário: Altura e alvos de toque reduzidos em botões mini de NavBarConfigDialog
    Quando "NavBarConfigDialog" cria pills de 34dp de altura ("Completa BYD", "48dp", etc.)
    Então ficam abaixo da diretriz automotiva de 44–48dp definida em DESIGN.md
