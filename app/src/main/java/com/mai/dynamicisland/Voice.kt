package com.mai.dynamicisland

import org.json.JSONArray
import java.io.File

/**
 * Free voice backends: public Hugging Face Spaces, called with no account.
 * Text-to-speech tries the fast GPU Space first, then the always-on CPU copies of the same kind of model.
 */
object Voice {
    class Cancelled : Exception("Cancelled")
    @Volatile var cancelled = false
    fun begin() { cancelled = false }
    fun cancel() { cancelled = true }
    private fun check() { if (cancelled) throw Cancelled() }

    private class Tts(val name: String, val base: String, val api: String, val args: (String, Any) -> JSONArray)

    /**
     * Natural cloned-voice servers, tried in order. Settings are tuned for a natural, human delivery:
     * exaggeration 0.45 (not over-acted), temperature 0.7 (steady, fewer odd sounds), pace 0.45 (natural speed).
     * Chatterbox Unlimited is first because the fast GPU Space often fails with "quota" / empty errors.
     */
    private val ttsBackends = listOf(
        Tts("Chatterbox", "https://olavaud-chatterbox-unlimited.hf.space", "generate") { t, a -> JSONArray().put(t).put(a).put(0.45).put(0.7).put(0).put(0.45) },
        Tts("Chatterbox (fast)", "https://resembleai-chatterbox.hf.space", "generate_tts_audio") { t, a -> JSONArray().put(t).put(a).put(0.45).put(0.7).put(0).put(0.45).put(false) },
        Tts("Chatterbox Multilingual", "https://resembleai-chatterbox-multilingual-tts.hf.space", "generate_tts_audio") { t, a -> JSONArray().put(t).put("en").put(a).put(0.45).put(0.7).put(0).put(0.45) },
    )
    private const val VC_BASE = "https://angelarose210-chatterbox-vc.hf.space"

    /** Splits a script into pieces the server can say in one go. */
    fun chunks(text: String, max: Int = 260): List<String> {
        val sentences = Regex("(?<=[.!?…])\\s+|\\n+").split(text.trim()).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>(); val cur = StringBuilder()
        for (s0 in sentences) {
            var s = s0
            while (s.length > max) { // very long sentence: cut at a comma or space
                val cut = s.lastIndexOf(',', max).takeIf { it > max / 2 } ?: s.lastIndexOf(' ', max).takeIf { it > 0 } ?: max
                if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
                out.add(s.substring(0, cut + 1).trim()); s = s.substring(cut + 1).trim()
            }
            if (cur.length + s.length + 1 > max && cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(s)
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    /** Says [script] in the voice from [sample]. Returns the finished PCM. */
    fun speak(script: String, sample: File, token: String?, work: File, status: (String) -> Unit): Pcm {
        val parts = chunks(script)
        if (parts.isEmpty()) throw Exception("Type a script first")
        check()
        var start = 0
        var lastErr: Exception? = null
        for (b in start until ttsBackends.size) {
            val be = ttsBackends[b]
            try {
                val g = Gradio(be.base, token)
                check()
                status("Sending the voice to ${be.name}…")
                val ref = g.upload(sample)
                val pcm = ArrayList<Pcm>()
                parts.forEachIndexed { i, p ->
                    check()
                    status(if (parts.size > 1) "Speaking part ${i + 1} of ${parts.size} (${be.name})…" else "Speaking in the cloned voice (${be.name})…")
                    val f = g.download(g.callForFile(be.api, be.args(p, ref)), File(work, "part$i.wav"))
                    pcm.add(Pcm.readWav(f))
                }
                return Pcm.joinNatural(pcm, 240)
            } catch (e: Exception) {
                if (e is Cancelled || cancelled) throw Cancelled()
                lastErr = e
                status("${be.name} is busy, trying another free server…")
            }
        }
        throw Exception("All free voice servers are busy right now. Try again in a few minutes. (${lastErr?.message?.take(120)})")
    }

    /** Changes the speaker in [source] to the voice in [target], keeping timing. */
    fun convert(source: File, target: File, token: String?, work: File, status: (String) -> Unit): Pcm {
        var last: Exception? = null
        for (attempt in 1..2) {
            try {
                check()
                val g = Gradio(VC_BASE, token)
                status("Uploading the video's sound…")
                val s = g.upload(source); val t = g.upload(target)
                status("Changing the voice (about 1 minute per 15 seconds of video)…")
                val url = g.callForFile("convert_audio", JSONArray().put(s).put(t).put(-16).put(-1))
                return Pcm.readWav(g.download(url, File(work, "vc.wav")))
            } catch (e: Exception) {
                if (e is Cancelled || cancelled) throw Cancelled()
                last = e; if (attempt == 1) status("Server busy, trying again…")
            }
        }
        throw Exception("The free voice changer is busy right now. Try again in a few minutes. (${last?.message?.take(120)})")
    }
}
