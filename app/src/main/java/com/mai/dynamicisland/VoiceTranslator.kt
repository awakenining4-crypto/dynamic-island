package com.mai.dynamicisland

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Free voice translation & multilingual voice-note generator (no paid API keys needed).
 * - Speech-to-text: public Hugging Face Whisper Large v3 Space (Gradio API).
 * - Translation: Google Translate free endpoint with MyMemory fallback.
 * - Voice-note TTS: public Hugging Face Edge-TTS neural voices (316 voices, including Nigerian English)
 *   with Google Translate TTS fallback (adds Hausa & more) and Android TTS fallback.
 */
object VoiceTranslator {
    class Cancelled : Exception("Cancelled")

    data class Lang(
        val code: String,
        val name: String,
        val edgeVoice: String?,
        val googleTtsCode: String?
    ) {
        override fun toString(): String = name
    }

    data class TranslationResult(val translatedText: String, val detectedSource: String?)

    val TARGET_LANGUAGES = listOf(
        Lang("en", "English (Nigeria)", "en-NG-EzinneNeural - en-NG (Female)", "en"),
        Lang("en", "English (US)", "en-US-AvaNeural - en-US (Female)", "en"),
        Lang("en", "English (UK)", "en-GB-SoniaNeural - en-GB (Female)", "en"),
        Lang("fr", "French", "fr-FR-YvetteNeural - fr-FR (Female)", "fr"),
        Lang("es", "Spanish", "es-ES-XimenaNeural - es-ES (Female)", "es"),
        Lang("pt", "Portuguese", "pt-BR-ThalitaMultilingualNeural - pt-BR (Female)", "pt"),
        Lang("ar", "Arabic", "ar-SA-ZariyahNeural - ar-SA (Female)", "ar"),
        Lang("de", "German", "de-DE-TanjaNeural - de-DE (Female)", "de"),
        Lang("it", "Italian", "it-IT-GiuseppeMultilingualNeural - it-IT (Male)", "it"),
        Lang("zh-CN", "Chinese (Mandarin)", "zh-CN-XiaoxiaoNeural - zh-CN (Female)", "zh-CN"),
        Lang("ja", "Japanese", "ja-JP-NanamiNeural - ja-JP (Female)", "ja"),
        Lang("ko", "Korean", "ko-KR-HyunsuMultilingualNeural - ko-KR (Male)", "ko"),
        Lang("hi", "Hindi", "hi-IN-SwaraNeural - hi-IN (Female)", "hi"),
        Lang("ru", "Russian", "ru-RU-SvetlanaNeural - ru-RU (Female)", "ru"),
        Lang("tr", "Turkish", "tr-TR-EmelNeural - tr-TR (Female)", "tr"),
        Lang("nl", "Dutch", "nl-NL-ColetteNeural - nl-NL (Female)", "nl"),
        Lang("sw", "Swahili", "sw-KE-ZuriNeural - sw-KE (Female)", "sw"),
        Lang("ha", "Hausa", null, "ha"),
        Lang("yo", "Yoruba", null, null),
        Lang("ig", "Igbo", null, null),
        Lang("id", "Indonesian", "id-ID-GadisNeural - id-ID (Female)", "id"),
        Lang("tl", "Filipino (Tagalog)", "fil-PH-BlessicaNeural - fil-PH (Female)", "tl"),
        Lang("pl", "Polish", "pl-PL-ZofiaNeural - pl-PL (Female)", "pl"),
        Lang("vi", "Vietnamese", "vi-VN-HoaiMyNeural - vi-VN (Female)", "vi"),
        Lang("th", "Thai", "th-TH-PremwadeeNeural - th-TH (Female)", "th"),
    )

    val SOURCE_LANGUAGES = listOf(Lang("auto", "Auto-detect", null, null)) + TARGET_LANGUAGES.distinctBy { it.code }

    private const val WHISPER_SPACE = "https://hf-audio-whisper-large-v3.hf.space"
    private const val EDGE_TTS_SPACE = "https://innoai-edge-tts-text-to-speech.hf.space"

    /** Transcribes a 16kHz WAV file using free Whisper Large v3 on Hugging Face Spaces. */
    fun transcribeWav(
        wavFile: File,
        token: String?,
        cancelled: () -> Boolean = { false },
        status: (String) -> Unit = {}
    ): String {
        if (cancelled()) throw Cancelled()
        status("Uploading voice note to Whisper…")
        val g = Gradio(WHISPER_SPACE, token)
        val uploaded = g.upload(wavFile)
        if (cancelled()) throw Cancelled()
        status("Listening & transcribing…")
        val text = g.callForText("transcribe", JSONArray().put(uploaded).put("transcribe"), cancelled)
        val cleaned = text.trim()
        if (cleaned.isEmpty()) throw Exception("Could not hear any speech in that audio")
        return cleaned
    }

