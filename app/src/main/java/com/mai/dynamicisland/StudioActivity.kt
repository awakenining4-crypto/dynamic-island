package com.mai.dynamicisland

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.File

private const val PINK = 0xFFFF2D8A.toInt()
private const val PINK_DARK = 0xFFC2185B.toInt()
private const val PINK_SOFT = 0xFFFFE3EF.toInt()
private const val INK = 0xFF2B0A1C.toInt()
private const val MUTED = 0xFF8A5A73.toInt()

/** Voice & video studio: clone a voice, make it read a script, change a video's voice and background. */
class StudioActivity : Activity() {
    private val REQ_VOICE = 11; private val REQ_VIDEO = 12; private val REQ_PHOTO = 13; private val REQ_PERM = 14
    private val d by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()
    private lateinit var root: LinearLayout
    private val prefs by lazy { Prefs.sp(this) }
    private val voicesDir by lazy { File(filesDir, "voices").apply { mkdirs() } }
    private val work by lazy { File(cacheDir, "work").apply { mkdirs() } }

    private lateinit var voiceGroup: RadioGroup
    private lateinit var script: EditText
    private lateinit var speakStatus: TextView
    private lateinit var speakBar: ProgressBar
    private lateinit var speakActions: LinearLayout
    private lateinit var videoName: TextView
    private lateinit var cbVoice: CheckBox
    private lateinit var cbBg: CheckBox
    private lateinit var bgRow: LinearLayout
    private lateinit var videoStatus: TextView
    private lateinit var videoBar: ProgressBar
    private lateinit var videoActions: LinearLayout
    private lateinit var tokenBox: EditText

    private var videoUri: Uri? = null
    private var bgChoice = "bg_living"   // resource name or "photo"
    private var photoBmp: Bitmap? = null
    private var speechFile: File? = null
    private var videoFile: File? = null
    private var player: MediaPlayer? = null
    private var busy = false
    private lateinit var speakCancel: TextView
    private lateinit var videoCancel: TextView
    private var videoJob: VideoJob? = null
    private var pendingSave: Pair<File, Boolean>? = null

