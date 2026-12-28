package dev.ahmedmohamed.hayaitts.domain.model

/**
 * Language matching for the catalog, which mixes `en`, `en-US` and `en-GB`
 * style tags. Users pick languages ("English", "German"), not tags, so
 * filters compare base languages.
 */
object LanguageTags {

    /** `en-US` / `en_GB` / `EN` → `en`. */
    fun base(tag: String): String = tag.trim().replace('_', '-').substringBefore('-').lowercase()

    /** True if any of [voiceLanguages] has the same base language as one of [selected]. */
    fun speaksAny(voiceLanguages: List<String>, selected: Set<String>): Boolean {
        val bases = selected.mapTo(mutableSetOf(), ::base)
        return voiceLanguages.any { base(it) in bases }
    }
}
