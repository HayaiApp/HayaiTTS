package dev.ahmedmohamed.hayaitts.domain.model

import java.util.Locale

/**
 * Readable names for catalog voices whose title is the catalog generator's
 * anonymous-speaker placeholder (`Speaker_0`). The name is rebuilt from the
 * bundle id, dropping packaging words, dates and the voice's own locale:
 * `vits-coqui-de-css10` → `Coqui CSS10`,
 * `sherpa-onnx-zipvoice-distill-int8-zh-en-emilia` → `ZipVoice Emilia (distill, int8)`.
 */
object VoiceTitles {

    private val ANONYMOUS = Regex("""(?i)^speaker[ _-]?\d+$""")
    private val DROP = setOf("vits", "sherpa", "onnx", "tts", "piper", "matcha", "model", "models", "hf")
    private val VARIANTS = listOf("distill", "int8", "fp16", "fp32")
    private val DATE = Regex("""^\d{2,4}$""")
    private val VERSION = Regex("""^v\d+([_.]\d+)*$""")
    private val LANGUAGE = Regex("""^[a-z]{2,3}$""")
    private val REGION = Regex("""^[A-Z]{2}$""")
    private val CASING = mapOf(
        "ljspeech" to "LJSpeech", "ljs" to "LJS", "vctk" to "VCTK", "mms" to "MMS", "css10" to "CSS10",
        "coqui" to "Coqui", "melo" to "MeloTTS", "zipvoice" to "ZipVoice", "pocket" to "Pocket",
        "supertonic" to "Supertonic", "kokoro" to "Kokoro", "kitten" to "Kitten", "emilia" to "Emilia",
        "neon" to "Neon", "cv" to "Common Voice", "glados" to "GLaDOS", "libritts" to "LibriTTS",
        "l2arctic" to "L2-ARCTIC", "icefall" to "Icefall", "cmu" to "CMU", "kss" to "KSS",
        "issai" to "ISSAI", "upmc" to "UPMC",
    )

    fun display(id: String, title: String, languages: List<String>): String =
        if (title.isBlank() || ANONYMOUS.matches(title.trim())) fromId(id, languages) ?: title else title

    fun fromId(id: String, languages: List<String>): String? {
        val codes = languageCodes(languages)
        val tokens = id.split('-').filter { it.isNotBlank() }
        val variants = VARIANTS.filter { v -> tokens.any { it.equals(v, ignoreCase = true) } }
        val words = tokens
            .filter { t ->
                val l = t.lowercase()
                l in CASING || (l !in VARIANTS && !DATE.matches(l) && !isOwnLocale(t, codes))
            }
            .flatMap { t ->
                when {
                    VERSION.matches(t) -> listOf(t.replace('_', '.'))
                    t.equals("x_low", ignoreCase = true) -> listOf("X-Low")
                    else -> t.split('_')
                }
            }
            .filter { it.isNotBlank() && it.lowercase() !in DROP }
            .map { t -> CASING[t.lowercase()] ?: if (VERSION.matches(t)) t else t.replaceFirstChar { it.uppercase() } }
        if (words.isEmpty()) return null
        val suffix = if (variants.isEmpty()) "" else " (${variants.joinToString(", ")})"
        return words.joinToString(" ") + suffix
    }

    /**
     * `en_US`, `cy_GB`, `fa_en`, `de`, `deu` naming one of the voice's own
     * languages. Name parts that only look like codes (`SA_dii`, `bu_tts`)
     * don't qualify, even when the catalog lists them as languages.
     */
    private fun isOwnLocale(token: String, codes: Set<String>): Boolean {
        val parts = token.split('_')
        if (!LANGUAGE.matches(parts[0]) || parts[0] !in codes) return false
        return parts.drop(1).all { REGION.matches(it) || it in codes }
    }

    /** Base codes plus their ISO 639-2 forms (`de` → `de`, `deu`). */
    private fun languageCodes(languages: List<String>): Set<String> = languages.flatMap { tag ->
        val base = tag.trim().replace('_', '-').substringBefore('-').lowercase()
        listOfNotNull(base, runCatching { Locale.forLanguageTag(base).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() })
    }.toSet()
}
