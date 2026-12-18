package com.mai.dynamicisland

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val T_PINK = 0xFFFF2D8A.toInt()
private const val T_PINK_DARK = 0xFFC2185B.toInt()
private const val T_PINK_SOFT = 0xFFFFE3EF.toInt()
private const val T_INK = 0xFF2B0A1C.toInt()
private const val T_MUTED = 0xFF8A5A73.toInt()

class TranslatorActivity : Activity() {
    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()

    private lateinit var recordBtn: TextView
    private lateinit var liveMicBtn: TextView
    private lateinit var inputBox: EditText
    private lateinit var sourceSpinner: Spinner
    private lateinit var targetSpinner: Spinner
    private lateinit var translateBtn: TextView
    private lateinit var cancelBtn: TextView
    private lateinit var statusLine: TextView
    private lateinit var outputBox: EditText
    private lateinit var playBtn: TextView
    private lateinit var sendBtn: TextView
    private lateinit var saveClipBtn: TextView
    private var loadedRowRef: LinearLayout? = null

    private val recording = AtomicBoolean(false)
    private var recordThread: Thread? = null
    private var recordedWav: File? = null
    private var loadedAudio: File? = null
    private var inputPlayer: MediaPlayer? = null
    private lateinit var loadedBadge: TextView
    private lateinit var playInputBtn: TextView
    private lateinit var voiceSpinner: Spinner
    private var voiceChoices: List<Pair<String, File?>> = emptyList()

    private var speechRecognizer: SpeechRecognizer? = null
    private val listeningLive = AtomicBoolean(false)

    private val jobCancelled = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private var lastAudioFile: File? = null
    private var player: MediaPlayer? = null

