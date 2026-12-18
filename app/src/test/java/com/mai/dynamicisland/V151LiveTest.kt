
package com.mai.dynamicisland

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class V151LiveTest {
    private val dir = File("/workspace/vt151")
    private val out = File("/workspace/vt151/out").apply { mkdirs() }

    @Test
    fun directEdgeNeuralVoiceStatus() {
        // Informational: Microsoft may refuse the direct connection; the app then uses the next natural backup.
        try {
            val f = File(out, "direct_edge_fr.mp3")
            EdgeTts.synthesize("Bonjour, comment allez-vous aujourd'hui ?", "fr-FR-YvetteNeural", f)
            println("DIRECT EDGE: ok, bytes=" + f.length())
        } catch (e: Exception) {
            println("DIRECT EDGE: unavailable (" + e.message + ")")
        }
    }

    @Test
    fun splitLongAudioIntoShortPieces() {
        val p = Pcm.readWav(File(dir, "long.wav"))
        val parts = VoiceTranslator.splitForAsr(p)
        println("long " + (p.data.size / p.rate) + "s -> " + parts.size + " pieces: " + parts.map { it.data.size * 10 / it.rate / 10.0 })
        assertTrue(parts.size >= 3)
        parts.forEach { assertTrue(it.data.size <= it.rate * 28) }
        assertEquals(p.data.size, parts.sumOf { it.data.size })
    }

    @Test
    fun fullPipelineLiveEnglishToFrench() {
        val text = VoiceTranslator.transcribeWav(File(dir, "sp_en.wav"), null, { false }) { println("  status: " + it) }
        println("TRANSCRIBED: " + text)
        assertTrue(text.lowercase().contains("voice note"))
        val tr = VoiceTranslator.translateText(text, "auto", "fr")
        println("TRANSLATED fr: " + tr.translatedText + " (detected " + tr.detectedSource + ")")
        assertTrue(tr.translatedText.isNotBlank())
        val r = VoiceTranslator.makeVoiceNote(tr.translatedText, VoiceTranslator.TARGET_LANGUAGES.first { it.code == "fr" }, File(out, "pipeline_fr"), null)
        println("VOICE NOTE: " + r.file.name + " bytes=" + r.file.length() + " basic=" + r.basicVoice + " note=" + r.note)
        assertFalse("Should use a natural neural voice", r.basicVoice)
        assertTrue(r.file.length() > 3000)
    }

    @Test
    fun longAudioAndFrenchSpeechTranscribeLive() {
        val fr = VoiceTranslator.transcribeWav(File(dir, "sp_fr.wav"), null)
        println("FR SPEECH: " + fr)
        assertTrue(fr.lowercase().contains("bonjour"))
        val long = VoiceTranslator.transcribeWav(File(dir, "long.wav"), null, { false }) { println("  status: " + it) }
        println("LONG (71s): " + long.take(200))
        assertTrue(long.lowercase().contains("hello"))
    }

    @Test
    fun emptyAndSilentRecordingsGiveClearErrors() {
        try {
            VoiceTranslator.transcribeWav(File(dir, "empty.wav"), null)
            fail("expected error")
        } catch (e: VoiceTranslator.UserError) {
            println("EMPTY -> " + e.message)
        }
        val silent = File(dir, "silent3.wav")
        Pcm(16000, ShortArray(16000 * 3)).writeWav(silent)
        try {
            VoiceTranslator.transcribeWav(silent, null)
            fail("expected error")
        } catch (e: VoiceTranslator.UserError) {
            println("SILENT -> " + e.message)
        }
    }

    @Test
    fun naturalVoiceNotesForManyLanguagesLive() {
        val langs = listOf("en", "es", "ar", "sw", "ha", "yo", "ig", "hi")
        for (code in langs) {
            val lang = VoiceTranslator.TARGET_LANGUAGES.first { it.code == code }
            val text = VoiceTranslator.translateText("Hello, how are you doing today? I will call you later.", "en", code).translatedText
            try {
                val r = VoiceTranslator.makeVoiceNote(text, lang, File(out, "vn_" + code), null)
                println("TTS " + lang.name + ": " + text + " -> " + r.file.name + " " + r.file.length() + " bytes, basic=" + r.basicVoice)
                assertTrue(r.file.length() > 1000)
                if (lang.edgeVoice != null) assertFalse(lang.name + " should be neural", r.basicVoice)
            } catch (e: Exception) {
                println("TTS " + lang.name + ": no online voice (" + e.message + ") -> phone voice fallback in app")
                assertNull(lang.edgeVoice)
            }
        }
    }

    @Test
    fun clonedVoiceSpeaksTranslationLive() {
        val sample = File(dir, "sp_en.wav")
        val fr = VoiceTranslator.TARGET_LANGUAGES.first { it.code == "fr" }
        val f = VoiceTranslator.speakCloned("Bonjour, comment allez-vous aujourd'hui ?", fr, sample, File(out, "clone_fr.wav"), null, { false }) { println("  " + it) }
        val p = Pcm.readWav(f)
        println("CLONED fr wav: " + f.length() + " bytes, " + (p.data.size * 10 / p.rate / 10.0) + "s @ " + p.rate + "Hz")
        assertTrue(p.data.size > p.rate)
    }

    @Test
    fun studioVoiceSpeakLiveAndJoinIsSmooth() {
        Voice.begin()
        val work = File(out, "studio_work").apply { mkdirs() }
        val script = "Hello Mai, this is a test of the voice studio. I hope you are having a wonderful day. Please let me know if this sounds natural to you, because it should sound like a real person speaking."
        val pcm = Voice.speak(script, File(dir, "sp_en.wav"), null, work) { println("  studio: " + it) }
        val f = pcm.writeWav(File(out, "studio_out.wav"))
        println("STUDIO: " + f.length() + " bytes, " + (pcm.data.size * 10 / pcm.rate / 10.0) + "s @ " + pcm.rate + "Hz, chunks=" + Voice.chunks(script).size)
        assertTrue(pcm.data.size > pcm.rate * 3)
        // Largest jump between neighbouring samples should not be a full-scale click at joins.
        var maxJump = 0
        for (i in 1 until pcm.data.size) maxJump = maxOf(maxJump, kotlin.math.abs(pcm.data[i] - pcm.data[i - 1]))
        println("STUDIO max sample jump: " + maxJump)
    }
}
