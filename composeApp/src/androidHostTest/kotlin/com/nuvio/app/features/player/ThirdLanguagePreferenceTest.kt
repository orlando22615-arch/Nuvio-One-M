package com.nuvio.app.features.player

import kotlin.test.Test
import kotlin.test.assertEquals

class ThirdLanguagePreferenceTest {
    @Test
    fun audioTargetsKeepTheOrderDutchPortugueseEnglish() {
        val targets = resolvePreferredAudioLanguageTargets(
            preferredAudioLanguage = "nl",
            secondaryPreferredAudioLanguage = "pt",
            deviceLanguages = listOf("nl"),
            tertiaryPreferredAudioLanguage = "en",
        )
        assertEquals(listOf("nl", "pt", "en"), targets)
    }

    @Test
    fun subtitleTargetsKeepTheOrderDutchPortugueseEnglish() {
        val targets = resolvePreferredSubtitleLanguageTargets(
            preferredSubtitleLanguage = "nl",
            secondaryPreferredSubtitleLanguage = "pt",
            deviceLanguages = listOf("nl"),
            tertiaryPreferredSubtitleLanguage = "en",
        )
        assertEquals(listOf("nl", "pt", "en"), targets)
    }

    @Test
    fun withoutAThirdChoiceNothingChanges() {
        assertEquals(
            listOf("nl"),
            resolvePreferredAudioLanguageTargets("nl", null, listOf("nl")),
        )
    }

    @Test
    fun secondAndThirdChoiceShareOneStoredValue() {
        assertEquals("pt,en", joinFollowUpLanguages("pt", "en"))
        assertEquals("pt", joinFollowUpLanguages("pt", null))
        assertEquals(",en", joinFollowUpLanguages(null, "en"))
        assertEquals(null, joinFollowUpLanguages(null, null))
        assertEquals("pt" to "en", "pt,en".splitFollowUpLanguages())
        assertEquals("pt" to null, "pt".splitFollowUpLanguages())
        assertEquals(null to "en", ",en".splitFollowUpLanguages())
        assertEquals(null to null, (null as String?).splitFollowUpLanguages())
    }
}
