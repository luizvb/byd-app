package br.com.songplus.companion.data

enum class CockpitTheme(
    val key: String,
    val titlePt: String,
    val shortLabelPt: String,
    val badgePt: String,
    val descriptionPt: String
) {
    OCEAN_SPATIAL(
        key = "OCEAN_SPATIAL",
        titlePt = "Oceano Translúcido",
        shortLabelPt = "Oceano",
        badgePt = "PADRÃO",
        descriptionPt = "Palco espacial 3D em tela cheia com cápsulas translúcidas de alcance, propulsão DM-i e dock flutuante."
    ),
    OBSIDIAN_DETAILED(
        key = "OBSIDIAN_DETAILED",
        titlePt = "Obsidian Detalhado",
        shortLabelPt = "Detalhado",
        badgePt = "SECUNDÁRIO",
        descriptionPt = "Painel completo em 3 colunas com gráfico de consumo, TPMS, 12V, 8 atalhos de carroceria e controles avançados."
    );

    companion object {
        fun fromKey(raw: String?): CockpitTheme = when (raw?.trim()?.uppercase()) {
            OBSIDIAN_DETAILED.key, "OBSIDIAN", "DETAILED", "DETALHADO" -> OBSIDIAN_DETAILED
            else -> OCEAN_SPATIAL
        }
    }
}
