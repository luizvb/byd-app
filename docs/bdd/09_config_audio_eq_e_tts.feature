# language: pt
# ==============================================================================
# Tela / Módulo: Configurações — Aba 2: Áudio & Equalizador + Voz TTS (Gemini)
# Arquivos Kotlin: MainActivity.kt (setupAudioControls, setupTtsControls,
#                  observeTtsStatus, refreshTtsStatusLine, rebuildEqBandSliders),
#                  BassBoostEqualizerManager.kt, VehicleTtsManager.kt
# Arquivos XML:    activity_main.xml (tabPanelAudio)
# Resoluções:      1280×720dp | 1920×1080 @ 213dpi (settings_ocean_audio.png)
# Temas:           Oceano Translúcido & Obsidian Detalhado
# Necessidade de Scroll:
#   - Scroll vertical necessário?: SIM (card Bass/EQ de 10 bandas + card TTS Gemini)
#   - Scroll horizontal necessário?: NÃO
#   - Sobreposição com dock/footer?: Verificar bottom padding de configScrollView
#     após gerar os 10 sliders dinâmicos em hardware/serviço ativo!
#   - Itens abaixo da dobra?: SIM — sliders das 10 bandas e todo o card TTS abaixo
#     da dobra inicial.
# ==============================================================================

# [Atualizado Pós-Fase 2: todos os itens @AUD-* deste arquivo foram corrigidos e verificados.]

Funcionalidade: Equalizador DSP de 10 bandas, Bass Booster e Voz do Carro (TTS Gemini)
  Como motorista querendo som de alta qualidade e confirmações por voz PT-BR
  Quero ajustar presets, graves, ganho Loudness, 10 bandas de frequência e TTS Gemini
  Para personalizar a acústica e o feedback falado do Song Plus DM-i

  Contexto:
    Dado que o motorista abriu "MainActivity" na aba "Áudio & Equalizador"

  @resolvido @AUD-030
  Cenário: Seção "AJUSTE FINO POR FREQUÊNCIA" vazia quando serviço ainda não está ligado
    Dado que o painel é renderizado antes do binding com CompanionService (ex.: "settings_ocean_audio.png")
    Quando "rebuildEqBandSliders()" não foi executado após bind ou "audioManager.getBands()" está vazio
    Então o container "eqBandsContainer" aparece vazio ou apenas com texto discreto sem placeholders das 10 bandas

  Cenário: Alternar Bass Booster & EQ global e escanear sessões AudioFlinger
    Quando o motorista ativa "switchEqEnabled"
    Então persiste "prefs.eqEnabled = true", ativa o DSP e escaneia sessões ativas (YouTube ReVanced / Spotify)
    Quando toca em "Detectar Sessões" ("btnScanAudioSessions")
    Então exibe as sessões encontradas ou orienta a reproduzir mídia antes

  Cenário: Aplicar presets Flat, Bass, Vocal e Rock
    Quando o motorista toca em "Flat", "Bass", "Vocal" ou "Rock"
    Então "audioManager.applyPreset(name)" é executado, os sliders e highlights são atualizados e exibe toast

  Cenário: Ajustar SeekBars de Bass Boost (0–100%), Loudness (0–10 dB) e 10 bandas
    Quando o motorista arrasta "seekBassBoost"
    Então "tvBassLevel" atualiza "Bass Boost: X%" e aplica força no DSP
    Quando o motorista arrasta "seekLoudness"
    Então "tvLoudnessLevel" atualiza "Ganho de Volume (Loudness): X.X dB"
    Quando o motorista arrasta qualquer banda em "eqBandsContainer"
    Então o preset muda para "Custom" e o nível da banda (em dB) é persistido

  Cenário: Configurar Voz do Carro (Text-to-Speech · Gemini)
    Quando o motorista rola até o card "Voz do Carro (Text-to-Speech · Gemini)"
    Então encontra: switch mestre, campo "etGeminiApiKey" + "btnSaveGeminiKey", seletores "btnTtsModel" e "btnTtsVoice", switches "Cache", "Fallback Android pt-BR" e "Falar apenas em sucesso", além dos botões "Testar voz", "Pré-gerar frases" e "Limpar cache"
    Quando toca em "Testar voz"
    Então reproduz "Abrindo vidros" via Gemini TTS ou fallback Android PT-BR
    Quando toca em "Pré-gerar frases" sem API Key
    Então exibe toast pedindo para colar e salvar a chave Gemini antes

  @resolvido @AUD-031
  Cenário: Usabilidade dos 10 sliders verticais/horizontais empilhados
    Quando os 10 SeekBars são inseridos verticalmente em "eqBandsContainer"
    Então ocupam grande altura vertical em `configScrollView`, exigindo longo scroll até chegar às opções de TTS Gemini
    (sugestão: grade 2 colunas para as 10 bandas!)
