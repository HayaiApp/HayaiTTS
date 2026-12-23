package dev.ahmedmohamed.hayaitts.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageTagsTest {

    @Test
    fun `base strips region and normalises case and separators`() {
        assertEquals("en", LanguageTags.base("en-US"))
        assertEquals("en", LanguageTags.base("EN_gb"))
        assertEquals("yue", LanguageTags.base("yue"))
    }

    @Test
    fun `a base-language selection matches regional tags`() {
        // Selecting "en" and "de" used to match only voices tagged literally
        // "en"/"de", hiding every en-US / de-DE Piper voice.
        val selected = setOf("en", "de")
        assertTrue(LanguageTags.speaksAny(listOf("en-US"), selected))
        assertTrue(LanguageTags.speaksAny(listOf("de_DE"), selected))
        assertTrue(LanguageTags.speaksAny(listOf("fa", "en"), selected))
        assertFalse(LanguageTags.speaksAny(listOf("fr-FR"), selected))
    }

    @Test
    fun `a stored regional selection still matches other regions`() {
        assertTrue(LanguageTags.speaksAny(listOf("en-GB"), setOf("en-US")))
    }
}
