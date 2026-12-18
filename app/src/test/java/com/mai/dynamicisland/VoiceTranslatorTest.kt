package com.mai.dynamicisland

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VoiceTranslatorTest {

    @Test
    fun languageListCoversWorldAndNigerianLanguages() {
        val codes = VoiceTranslator.TARGET_LANGUAGES.map { it.code }.toSet()
        for (req in listOf("en", "fr", "es", "pt", "ar", "de", "it", "zh-CN", "ja", "ko", "hi", "ru", "tr", "nl", "sw", "yo", "ig", "ha")) {
            assertTrue("Missing language $req", req in codes)
        }
        assertEquals("auto", VoiceTranslator.SOURCE_LANGUAGES.first().code)
    }

    @Test
    fun liveTranslationWorksForEnglishFrenchYorubaHausa() {
        val fr = VoiceTranslator.translateText("Hello, how are you?", "en", "fr")
        assertTrue("Expected French translation, got: ${fr.translatedText}", fr.translatedText.lowercase().contains("bonjour"))

        val yo = VoiceTranslator.translateText("Good morning, how are you?", "en", "yo")
        assertTrue("Expected non-empty Yoruba translation", yo.translatedText.isNotBlank())

        val ha = VoiceTranslator.translateText("Thank you very much", "en", "ha")
        assertTrue("Expected non-empty Hausa translation", ha.translatedText.isNotBlank())

        val backToEn = VoiceTranslator.translateText("Bonjour mon ami", "auto", "en")
        assertTrue("Expected English translation, got: ${backToEn.translatedText}", backToEn.translatedText.lowercase().contains("hello"))
    }

    @Test
    fun liveTtsGeneratesPlayableMp3Audio() {
        val dir = File(System.getProperty("java.io.tmpdir"), "di_tts_test_${System.nanoTime()}").apply { mkdirs() }
        try {
            // Test Edge-TTS neural Nigerian English
            val enNg = VoiceTranslator.TARGET_LANGUAGES.first { it.name.contains("Nigeria") }
            val enFile = File(dir, "en_ng.mp3")
            VoiceTranslator.makeVoiceNote("Hello, your translated voice note is ready.", enNg, File(dir, "en_ng"), null)
            assertTrue("en_ng.mp3 must be > 1KB, was ${enFile.length()}", File(dir, "en_ng.mp3").let { it.exists() && it.length() > 1000 })

            // Test Google Translate TTS fallback (Hausa)
            val ha = VoiceTranslator.TARGET_LANGUAGES.first { it.code == "ha" }
            val haFile = File(dir, "ha.mp3")
            VoiceTranslator.makeVoiceNote("Sannu, ina kwana?", ha, File(dir, "ha"), null)
            assertTrue("ha.mp3 must be > 1KB, was ${haFile.length()}", File(dir, "ha.mp3").let { it.exists() && it.length() > 1000 })
        } finally {
            dir.deleteRecursively()
        }
    }
}