    companion object {
        private const val REQ_AUDIO = 401
        private const val REQ_PICK_MEDIA = 402
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFFFFF3F8.toInt())
            fitsSystemWindows = true
            isVerticalScrollBarEnabled = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(28))
        }
        scroll.addView(root)

        // Header
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        topRow.addView(pillButton("← Back", outline = true) { finish() })
        topRow.addView(TextView(this).apply {
            text = "Voice Translator"
            textSize = 24f
            setTextColor(T_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(12), 0, 0, 0)
        })
        root.addView(topRow)

        root.addView(TextView(this).apply {
            text = "Translate any voice note or speech to English or any language, and send a spoken voice note back."
            textSize = 13.5f
            setTextColor(T_PINK_DARK)
            setPadding(0, 0, 0, dp(12))
        })

        // Card 1: Input
        card(root, "1. Speak, pick a voice note, or type") { c ->
            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            recordBtn = pillButton("Record voice", outline = false) { toggleRecording() }
            btnRow.addView(recordBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            liveMicBtn = pillButton("Live mic", outline = true) { toggleLiveMic() }
            btnRow.addView(liveMicBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            c.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

            c.addView(pillButton("Pick voice note / audio / video", outline = true) {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("audio/*", "video/*"))
                }
                startActivityForResult(i, REQ_PICK_MEDIA)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

            val loadedRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
            loadedBadge = TextView(this).apply { textSize = 13f; setTextColor(T_PINK_DARK); typeface = Typeface.DEFAULT_BOLD }
            loadedRow.addView(loadedBadge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            playInputBtn = pillButton("Play recording", outline = true) { toggleInputPlay() }
            loadedRow.addView(playInputBtn)
            c.addView(loadedRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            loadedRowRef = loadedRow

            inputBox = EditText(this).apply {
                hint = "Type here, or record / pick a voice note above…"
                minLines = 3
                maxLines = 6
                gravity = Gravity.TOP or Gravity.START
                textSize = 14.5f
                setTextColor(T_INK)
                setHintTextColor(T_MUTED)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(0xFFFFF5F9.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFFF5C2D7.toInt())
                }
            }
            c.addView(inputBox)
        }

        // Card 2: Languages & Action
        card(root, "2. Languages") { c ->
            c.addView(TextView(this).apply { text = "From"; textSize = 12.5f; setTextColor(T_MUTED) })
            sourceSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@TranslatorActivity, android.R.layout.simple_spinner_dropdown_item, VoiceTranslator.SOURCE_LANGUAGES)
            }
            c.addView(sourceSpinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

            c.addView(TextView(this).apply { text = "Translate to"; textSize = 12.5f; setTextColor(T_MUTED) })
            targetSpinner = Spinner(this).apply {
                adapter = ArrayAdapter(this@TranslatorActivity, android.R.layout.simple_spinner_dropdown_item, VoiceTranslator.TARGET_LANGUAGES)
                setSelection(0) // English (Nigeria) by default
            }
            c.addView(targetSpinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

            c.addView(TextView(this).apply { text = "Voice for the voice note"; textSize = 12.5f; setTextColor(T_MUTED) })
            voiceSpinner = Spinner(this)
            c.addView(voiceSpinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })
            refreshVoiceChoices()

            val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            translateBtn = pillButton("Translate & make voice note", outline = false) { runTranslateAndSpeak() }
            actionRow.addView(translateBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            cancelBtn = pillButton("Cancel", outline = true) { cancelCurrentJob() }.apply { visibility = View.GONE }
            actionRow.addView(cancelBtn)
            c.addView(actionRow)

            statusLine = TextView(this).apply {
                text = "Ready."
                textSize = 13f
                setTextColor(T_MUTED)
                setPadding(0, dp(8), 0, 0)
            }
            c.addView(statusLine)
        }

        // Card 3: Result & Send Voice Note
        card(root, "3. Translated voice note") { c ->
            outputBox = EditText(this).apply {
                hint = "Translation will appear here…"
                minLines = 3
                maxLines = 6
                gravity = Gravity.TOP or Gravity.START
                textSize = 14.5f
                setTextColor(T_INK)
                setHintTextColor(T_MUTED)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(0xFFFFF5F9.toInt())
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), 0xFFF5C2D7.toInt())
                }
            }
            c.addView(outputBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

            val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            playBtn = pillButton("Play", outline = true) { togglePlay() }
            row1.addView(playBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            sendBtn = pillButton("Send voice note", outline = false) { shareVoiceNote() }
            row1.addView(sendBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
            c.addView(row1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })

            val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row2.addView(pillButton("Copy text", outline = true) { copyTranslatedText() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
            saveClipBtn = pillButton("Save to Island clips", outline = true) { saveToIslandClips() }
            row2.addView(saveClipBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
            c.addView(row2)
        }

        setContentView(scroll)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopRecordingInternal()
        stopPlayer()
        try { inputPlayer?.release() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
    }

    private fun hasAudioPerm(): Boolean =
        Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPerm() {
        if (Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Mic allowed. Tap Record voice or Live mic again.", Toast.LENGTH_SHORT).show()
        } else if (requestCode == REQ_AUDIO) {
            Toast.makeText(this, "Mic permission is needed to record your voice.", Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleRecording() {
        if (recording.get()) {
            stopRecordingInternal()
            recordBtn.text = "Record voice"
            val wav = recordedWav
            if (wav != null && wav.exists() && wav.length() > 1000) {
                showLoaded(wav, "Recorded")
                transcribeFileAsync(wav)
            } else {
                statusLine.text = "Nothing was recorded. Tap Record voice and speak, then tap Stop recording."
            }
            return
        }
        if (!hasAudioPerm()) { requestAudioPerm(); return }

        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val ar = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start mic: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            Toast.makeText(this, "Mic is busy or unavailable.", Toast.LENGTH_LONG).show()
            return
        }

        recording.set(true)
        recordBtn.text = "Stop recording"
        statusLine.text = "Recording… speak now, then tap Stop recording."
        val outWav = File(cacheDir, "rec_${System.currentTimeMillis()}.wav")
        recordedWav = outWav

        recordThread = Thread {
            val pcmBytes = ByteArrayOutputStream()
            val buf = ShortArray(minBuf / 2)
            try {
                ar.startRecording()
                val started = System.currentTimeMillis()
                while (recording.get()) {
                    if (System.currentTimeMillis() - started > 180_000) {
                        runOnUiThread { if (recording.get()) toggleRecording() }
                        break
                    }
                    val n = ar.read(buf, 0, buf.size)
                    if (n > 0) {
                        for (i in 0 until n) {
                            val s = buf[i].toInt()
                            pcmBytes.write(s and 0xFF)
                            pcmBytes.write((s shr 8) and 0xFF)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { ar.stop() } catch (_: Exception) {}
                try { ar.release() } catch (_: Exception) {}
            }
            val raw = pcmBytes.toByteArray()
            val shorts = ShortArray(raw.size / 2) { i ->
                ((raw[i * 2].toInt() and 0xFF) or (raw[i * 2 + 1].toInt() shl 8)).toShort()
            }
            Pcm(rate, shorts).writeWav(outWav)
        }.apply { start() }
    }

    private fun stopRecordingInternal() {
        recording.set(false)
        try { recordThread?.join(5000) } catch (_: Exception) {}
        recordThread = null
    }

    private fun toggleLiveMic() {
        if (!hasAudioPerm()) { requestAudioPerm(); return }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, "Live mic not available on this phone — use Record voice instead.", Toast.LENGTH_LONG).show()
            return
        }
        if (listeningLive.get()) {
            listeningLive.set(false)
            liveMicBtn.text = "Live mic"
            try { speechRecognizer?.stopListening() } catch (_: Exception) {}
            return
        }
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { statusLine.text = "Listening… speak now." }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { statusLine.text = "Processing speech…" }
                    override fun onError(error: Int) {
                        listeningLive.set(false)
                        liveMicBtn.text = "Live mic"
                        statusLine.text = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't hear anything. Tap Live mic and speak again, or use Record voice."
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission is needed. Allow it and try again."
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Live mic needs internet. Use Record voice instead."
                            else -> "Live mic stopped. You can use Record voice instead."
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        listeningLive.set(false)
                        liveMicBtn.text = "Live mic"
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!spoken.isNullOrBlank()) {
                            inputBox.setText(spoken)
                            statusLine.text = "Heard: $spoken"
                        } else {
                            statusLine.text = "Didn't catch that. Try again."
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (!p.isNullOrBlank()) inputBox.setText(p)
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            val src = sourceSpinner.selectedItem as? VoiceTranslator.Lang
            if (src != null && src.code != "auto") putExtra(RecognizerIntent.EXTRA_LANGUAGE, src.code)
        }
        listeningLive.set(true)
        liveMicBtn.text = "Stop mic"
        speechRecognizer?.startListening(intent)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_MEDIA && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            transcribeUriAsync(uri)
        }
    }

    private fun transcribeUriAsync(uri: Uri) {
        if (!startJob("Reading audio file…")) return
        Thread {
            try {
                val wav = File(cacheDir, "pick_${System.currentTimeMillis()}.wav")
                val local = File(cacheDir, "pick_src_${System.currentTimeMillis()}")
                contentResolver.openInputStream(uri)?.use { i -> local.outputStream().use { o -> i.copyTo(o) } }
                    ?: throw VoiceTranslator.UserError("Could not open that file.")
                if (local.length() == 0L) { local.delete(); throw VoiceTranslator.UserError("That file is empty.") }
                val pcm = try {
                    Media.decodeFile(this, Uri.fromFile(local), 180_000_000L)
                } catch (e: Exception) {
                    local.delete()
                    throw VoiceTranslator.UserError("Could not read the sound in that file. Try a voice note, MP3, M4A, OGG/OPUS or MP4 file.")
                }
                local.delete()
                if (jobCancelled.get()) throw VoiceTranslator.Cancelled()
                pcm.resample(16000).writeWav(wav)
                runOnUiThread { showLoaded(wav, "Loaded") }
                val token = Prefs.sp(this).getString("hf_token", null)
                val text = VoiceTranslator.transcribeWav(wav, token, { jobCancelled.get() }) { msg ->
                    runOnUiThread { statusLine.text = msg }
                }
                wav.delete()
                runOnUiThread {
                    inputBox.setText(text)
                    finishJob("Transcribed! Tap 'Translate & make voice note'.")
                }
            } catch (_: VoiceTranslator.Cancelled) {
                runOnUiThread { finishJob("Cancelled.") }
            } catch (e: Exception) {
                runOnUiThread { finishJob(friendly(e, "Could not turn that audio into text. Please try again.")) }
            }
        }.start()
    }

    private fun transcribeFileAsync(wav: File) {
        if (!startJob("Transcribing recording…")) return
        Thread {
            try {
                val token = Prefs.sp(this).getString("hf_token", null)
                val text = VoiceTranslator.transcribeWav(wav, token, { jobCancelled.get() }) { msg ->
                    runOnUiThread { statusLine.text = msg }
                }
                runOnUiThread {
                    inputBox.setText(text)
                    finishJob("Transcribed! Translating now…")
                    runTranslateAndSpeak()
                }
            } catch (_: VoiceTranslator.Cancelled) {
                runOnUiThread { finishJob("Cancelled.") }
            } catch (e: Exception) {
                runOnUiThread { finishJob(friendly(e, "Could not turn that audio into text. Please try again.")) }
            }
        }.start()
    }

    private fun runTranslateAndSpeak() {
        val rawText = inputBox.text?.toString()?.trim() ?: ""
        if (rawText.isEmpty()) {
            Toast.makeText(this, "Speak, pick a voice note, or type text first.", Toast.LENGTH_SHORT).show()
            return
        }
        val src = sourceSpinner.selectedItem as VoiceTranslator.Lang
        val dst = targetSpinner.selectedItem as VoiceTranslator.Lang
        if (!startJob("Translating to ${dst.name}…")) return

        Thread {
            try {
                val tr = VoiceTranslator.translateText(rawText, src.code, dst.code) { jobCancelled.get() }
                if (jobCancelled.get()) throw VoiceTranslator.Cancelled()
                runOnUiThread { outputBox.setText(tr.translatedText) }

                val outDir = FilesProvider.dir(this)
                val ts = System.currentTimeMillis()
                val token = Prefs.sp(this).getString("hf_token", null)
                val choice = voiceChoices.getOrNull(voiceSpinner.selectedItemPosition)
                val sample = choice?.second

                var finalFile: File
                var note: String
                if (sample != null && VoiceTranslator.cloneSupports(dst)) {
                    try {
                        finalFile = VoiceTranslator.speakCloned(
                            tr.translatedText, dst, sample, File(outDir, "voice_note_${dst.code}_$ts.wav"), token,
                            { jobCancelled.get() }, { msg -> runOnUiThread { statusLine.text = msg } }
                        )
                        note = "Voice note ready in the saved voice!"
                    } catch (e: VoiceTranslator.Cancelled) {
                        throw e
                    } catch (_: Exception) {
                        if (jobCancelled.get()) throw VoiceTranslator.Cancelled()
                        runOnUiThread { statusLine.text = "Saved voice server is busy, using a natural voice…" }
                        val r = VoiceTranslator.makeVoiceNote(tr.translatedText, dst, File(outDir, "voice_note_${dst.code}_$ts"), token,
                            { jobCancelled.get() }, { msg -> runOnUiThread { statusLine.text = msg } }, presetVoice("preset_woman", R.raw.preset_woman))
                        finalFile = r.file
                        note = "The saved voice server was busy, so a natural voice was used."
                    }
                } else {
                    try {
                        val r = VoiceTranslator.makeVoiceNote(
                            text = tr.translatedText, lang = dst, outBase = File(outDir, "voice_note_${dst.code}_$ts"), token = token,
                            cancelled = { jobCancelled.get() }, status = { msg -> runOnUiThread { statusLine.text = msg } },
                            neuralBackupSample = presetVoice("preset_woman", R.raw.preset_woman)
                        )
                        finalFile = r.file
                        note = r.note
                        if (sample != null) note += " (Saved voices can't speak ${dst.name} yet.)"
                    } catch (e: VoiceTranslator.Cancelled) {
                        throw e
                    } catch (_: Exception) {
                        if (jobCancelled.get()) throw VoiceTranslator.Cancelled()
                        runOnUiThread { statusLine.text = "Online voices are busy, trying the phone's voice for ${dst.name}…" }
                        val wavOut = File(outDir, "voice_note_${dst.code}_$ts.wav")
                        if (synthesizeWithAndroidTts(tr.translatedText, dst.code, wavOut)) {
                            finalFile = wavOut
                            note = "Voice note ready, but the natural voice servers were busy, so the phone's basic voice was used."
                        } else {
                            throw VoiceTranslator.UserError("The natural voice servers are busy right now. Your translation is shown above. Please try the voice note again in a minute.")
                        }
                    }
                }

                lastAudioFile = finalFile
                Clips.writeScript(this, finalFile, tr.translatedText)
                runOnUiThread { finishJob(note) }
            } catch (_: VoiceTranslator.Cancelled) {
                runOnUiThread { finishJob("Cancelled.") }
            } catch (e: Exception) {
                runOnUiThread { finishJob(friendly(e, "Something went wrong. Please try again.")) }
            }
        }.start()
    }

    private fun synthesizeWithAndroidTts(text: String, langCode: String, outFile: File): Boolean {
        val initLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        var ready = false
        var ok = false
        var tts: TextToSpeech? = null
        try {
            tts = TextToSpeech(applicationContext) { st ->
                ready = (st == TextToSpeech.SUCCESS)
                initLatch.countDown()
            }
            if (!initLatch.await(6, TimeUnit.SECONDS) || !ready) return false
            val loc = Locale.forLanguageTag(langCode)
            val avail = tts.isLanguageAvailable(loc)
            if (avail < TextToSpeech.LANG_AVAILABLE) return false
            tts.language = loc
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { ok = true; doneLatch.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { doneLatch.countDown() }
            })
            val r = tts.synthesizeToFile(text, Bundle(), outFile, "di_tr_${System.currentTimeMillis()}")
            if (r != TextToSpeech.SUCCESS) return false
            doneLatch.await(20, TimeUnit.SECONDS)
            return ok && outFile.exists() && outFile.length() > 500
        } catch (_: Exception) {
            return false
        } finally {
            try { tts?.shutdown() } catch (_: Exception) {}
        }
    }

    private fun friendly(e: Exception, fallback: String): String = when (e) {
        is VoiceTranslator.UserError -> e.message ?: fallback
        is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException -> "No internet connection or the server is slow. Check your internet and try again."
        else -> fallback
    }

    private fun refreshVoiceChoices() {
        val list = arrayListOf<Pair<String, File?>>("Natural voice" to null)
        list.add("Woman (preset)" to presetVoice("preset_woman", R.raw.preset_woman))
        list.add("Man (preset)" to presetVoice("preset_man", R.raw.preset_man))
        File(filesDir, "voices").listFiles()?.sortedBy { it.lastModified() }?.forEach { list.add(it.nameWithoutExtension to it) }
        voiceChoices = list
        voiceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, list.map { it.first })
    }

    private fun presetVoice(name: String, res: Int): File {
        val f = File(filesDir, "$name.m4a")
        if (!f.exists()) resources.openRawResource(res).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    override fun onResume() {
        super.onResume()
        if (::voiceSpinner.isInitialized) refreshVoiceChoices()
    }

    private fun showLoaded(f: File, verb: String) {
        loadedAudio = f
        val secs = VoiceTranslator.wavSeconds(f)
        loadedBadge.text = "$verb " + String.format(Locale.US, "%.1f", secs) + "s"
        loadedRowRef?.visibility = View.VISIBLE
    }

    private fun toggleInputPlay() {
        if (inputPlayer != null) {
            try { inputPlayer?.stop() } catch (_: Exception) {}
            try { inputPlayer?.release() } catch (_: Exception) {}
            inputPlayer = null
            playInputBtn.text = "Play recording"
            return
        }
        val f = loadedAudio ?: return
        try {
            inputPlayer = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                setOnCompletionListener { toggleInputPlay() }
                prepare()
                start()
            }
            playInputBtn.text = "Stop"
        } catch (_: Exception) {
            inputPlayer = null
            Toast.makeText(this, "Could not play that recording.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startJob(msg: String): Boolean {
        if (!busy.compareAndSet(false, true)) {
            Toast.makeText(this, "Still working — tap Cancel first.", Toast.LENGTH_SHORT).show()
            return false
        }
        jobCancelled.set(false)
        translateBtn.isEnabled = false
        cancelBtn.visibility = View.VISIBLE
        statusLine.text = msg
        return true
    }

    private fun finishJob(msg: String) {
        busy.set(false)
        translateBtn.isEnabled = true
        cancelBtn.visibility = View.GONE
        statusLine.text = msg
    }

    private fun cancelCurrentJob() {
        jobCancelled.set(true)
        statusLine.text = "Cancelling…"
    }

    private fun togglePlay() {
        if (player != null) { stopPlayer(); return }
        val f = lastAudioFile
        if (f == null || !f.exists()) {
            Toast.makeText(this, "Make a voice note first.", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            player = MediaPlayer().apply {
                setDataSource(f.absolutePath)
                setOnCompletionListener { stopPlayer() }
                prepare()
                start()
            }
            playBtn.text = "Stop"
        } catch (e: Exception) {
            stopPlayer()
            Toast.makeText(this, "Could not play audio: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopPlayer() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        playBtn.text = "Play"
    }

    private fun shareVoiceNote() {
        val f = lastAudioFile
        if (f == null || !f.exists()) {
            Toast.makeText(this, "Make a voice note first.", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FilesProvider.uri(this, f)
        val mime = FilesProvider.mime(f.name)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = if (mime.startsWith("audio/")) "audio/*" else mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(contentResolver, f.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, "Send voice note"))
    }

    private fun copyTranslatedText() {
        val text = outputBox.text?.toString()?.trim() ?: ""
        if (text.isEmpty()) {
            Toast.makeText(this, "Nothing to copy yet.", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Translated text", text))
        Toast.makeText(this, "Copied!", Toast.LENGTH_SHORT).show()
    }

    private fun saveToIslandClips() {
        val f = lastAudioFile
        if (f == null || !f.exists()) {
            Toast.makeText(this, "Make a voice note first.", Toast.LENGTH_SHORT).show()
            return
        }
        val txt = outputBox.text?.toString()?.trim() ?: ""
        if (txt.isNotEmpty()) Clips.writeScript(this, f, txt)
        Clips.keepLocalCopy(this, f)
        Toast.makeText(this, "Saved to Island clips!", Toast.LENGTH_SHORT).show()
    }

    private fun card(parent: LinearLayout, title: String, fill: (LinearLayout) -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), 0xFFFAD3E5.toInt())
            }
            elevation = dp(2).toFloat()
        }
        c.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTextColor(T_INK)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })
        fill(c)
        parent.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
    }

    private fun pillButton(label: String, outline: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 14f
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setTextColor(if (outline) T_PINK_DARK else Color.WHITE)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        val bg = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            if (outline) { setColor(Color.WHITE); setStroke(dp(1), T_PINK) } else setColor(T_PINK)
        }
        background = RippleDrawable(ColorStateList.valueOf(T_PINK_SOFT), bg, null)
        setOnClickListener { onClick() }
    }
}
