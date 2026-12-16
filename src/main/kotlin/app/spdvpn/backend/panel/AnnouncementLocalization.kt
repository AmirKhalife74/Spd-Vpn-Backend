package app.spdvpn.backend.panel

/** Content localization never changes audience, entitlement or marketing eligibility. */
object AnnouncementLocalization {
    val languages = listOf("en", "fa")
    fun select(legacy: String?, translations: Map<String, String>, language: String): String? =
        translations[language.substringBefore('-').lowercase()]?.trim()?.takeIf { it.isNotEmpty() }
            ?: legacy?.trim()?.takeIf { it.isNotEmpty() }
            ?: languages.firstNotNullOfOrNull { translations[it]?.trim()?.takeIf(String::isNotEmpty) }

    fun legacy(legacy: String, translations: Map<String, String>): String =
        legacy.trim().takeIf(String::isNotEmpty) ?: select(null, translations, "en").orEmpty()

    fun normalize(values: Map<String, String>): Map<String, String> {
        require(values.keys.all { it in languages }) { "Unsupported announcement language" }
        return values.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }
    }
    fun valid(legacy: String, translations: Map<String, String>, max: Int): Boolean =
        legacy.trim().length <= max && translations.keys.all { it in languages } &&
            translations.values.all { it.trim().length <= max } && select(legacy, translations, "en") != null

    /** Keep legacy fields usable. Localized additions fit within FCM's data payload budget. */
    fun pushContent(title: String, message: String, titles: Map<String, String>, messages: Map<String, String>): Map<String, String> = buildMap {
        put("title", compact(legacy(title, titles), 80))
        put("summary", compact(legacy(message, messages), 160))
        languages.forEach { lang ->
            titles[lang]?.trim()?.takeIf(String::isNotEmpty)?.let { put("title_$lang", compact(it, 80)) }
            messages[lang]?.trim()?.takeIf(String::isNotEmpty)?.let { put("summary_$lang", compact(it, 160)) }
        }
    }
    private fun compact(value: String, max: Int): String {
        val text = value.replace(Regex("\\s+"), " ").trim()
        return if (text.codePointCount(0, text.length) <= max) text else text.substring(0, text.offsetByCodePoints(0, max))
    }
}
