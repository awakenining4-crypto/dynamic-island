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
 * - Speech-to-text: several free public speech servers tried in turn (Qwen3-ASR, Whisper large-v3,
 *   Whisper transcriber, OpenAI Whisper demo), with the optional Hugging Face token if saved.
 * - Translation: Google Translate free endpoint with MyMemory fallback.
 * - Voice-note TTS: natural Edge neural voices (Hugging Face Edge-TTS Space, then a direct
 *   connection to Edge's own neural voice service). Google / phone voices only as a last resort.
 * - Optional: speak the translation in a saved cloned (real person's) voice via Chatterbox.
 */
object VoiceTranslator {
    class Cancelled : Exception("Cancelled")

    /** A problem the user can read, with no raw server text. */
    class UserError(msg: String) : Exception(msg)

    data class Lang(
        val code: String,
        val name: String,
        val edgeVoice: String?,
        val googleTtsCode: String?
    ) {
        override fun toString(): String = name
        /** Short Edge voice id, e.g. "en-NG-EzinneNeural". */
        val edgeShort: String? get() = edgeVoice?.substringBefore(" ")
    }

    data class TranslationResult(val translatedText: String, val detectedSource: String?)

    /** Result of making a voice note. [basicVoice] is true only if a non-neural voice had to be used. */
    class SpeechResult(val file: File, val basicVoice: Boolean, val note: String)

    val TARGET_LANGUAGES = listOf(
        Lang("en", "English (Nigeria)", "en-NG-EzinneNeural - en-NG (Female)", "en"),
        Lang("en", "English (US)", "en-US-AvaMultilingualNeural - en-US (Female)", "en"),
        Lang("en", "English (UK)", "en-GB-SoniaNeural - en-GB (Female)", "en"),
        Lang("fr", "French", "fr-FR-YvetteNeural - fr-FR (Female)", "fr"),
        Lang("es", "Spanish", "es-ES-XimenaNeural - es-ES (Female)", "es"),
        Lang("pt", "Portuguese", "pt-BR-ThalitaMultilingualNeural - pt-BR (Female)", "pt"),
        Lang("ar", "Arabic", "ar-SA-ZariyahNeural - ar-SA (Female)", "ar"),
        Lang("de", "German", "de-DE-TanjaNeural - de-DE (Female)", "de"),
        Lang("it", "Italian", "it-IT-ElsaNeural - it-IT (Female)", "it"),
        Lang("zh-CN", "Chinese (Mandarin)", "zh-CN-XiaoxiaoNeural - zh-CN (Female)", "zh-CN"),
        Lang("ja", "Japanese", "ja-JP-NanamiNeural - ja-JP (Female)", "ja"),
        Lang("ko", "Korean", "ko-KR-SunHiNeural - ko-KR (Female)", "ko"),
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

    private const val EDGE_TTS_SPACE = "https://innoai-edge-tts-text-to-speech.hf.space"
    private const val CB_MULTI = "https://resembleai-chatterbox-multilingual-tts.hf.space"
    private val CB_MULTI_LANGS = setOf("ar", "da", "de", "el", "en", "es", "fi", "fr", "he", "hi", "it", "ja", "ko", "ms", "nl", "no", "pl", "pt", "ru", "sv", "sw", "tr", "zh")

    // ---------------- speech to text ----------------

    private class Asr(val name: String, val base: String, val api: String, val args: (JSONObject) -> JSONArray)

    private val asrServers = listOf(
        Asr("Qwen3-ASR", "https://qwen-qwen3-asr-demo.hf.space", "asr_inference") { f -> JSONArray().put(f).put("").put("auto").put(false) },
        Asr("Whisper large-v3", "https://hf-audio-whisper-large-v3.hf.space", "transcribe") { f -> JSONArray().put(f).put("transcribe") },
        Asr("Whisper transcriber", "https://balashovilya-whisper-transcriber.hf.space", "predict") { f -> JSONArray().put(f) },
        Asr("Whisper demo", "https://openai-whisper.hf.space", "predict") { f -> JSONArray().put(f).put("transcribe") },
    )

    /** Seconds of audio in a 16-bit mono WAV written by [Pcm.writeWav]. */
    fun wavSeconds(f: File): Double {
        if (!f.exists() || f.length() <= 44) return 0.0
        return try { Pcm.readWav(f).let { it.data.size.toDouble() / it.rate } } catch (_: Exception) { 0.0 }
    }

    /** True if the clip is essentially silent (nothing was said or the mic recorded nothing). */
    fun isSilent(p: Pcm): Boolean {
        if (p.data.isEmpty()) return true
        var peak = 0
        var sum = 0.0
        for (s in p.data) { val a = kotlin.math.abs(s.toInt()); if (a > peak) peak = a; sum += a.toDouble() * a }
        val rms = kotlin.math.sqrt(sum / p.data.size)
        return peak < 400 || rms < 60
    }

    /** Splits long audio into pieces of at most [maxSec] seconds, cutting at the quietest moment near each boundary. */
    fun splitForAsr(p: Pcm, maxSec: Int = 28): List<Pcm> {
        val maxLen = p.rate * maxSec
        if (p.data.size <= maxLen) return listOf(p)
        val out = ArrayList<Pcm>()
        var start = 0
        val win = p.rate / 20 // 50 ms windows
        while (p.data.size - start > maxLen) {
            val searchFrom = start + (maxLen * 0.7).toInt()
            val searchTo = start + maxLen
            var best = searchTo
            var bestE = Double.MAX_VALUE
            var i = searchFrom
            while (i + win <= searchTo) {
                var e = 0.0
                for (k in i until i + win) e += kotlin.math.abs(p.data[k].toInt()).toDouble()
                if (e < bestE) { bestE = e; best = i + win / 2 }
                i += win
            }
            out.add(Pcm(p.rate, p.data.copyOfRange(start, best)))
            start = best
        }
        out.add(Pcm(p.rate, p.data.copyOfRange(start, p.data.size)))
        return out
    }

    /**
     * Transcribes a 16 kHz mono WAV. Long audio is split into pieces under 30 s.
     * Tries each free server in turn for every piece.
     */
    fun transcribeWav(
        wavFile: File,
        token: String?,
        cancelled: () -> Boolean = { false },
        status: (String) -> Unit = {}
    ): String {
        if (cancelled()) throw Cancelled()
        val pcm = try { Pcm.readWav(wavFile) } catch (_: Exception) { throw UserError("Could not read that recording. Please record or pick it again.") }
        if (pcm.data.size < pcm.rate / 3) throw UserError("That recording is too short. Please speak for at least a second.")
        if (isSilent(pcm)) throw UserError("No sound was heard in that recording. Check the microphone and try again.")
        val pieces = splitForAsr(pcm.resample(16000))
        val texts = ArrayList<String>()
        var lastServer = 0
        pieces.forEachIndexed { idx, piece ->
            if (cancelled()) throw Cancelled()
            val part = if (pieces.size == 1) wavFile else piece.writeWav(File(wavFile.parentFile, wavFile.nameWithoutExtension + "_p" + idx + ".wav"))
            val label = if (pieces.size > 1) " (part " + (idx + 1) + " of " + pieces.size + ")" else ""
            var done = false
            var lastErr: Exception? = null
            // Start with the server that worked for the previous piece.
            val order = (lastServer until asrServers.size) + (0 until lastServer)
            for (s in order) {
                val srv = asrServers[s]
                if (cancelled()) throw Cancelled()
                try {
                    status("Listening$label with " + srv.name + "…")
                    val g = Gradio(srv.base, token)
                    val up = g.upload(part)
                    if (cancelled()) throw Cancelled()
                    val t = cleanTranscript(g.callForText(srv.api, srv.args(up), cancelled))
                    texts.add(t)
                    lastServer = s
                    done = true
                    break
                } catch (e: Cancelled) {
                    throw e
                } catch (e: Exception) {
                    lastErr = e
                }
            }
            if (part != wavFile) part.delete()
            if (!done) {
                if (lastErr is UserError) throw lastErr!!
                throw UserError("All the free speech-to-text servers are busy or not answering right now. Please try again in a minute.")
            }
        }
        val joined = texts.filter { it.isNotBlank() }.joinToString(" ").trim()
        if (joined.isEmpty()) throw UserError("Could not hear any words in that audio. Try again somewhere quieter.")
        return joined
    }

    /** Removes timestamps / speaker tags some servers add, and keeps only the transcript. */
    fun cleanTranscript(raw: String): String {
        var t = raw.trim()
        // Some spaces return several lines; drop lines that are only timing info.
        t = t.lines().filter { l -> !l.trim().matches(Regex("^\\[?\\d{1,2}:\\d{2}.*-->.*$")) }.joinToString(" ")
        t = t.replace(Regex("\\[\\d{1,2}:\\d{2}(:\\d{2})?(\\.\\d+)?\\s*(-->|-)\\s*\\d{1,2}:\\d{2}(:\\d{2})?(\\.\\d+)?\\]"), " ")
        t = t.replace(Regex("<\\|[^|]*\\|>"), " ")
        return t.replace(Regex("\\s+"), " ").trim()
    }

    // ---------------- translation ----------------

    /** Translates [text] from [sourceCode] ("auto" or ISO code) to [targetCode]. */
    fun translateText(
        text: String,
        sourceCode: String,
        targetCode: String,
        cancelled: () -> Boolean = { false }
    ): TranslationResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw UserError("Enter or record something to translate first")
        if (cancelled()) throw Cancelled()

        val parts = Voice.chunks(trimmed, max = 1200)
        val outParts = ArrayList<String>(parts.size)
        var detected: String? = null

        for (part in parts) {
            if (cancelled()) throw Cancelled()
            val res = try {
                translateGoogle(part, sourceCode, targetCode)
            } catch (e: Exception) {
                if (cancelled()) throw Cancelled()
                try {
                    translateMyMemory(part, if (sourceCode == "auto") "en" else sourceCode, targetCode)
                } catch (e2: Exception) {
                    if (cancelled()) throw Cancelled()
                    throw UserError("The free translation servers are busy or there is no internet. Please try again in a minute.")
                }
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

    // ---------------- voice notes ----------------

    /** True if Chatterbox multilingual can speak a cloned voice in this language. */
    fun cloneSupports(lang: Lang): Boolean = lang.code.substringBefore("-").lowercase() in CB_MULTI_LANGS

    /**
     * Speaks [text] in a saved cloned voice ([sample]) in [lang] using Chatterbox Multilingual.
     * Returns a WAV file.
     */
    fun speakCloned(
        text: String,
        lang: Lang,
        sample: File,
        outFile: File,
        token: String?,
        cancelled: () -> Boolean = { false },
        status: (String) -> Unit = {}
    ): File {
        val code = lang.code.substringBefore("-").lowercase()
        if (code !in CB_MULTI_LANGS) throw UserError(lang.name + " is not supported for cloned voices yet")
        val parts = Voice.chunks(text.trim(), max = 220)
        if (parts.isEmpty()) throw UserError("Nothing to speak")
        val g = Gradio(CB_MULTI, token)
        status("Sending the saved voice…")
        val ref = g.upload(sample)
        val pcms = ArrayList<Pcm>()
        parts.forEachIndexed { i, p ->
            if (cancelled()) throw Cancelled()
            status(if (parts.size > 1) "Speaking part " + (i + 1) + " of " + parts.size + " in the saved voice…" else "Speaking in the saved voice…")
            var last: Exception? = null
            var got: Pcm? = null
            for (attempt in 1..2) {
                try {
                    val f = g.download(g.callForFile("generate_tts_audio", JSONArray().put(p).put(code).put(ref).put(0.45).put(0.7).put(0).put(0.45)), File(outFile.parentFile, "clone_part_" + i + ".wav"))
                    got = Pcm.readWav(f); f.delete(); break
                } catch (e: Exception) { last = e }
                if (cancelled()) throw Cancelled()
            }
            pcms.add(got ?: throw (last ?: Exception("The cloned voice server failed")))
        }
        return Pcm.joinNatural(pcms).writeWav(outFile)
    }

    /**
     * Generates a natural spoken voice note for [text] in [lang].
     * Order: Edge neural voice via the Edge-TTS Space -> Edge neural voice directly -> Google voice (basic, last resort,
     * only for languages that have no neural voice or when every neural server failed).
     */
    fun makeVoiceNote(
        text: String,
        lang: Lang,
        outBase: File,
        token: String?,
        cancelled: () -> Boolean = { false },
        status: (String) -> Unit = {},
        neuralBackupSample: File? = null
    ): SpeechResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) throw UserError("Nothing to speak")
        val chunks = Voice.chunks(trimmed, max = 600)

        if (lang.edgeVoice != null) {
            // 1) Edge-TTS Space
            try {
                status("Creating natural voice note (${lang.name})…")
                val g = Gradio(EDGE_TTS_SPACE, token)
                val mp3s = ArrayList<File>()
                chunks.forEachIndexed { i, c ->
                    if (cancelled()) throw Cancelled()
                    val f = File(outBase.parentFile, outBase.name + "_e" + i + ".mp3")
                    g.download(g.callForFile("tts_interface", JSONArray().put(c).put(lang.edgeVoice).put(0).put(0)), f)
                    mp3s.add(f)
                }
                val out = File(outBase.parentFile, outBase.name + ".mp3")
                joinMp3(mp3s, out)
                mp3s.forEach { it.delete() }
                if (out.length() > 500) return SpeechResult(out, false, "Voice note ready!")
            } catch (e: Cancelled) { throw e } catch (_: Exception) { if (cancelled()) throw Cancelled() }

            // 2) Edge neural voice directly
            try {
                status("Creating natural voice note (${lang.name})…")
                val mp3s = ArrayList<File>()
                chunks.forEachIndexed { i, c ->
                    if (cancelled()) throw Cancelled()
                    val f = File(outBase.parentFile, outBase.name + "_d" + i + ".mp3")
                    EdgeTts.synthesize(c, lang.edgeShort!!, f, cancelled)
                    mp3s.add(f)
                }
                val out = File(outBase.parentFile, outBase.name + ".mp3")
                joinMp3(mp3s, out)
                mp3s.forEach { it.delete() }
                if (out.length() > 500) return SpeechResult(out, false, "Voice note ready!")
            } catch (e: Cancelled) { throw e } catch (_: Exception) { if (cancelled()) throw Cancelled() }
        }

        // 3) Natural backup: Chatterbox Multilingual speaking with a real person's sample voice
        if (neuralBackupSample != null && neuralBackupSample.exists() && cloneSupports(lang)) {
            try {
                status("Creating natural voice note (" + lang.name + ")…")
                val wav = File(outBase.parentFile, outBase.name + ".wav")
                speakCloned(trimmed, lang, neuralBackupSample, wav, token, cancelled, status)
                if (wav.length() > 500) return SpeechResult(wav, false, "Voice note ready!")
            } catch (e: Cancelled) { throw e } catch (_: Exception) { if (cancelled()) throw Cancelled() }
        }

        // 4) Last resort: Google voice (basic)
        val gCode = lang.googleTtsCode
        if (gCode != null) {
            try {
                status("Natural voice servers are busy, using a basic voice…")
                val out = File(outBase.parentFile, outBase.name + ".mp3")
                val small = Voice.chunks(trimmed, max = 180)
                FileOutputStream(out).use { fos ->
                    for (chunk in small) {
                        if (cancelled()) throw Cancelled()
                        val q = URLEncoder.encode(chunk, "UTF-8")
                        val url = "https://translate.google.com/translate_tts?ie=UTF-8&client=tw-ob&tl=" + gCode + "&q=" + q
                        val c = (URL(url).openConnection() as HttpURLConnection).apply {
                            connectTimeout = 20_000
                            readTimeout = 30_000
                            setRequestProperty("User-Agent", "Mozilla/5.0")
                        }
                        if (c.responseCode !in 200..299) throw Exception("TTS server error " + c.responseCode)
                        c.inputStream.use { it.copyTo(fos) }
                    }
                }
                if (out.length() > 500) return SpeechResult(out, true,
                    if (lang.edgeVoice == null) "Voice note ready. ${lang.name} has no natural online voice yet, so a basic voice was used."
                    else "Voice note ready, but the natural voice servers were busy, so a basic voice was used. Try again later for the natural voice.")
            } catch (e: Cancelled) { throw e } catch (_: Exception) { if (cancelled()) throw Cancelled() }
        }
        throw UnsupportedOperationException("No online voice for " + lang.name)
    }

    /** Joins MP3 files that share the same format by appending their bytes. */
    private fun joinMp3(parts: List<File>, out: File) {
        if (parts.size == 1) { parts[0].copyTo(out, overwrite = true); return }
        FileOutputStream(out).use { fos -> parts.forEach { p -> p.inputStream().use { it.copyTo(fos) } } }
    }
}