    private val backgrounds = listOf("bg_living" to "Living room", "bg_bedroom" to "Bedroom", "bg_kitchen" to "Kitchen", "bg_villa" to "Villa")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = ScrollView(this).apply { setBackgroundColor(0xFFFFF3F8.toInt()); fitsSystemWindows = true; isVerticalScrollBarEnabled = false }
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(28)) }
        scroll.addView(root); setContentView(scroll)
        build()
    }

    override fun onDestroy() { Voice.cancel(); videoJob?.cancelled = true; player?.release(); super.onDestroy() }

    private fun build() {
        root.addView(TextView(this).apply { text = "Voice & Video Studio"; textSize = 26f; setTextColor(INK); typeface = Typeface.create("sans-serif-medium", Typeface.BOLD) })
        root.addView(TextView(this).apply { text = "Clone a voice, make it talk, change a video"; textSize = 15f; setTextColor(PINK_DARK); setPadding(0, dp(2), 0, dp(12)) })
        root.addView(TextView(this).apply {
            text = "⚠ Only use your own voice or one you have permission for."
            textSize = 14f; setTextColor(PINK_DARK); typeface = Typeface.DEFAULT_BOLD; setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply { setColor(PINK_SOFT); cornerRadius = dp(16).toFloat() }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })

        card("1. Pick a voice") { c ->
            c.addView(hint("Clone from any video or audio: 10–20 seconds of one person talking clearly, no music, works best."))
            c.addView(pillButton("＋ Clone a voice from a video or audio") { pick(REQ_VOICE, "video/*", arrayOf("video/*", "audio/*")) })
            voiceGroup = RadioGroup(this).apply { setPadding(0, dp(8), 0, 0) }
            c.addView(voiceGroup)
            c.addView(hint("Hold a cloned voice to delete it."))
            refreshVoices()
        }

        card("2. Make it talk") { c ->
            script = EditText(this).apply {
                hint = "Type what the voice should say…"; minLines = 3; gravity = Gravity.TOP; textSize = 15f; setTextColor(INK)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                background = GradientDrawable().apply { setColor(0xFFFFF8FB.toInt()); cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0xFFFFC2DC.toInt()) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setText(prefs.getString("studio_script", ""))
            }
            c.addView(script)
            c.addView(pillButton("🎙 Speak it in this voice") { speak() })
            speakBar = bar(); c.addView(speakBar)
            speakCancel = pillButton("Cancel", outline = true) { Voice.cancel() }; speakCancel.visibility = View.GONE; c.addView(speakCancel)
            speakStatus = hint(""); c.addView(speakStatus)
            speakActions = actionRow({ speechFile?.let { play(it) } }, { speechFile?.let { save(it, false) } }, { speechFile?.let { share(it) } })
            c.addView(speakActions)
        }

        card("3. Change a video") { c ->
            c.addView(pillButton("🎬 Pick a video", outline = true) { pick(REQ_VIDEO, "video/*", null) })
            videoName = hint("No video picked yet"); c.addView(videoName)
            cbVoice = check("Change the voice to the one picked in step 1"); c.addView(cbVoice)
            cbBg = check("Change the background"); c.addView(cbBg)
            bgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            c.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bgRow); setPadding(0, dp(6), 0, dp(4)) })
            refreshBackgrounds()
            c.addView(hint("Background works best with one person, filmed from the waist up. Long videos take a while on older phones."))
            c.addView(pillButton("✨ Make new video") { makeVideo() })
            videoBar = bar(); c.addView(videoBar)
            videoCancel = pillButton("Cancel", outline = true) { Voice.cancel(); videoJob?.cancelled = true }; videoCancel.visibility = View.GONE; c.addView(videoCancel)
            videoStatus = hint(""); c.addView(videoStatus)
            videoActions = actionRow({ videoFile?.let { openFile(it) } }, { videoFile?.let { save(it, true) } }, { videoFile?.let { share(it) } })
            c.addView(videoActions)
        }

        card("Faster voice (optional)") { c ->
            c.addView(hint("The app works without this. If the free servers are busy, a free Hugging Face token (huggingface.co → Settings → Access Tokens) gives you more fast turns. No card needed."))
            tokenBox = EditText(this).apply {
                hint = "hf_… (optional)"; textSize = 14f; setSingleLine(); setTextColor(INK)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setText(prefs.getString("hf_token", ""))
            }
            c.addView(tokenBox)
        }
        root.addView(hint("Voices are made on free public servers (Hugging Face). Your clips are sent there to be processed.").apply { gravity = Gravity.CENTER })
    }

    // ---------- voices ----------
    private data class VoiceItem(val key: String, val label: String, val file: () -> File)

    private fun voices(): List<VoiceItem> {
        val list = arrayListOf(
            VoiceItem("preset_woman", "Woman (preset)") { preset("preset_woman", R.raw.preset_woman) },
            VoiceItem("preset_man", "Man (preset)") { preset("preset_man", R.raw.preset_man) })
        voicesDir.listFiles()?.sortedBy { it.lastModified() }?.forEach { f -> list.add(VoiceItem("file:" + f.name, f.nameWithoutExtension) { f }) }
        return list
    }

    private fun preset(name: String, res: Int): File {
        val f = File(filesDir, "$name.m4a")
        if (!f.exists()) resources.openRawResource(res).use { i -> f.outputStream().use { i.copyTo(it) } }
        return f
    }

    private fun selectedVoice(): VoiceItem {
        val v = voices(); val k = prefs.getString("studio_voice", null)
        return v.firstOrNull { it.key == k } ?: v.last()
    }

    private fun refreshVoices() {
        voiceGroup.removeAllViews()
        val sel = selectedVoice().key
        voices().forEach { v ->
            val rb = RadioButton(this).apply {
                text = v.label; textSize = 15f; setTextColor(INK); id = View.generateViewId()
                buttonTintList = ColorStateList.valueOf(PINK); isChecked = v.key == sel
                setOnClickListener { prefs.edit().putString("studio_voice", v.key).apply() }
                if (v.key.startsWith("file:")) setOnLongClickListener {
                    AlertDialog.Builder(this@StudioActivity).setMessage("Delete the voice \"${v.label}\"?")
                        .setPositiveButton("Delete") { _, _ -> v.file().delete(); refreshVoices() }.setNegativeButton("Cancel", null).show(); true
                }
            }
            voiceGroup.addView(rb)
        }
    }

    private fun addVoice(uri: Uri) {
        val box = EditText(this).apply { setText("Voice ${voicesDir.listFiles()?.size?.plus(1) ?: 1}"); setSingleLine(); selectAll() }
        AlertDialog.Builder(this).setTitle("Name this voice").setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val name = box.text.toString().trim().replace(Regex("[^\\p{L}\\p{N} _-]"), "").ifEmpty { "Voice" }.take(30)
                toast("Getting the voice from the file…")
                Thread {
                    try {
                        voicesDir.listFiles()?.filter { it.nameWithoutExtension == name }?.forEach { it.delete() }
                        val f = Media.extractAudio(this, uri, 20_000_000L, File(voicesDir, name))
                        prefs.edit().putString("studio_voice", "file:" + f.name).apply()
                        runOnUiThread { refreshVoices(); toast("Voice \"$name\" saved 💗") }
                    } catch (e: Exception) { runOnUiThread { toast(e.message ?: "Couldn't read that file") } }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }

    // ---------- speak ----------
    private fun token() = tokenBox.text.toString().trim().also { prefs.edit().putString("hf_token", it).apply() }.ifEmpty { null }

    private fun speak() {
        if (busy) { toast("Please wait, still working…"); return }
        val text = script.text.toString().trim()
        if (text.isEmpty()) { toast("Type a script first"); return }
        prefs.edit().putString("studio_script", text).apply()
        val voice = selectedVoice(); val tok = token()
        Voice.begin()
        setBusy(true, speakBar, speakStatus, speakActions, speakCancel, "Starting… (free servers can take 1–3 minutes)")
        Thread {
            try {
                val pcm = Voice.speak(text, voice.file(), tok, work) { s -> runOnUiThread { speakStatus.text = s } }
                val out = File(FilesProvider.dir(this), "voice_${System.currentTimeMillis()}.wav")
                pcm.writeWav(out)
                Clips.writeScript(this, out, text)
                speechFile = out
                runOnUiThread { setBusy(false, speakBar, speakStatus, speakActions, speakCancel, "Done! Tap Play 💗"); speakActions.visibility = View.VISIBLE; play(out) }
            } catch (e: Exception) {
                runOnUiThread { setBusy(false, speakBar, speakStatus, speakActions, speakCancel, if (e is Voice.Cancelled) "Cancelled." else (e.message ?: "Something went wrong")) }
            }
        }.start()
    }

    // ---------- video ----------
    private fun refreshBackgrounds() {
        bgRow.removeAllViews()
        val items = backgrounds.map { it.first } + "photo"
        items.forEach { key ->
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (key == "photo") {
                    if (photoBmp != null) setImageBitmap(photoBmp) else { setImageDrawable(null); setBackgroundColor(PINK_SOFT) }
                } else setImageBitmap(BitmapFactory.decodeResource(resources, resId(key), BitmapFactory.Options().apply { inSampleSize = 8 }))
                setPadding(dp(3), dp(3), dp(3), dp(3))
                background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(PINK_SOFT); if (key == bgChoice) setStroke(dp(3), PINK) }
                clipToOutline = true
                setOnClickListener {
                    if (key == "photo") pick(REQ_PHOTO, "image/*", null) else { bgChoice = key; cbBg.isChecked = true; refreshBackgrounds() }
                }
            }
            col.addView(iv, LinearLayout.LayoutParams(dp(72), dp(110)))
            col.addView(TextView(this).apply {
                text = if (key == "photo") (if (photoBmp == null) "＋ My photo" else "My photo") else backgrounds.first { it.first == key }.second
                textSize = 12f; setTextColor(if (key == bgChoice) PINK_DARK else MUTED); gravity = Gravity.CENTER
            })
            bgRow.addView(col, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) })
        }
    }

    private fun resId(name: String) = resources.getIdentifier(name, "drawable", packageName)

    private fun backgroundBitmap(): Bitmap? {
        if (!cbBg.isChecked) return null
        if (bgChoice == "photo") return photoBmp
        return BitmapFactory.decodeResource(resources, resId(bgChoice))
    }

    private fun makeVideo() {
        if (busy) { toast("Please wait, still working…"); return }
        val uri = videoUri ?: run { toast("Pick a video first"); return }
        if (!cbVoice.isChecked && !cbBg.isChecked) { toast("Tick what to change: voice, background or both"); return }
        val voice = if (cbVoice.isChecked) selectedVoice() else null
        val bg = backgroundBitmap()
        val tok = token()
        Voice.begin()
        setBusy(true, videoBar, videoStatus, videoActions, videoCancel, "Starting…")
        Thread {
            try {
                val status: (String) -> Unit = { s -> runOnUiThread { videoStatus.text = s } }
                var pcm: Pcm? = null
                if (voice != null) {
                    status("Getting the sound from the video…")
                    val src = Media.extractAudio(this, uri, 10 * 60_000_000L, File(work, "src_${System.currentTimeMillis()}"))
                    pcm = Voice.convert(src, voice.file(), tok, work, status)
                    src.delete()
                }
                val out = File(FilesProvider.dir(this), "video_${System.currentTimeMillis()}.mp4")
                val job = VideoJob(this, uri, status); videoJob = job; job.run(pcm, bg, out)
                videoFile = out
                val where = saveNow(out, true)
                runOnUiThread {
                    setBusy(false, videoBar, videoStatus, videoActions, videoCancel, if (where != null) "Done! Saved to $where 💗" else "Done! Tap Save to keep it 💗")
                    videoActions.visibility = View.VISIBLE
                }
            } catch (e: Throwable) {
                runOnUiThread { setBusy(false, videoBar, videoStatus, videoActions, videoCancel, if (e.message == "Cancelled") "Cancelled." else (e.message ?: "Something went wrong")) }
            }
        }.start()
    }

    // ---------- picking ----------
    private fun pick(req: Int, type: String, types: Array<String>?) {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType(type).addCategory(Intent.CATEGORY_OPENABLE)
        if (types != null) { i.type = "*/*"; i.putExtra(Intent.EXTRA_MIME_TYPES, types) }
        try { startActivityForResult(Intent.createChooser(i, "Choose a file"), req) } catch (_: Exception) { toast("No file picker found") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQ_VOICE -> addVoice(uri)
            REQ_VIDEO -> { videoUri = uri; videoName.text = "🎬 " + displayName(uri) }
            REQ_PHOTO -> Thread {
                try {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                    var s = 1; while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 900) s *= 2
                    val b = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = s }) }
                    runOnUiThread { if (b != null) { photoBmp = b; bgChoice = "photo"; cbBg.isChecked = true; refreshBackgrounds() } else toast("Couldn't open that photo") }
                } catch (e: Exception) { runOnUiThread { toast("Couldn't open that photo") } }
            }.start()
        }
    }

    private fun displayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "Video picked"
    } catch (_: Exception) { "Video picked" }

    // ---------- play / save / share ----------
    private fun play(f: File) {
        try { player?.release(); player = MediaPlayer().apply { setDataSource(f.path); prepare(); start() } } catch (e: Exception) { toast("Can't play it") }
    }

    private fun openFile(f: File) {
        try { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(FilesProvider.uri(this, f), FilesProvider.mime(f.name)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
        catch (_: Exception) { toast("No video player found") }
    }

    private fun share(f: File) {
        val i = Intent(Intent.ACTION_SEND).setType(FilesProvider.mime(f.name)).putExtra(Intent.EXTRA_STREAM, FilesProvider.uri(this, f)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Share"))
    }

    private fun save(f: File, video: Boolean) {
        val where = saveNow(f, video)
        if (where != null) toast("Saved to $where")
    }

    /** Saves to Movies/Dynamic Island or Music/Dynamic Island. Returns where, or null if permission is being asked. */
    private fun saveNow(f: File, video: Boolean): String? {
        val folder = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC
        val where = "$folder/Dynamic Island"
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, f.name); put(MediaStore.MediaColumns.MIME_TYPE, FilesProvider.mime(f.name))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, where)
                }
                val col = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                val u = contentResolver.insert(col, v) ?: throw Exception()
                contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o) } }
            } else {
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    pendingSave = f to video
                    runOnUiThread { requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_PERM) }
                    return null
                }
                val dir = File(Environment.getExternalStoragePublicDirectory(folder), "Dynamic Island").apply { mkdirs() }
                val dst = File(dir, f.name); f.copyTo(dst, overwrite = true)
                MediaScannerConnection.scanFile(this, arrayOf(dst.path), null, null)
            }
            if (!video) Clips.keepLocalCopy(this, f)
            return where
        } catch (e: Exception) { runOnUiThread { toast("Couldn't save. Use Share instead.") }; return null }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_PERM && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) pendingSave?.let { (f, v) -> save(f, v) }
        pendingSave = null
    }

    // ---------- UI helpers ----------
    private fun setBusy(on: Boolean, bar: ProgressBar, status: TextView, actions: View, cancel: TextView, msg: String) {
        busy = on; bar.visibility = if (on) View.VISIBLE else View.GONE; status.text = msg
        cancel.visibility = if (on) View.VISIBLE else View.GONE
        if (on) actions.visibility = View.GONE
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun card(title: String, body: (LinearLayout) -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(22).toFloat(); setStroke(dp(1), 0xFFFFD6E8.toInt()) }
            elevation = dp(1).toFloat()
        }
        c.addView(TextView(this).apply { text = title; textSize = 17f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(8)) })
        body(c)
        root.addView(c, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
    }

    private fun hint(s: String) = TextView(this).apply { text = s; textSize = 13f; setTextColor(MUTED); setPadding(0, dp(4), 0, dp(4)) }

    private fun check(s: String) = CheckBox(this).apply { text = s; textSize = 14.5f; setTextColor(INK); buttonTintList = ColorStateList.valueOf(PINK) }

    private fun bar() = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        isIndeterminate = true; visibility = View.GONE; indeterminateTintList = ColorStateList.valueOf(PINK)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) }
    }

    private fun actionRow(onPlay: () -> Unit, onSave: () -> Unit, onShare: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; visibility = View.GONE
        listOf("▶ Play" to onPlay, "⬇ Save" to onSave, "↗ Share" to onShare).forEachIndexed { i, (t, f) ->
            addView(pillButton(t, outline = true, onClick = f), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i < 2) rightMargin = dp(6); topMargin = dp(6) })
        }
    }

    private fun pillButton(label: String, outline: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label; gravity = Gravity.CENTER; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(14), dp(11), dp(14), dp(11))
        setTextColor(if (outline) PINK_DARK else Color.WHITE)
        background = if (outline) RippleDrawable(ColorStateList.valueOf(0x33FF2D8A), GradientDrawable().apply { setColor(PINK_SOFT); cornerRadius = dp(24).toFloat() }, null)
        else RippleDrawable(ColorStateList.valueOf(0x55FFFFFF), GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFFFF5FA8.toInt(), PINK)).apply { cornerRadius = dp(24).toFloat() }, null)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) }
    }
}