    /** Translates [text] from [sourceCode] ("auto" or ISO code) to [targetCode]. */
    fun translateText(
        text: String,
        sourceCode: String,
        targetCode: String,
        cancelled: () -> Boolean = { false }
    ): TranslationResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw Exception("Enter or record something to translate first")
        if (cancelled()) throw Cancelled()

        // Split long text into chunks under ~1200 chars so URL stays safe
        val parts = Voice.chunks(trimmed, max = 1200)
        val outParts = ArrayList<String>(parts.size)
        var detected: String? = null

        for (part in parts) {
            if (cancelled()) throw Cancelled()
            val res = try {
                translateGoogle(part, sourceCode, targetCode)
            } catch (e: Exception) {
                if (cancelled()) throw Cancelled()
                // Fallback to MyMemory
                translateMyMemory(part, if (sourceCode == "auto") "en" else sourceCode, targetCode)
            }
            outParts.add(res.translatedText)
            if (detected == null && !res.detectedSource.isNullOrBlank()) detected = res.detectedSource
        }
        return TranslationResult(outParts.joinToString(" "), detected)
    }

    private fun translateGoogle(text: String, sl: String, tl: String): TranslationResult {
        val q = URLEncoder.encode(text, "UTF-8")
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$q"
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception("Translate error $code")
        val arr = JSONArray(body)
        val segments = arr.getJSONArray(0)
        val sb = StringBuilder()
        for (i in 0 until segments.length()) {
            val seg = segments.optJSONArray(i) ?: continue
            val s = seg.optString(0, "")
            if (s.isNotEmpty()) sb.append(s)
        }
        val det = arr.optString(2, "").ifEmpty { null }
        val result = sb.toString().trim()
        if (result.isEmpty()) throw Exception("Empty translation")
        return TranslationResult(result, det)
    }

    private fun translateMyMemory(text: String, sl: String, tl: String): TranslationResult {
        val q = URLEncoder.encode(text.take(490), "UTF-8")
        val lp = URLEncoder.encode("$sl|$tl", "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=$q&langpair=$lp"
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "DynamicIsland-Android")
        }
        val code = c.responseCode
        val body = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception("MyMemory error $code")
        val obj = JSONObject(body)
        val tr = obj.optJSONObject("responseData")?.optString("translatedText", "")?.trim() ?: ""
        if (tr.isEmpty()) throw Exception("Empty translation from fallback")
        return TranslationResult(tr, sl)
    }

    /**
     * Generates a spoken MP3 voice note for [text] in [lang].
     * Tries Edge-TTS neural voices first, then Google Translate TTS.
     * Throws if neither online engine supports [lang] (caller can then fall back to Android TTS).
     */
    fun synthesizeOnlineMp3(
        text: String,
        lang: Lang,
        outFile: File,
        token: String?,
        cancelled: () -> Boolean = { false },
        status: (String) -> Unit = {}
    ): File {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw Exception("Nothing to speak")
        if (cancelled()) throw Cancelled()

        // 1) Try Edge-TTS neural voice if available for this language
        if (lang.edgeVoice != null) {
            try {
                status("Creating natural voice note (${lang.name})…")
                val g = Gradio(EDGE_TTS_SPACE, token)
                val url = g.callForFile("tts_interface", JSONArray().put(trimmed).put(lang.edgeVoice).put(0).put(0))
                if (cancelled()) throw Cancelled()
                g.download(url, outFile)
                if (outFile.exists() && outFile.length() > 500) return outFile
            } catch (e: Cancelled) {
                throw e
            } catch (_: Exception) {
                // Fall through to Google Translate TTS
            }
        }

        // 2) Try Google Translate TTS (supports Hausa and 50+ languages)
        val gCode = lang.googleTtsCode
        if (gCode != null) {
            status("Generating voice note (${lang.name})…")
            val chunks = Voice.chunks(trimmed, max = 180)
            FileOutputStream(outFile).use { fos ->
                for ((i, chunk) in chunks.withIndex()) {
                    if (cancelled()) throw Cancelled()
                    if (chunks.size > 1) status("Generating voice part ${i + 1}/${chunks.size}…")
                    val q = URLEncoder.encode(chunk, "UTF-8")
                    val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=$gCode&q=$q"
                    val c = (URL(url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 20_000
                        readTimeout = 30_000
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    if (c.responseCode !in 200..299) {
                        throw Exception("TTS server error ${c.responseCode}")
                    }
                    c.inputStream.use { it.copyTo(fos) }
                }
            }
            if (outFile.exists() && outFile.length() > 500) return outFile
        }

        throw UnsupportedOperationException("Online TTS unavailable for ${lang.name}")
    }
}
