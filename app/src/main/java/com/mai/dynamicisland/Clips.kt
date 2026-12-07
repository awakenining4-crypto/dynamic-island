package com.mai.dynamicisland

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saved studio voice clips, played through the loudspeaker (including during a speaker call). */
object Clips {
    data class Clip(val name: String, val label: String, val file: File?, val uri: Uri?, val modified: Long)

    const val FOLDER = "Dynamic Island"
    @Volatile var playingName: String? = null; private set
    val playing get() = playingName != null

    private var player: MediaPlayer? = null
    private var restored: Runnable? = null

    fun localDir(ctx: Context) = File(ctx.filesDir, "saved_clips").apply { mkdirs() }

    fun keepLocalCopy(ctx: Context, f: File) {
        try { f.copyTo(File(localDir(ctx), f.name), overwrite = true) } catch (_: Exception) {}
        val side = File(f.parentFile, f.nameWithoutExtension + ".txt")
        if (side.exists()) try { side.copyTo(File(localDir(ctx), side.name), overwrite = true) } catch (_: Exception) {}
    }

    fun writeScript(ctx: Context, f: File, script: String) {
        val text = script.trim()
        if (text.isEmpty()) return
        try { File(f.parentFile, f.nameWithoutExtension + ".txt").writeText(text) } catch (_: Exception) {}
        try { File(localDir(ctx), f.nameWithoutExtension + ".txt").writeText(text) } catch (_: Exception) {}
    }

    fun scriptFor(ctx: Context, name: String): String? {
        val base = name.substringBeforeLast('.') + ".txt"
        val files = listOf(File(localDir(ctx), base), File(FilesProvider.dir(ctx), base))
        return files.firstOrNull { it.exists() }?.readText()?.trim()?.ifEmpty { null }
    }

    fun label(name: String, script: String? = null): String {
        val words = script?.trim()?.replace(Regex("\\s+"), " ")?.let { if (it.length > 42) it.take(40).trimEnd() + "…" else it }
        if (!words.isNullOrBlank()) return words
        val base = name.substringBeforeLast('.')
        val m = Regex("^voice_(\\d+)$").find(base)
        if (m != null) {
            val n = m.groupValues[1].toLong()
            val ms = if (n < 10_000_000_000L) n * 1000 else n
            return SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(Date(ms))
        }
        return base.replace('_', ' ')
    }

    fun list(ctx: Context): List<Clip> {
        val out = LinkedHashMap<String, Clip>()
        fun add(name: String, file: File?, uri: Uri?, modified: Long) {
            if (name.endsWith(".mp4", true)) return
            if (!name.endsWith(".wav", true) && !name.endsWith(".m4a", true) && !name.endsWith(".mp3", true) && !name.endsWith(".aac", true) && !name.endsWith(".ogg", true)) return
            val old = out[name]
            if (old == null || modified >= old.modified) out[name] = Clip(name, label(name, scriptFor(ctx, name)), file, uri, modified)
        }
        localDir(ctx).listFiles()?.forEach { add(it.name, it, null, it.lastModified()) }
        FilesProvider.dir(ctx).listFiles()?.forEach { add(it.name, it, null, it.lastModified()) }
        try {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), FOLDER)
            dir.listFiles()?.forEach { add(it.name, it, Uri.fromFile(it), it.lastModified()) }
        } catch (_: Exception) {}
        try {
            val proj = mutableListOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT < 29) proj.add(MediaStore.MediaColumns.DATA)
            val sel: String; val args: Array<String>
            if (Build.VERSION.SDK_INT >= 29) {
                sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                args = arrayOf("%$FOLDER%")
            } else {
                sel = "${MediaStore.MediaColumns.DATA} LIKE ?"
                args = arrayOf("%/Music/$FOLDER/%")
            }
            ctx.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj.toTypedArray(), sel, args, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val iMod = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                val iData = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                while (c.moveToNext()) {
                    val name = c.getString(iName) ?: continue
                    val uri = Uri.withAppendedPath(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, c.getLong(iId).toString())
                    val file = if (iData >= 0) c.getString(iData)?.let { File(it) } else null
                    val mod = if (iMod >= 0) c.getLong(iMod) * 1000 else 0L
                    add(name, file?.takeIf { it.exists() }, uri, mod)
                }
            }
        } catch (_: Exception) {}
        return out.values.sortedByDescending { it.modified }
    }

    /** Voice-call stream during a call (music is often muted); otherwise music. */
    fun streamForMode(mode: Int) = when (mode) {
        AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
        else -> AudioManager.STREAM_MUSIC
    }

    fun play(ctx: Context, clip: Clip, onDone: () -> Unit) {
        stop()
        val app = ctx.applicationContext
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val inCall = am.mode == AudioManager.MODE_IN_CALL || am.mode == AudioManager.MODE_IN_COMMUNICATION
        val stream = streamForMode(am.mode)
        val prevVol = try { am.getStreamVolume(stream) } catch (_: Exception) { -1 }
        val max = try { am.getStreamMaxVolume(stream) } catch (_: Exception) { 0 }
        val prevSpeaker = try { am.isSpeakerphoneOn } catch (_: Exception) { true }
        restored = Runnable {
            try { if (prevVol >= 0) am.setStreamVolume(stream, prevVol, 0) } catch (_: Exception) {}
            try { if (inCall) am.isSpeakerphoneOn = prevSpeaker } catch (_: Exception) {}
        }
        try {
            if (max > 0) am.setStreamVolume(stream, max, 0)
            if (inCall) am.isSpeakerphoneOn = true
        } catch (_: Exception) {}
        val mp = MediaPlayer()
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                val usage = if (stream == AudioManager.STREAM_VOICE_CALL) AudioAttributes.USAGE_VOICE_COMMUNICATION
                else AudioAttributes.USAGE_MEDIA
                mp.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .setLegacyStreamType(stream)
                    .build())
            } else {
                @Suppress("DEPRECATION")
                mp.setAudioStreamType(stream)
            }
            when {
                clip.file != null && clip.file.exists() -> mp.setDataSource(clip.file.path)
                clip.uri != null -> mp.setDataSource(app, clip.uri)
                else -> throw Exception("missing")
            }
            mp.setVolume(1f, 1f)
            mp.setOnCompletionListener { stop(); onDone() }
            mp.setOnErrorListener { _, _, _ -> stop(); onDone(); true }
            mp.prepare()
            player = mp
            playingName = clip.name
            mp.start()
        } catch (t: Exception) {
            try { mp.release() } catch (_: Exception) {}
            player = null; playingName = null
            restored?.run(); restored = null
            throw t
        }
    }

    fun stop() {
        playingName = null
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
        restored?.run(); restored = null
    }
}
