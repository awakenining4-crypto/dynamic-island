package com.mai.dynamicisland

import android.content.Context
import android.media.*
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Mono 16-bit PCM in memory. */
class Pcm(val rate: Int, val data: ShortArray) {
    val durationUs get() = data.size * 1_000_000L / rate

    fun resample(to: Int): Pcm {
        if (to == rate || data.isEmpty()) return this
        val n = (data.size.toLong() * to / rate).toInt()
        val out = ShortArray(n)
        val step = rate.toDouble() / to
        for (i in 0 until n) {
            val p = i * step; val a = p.toInt(); val f = p - a
            val s0 = data[a.coerceAtMost(data.size - 1)]; val s1 = data[(a + 1).coerceAtMost(data.size - 1)]
            out[i] = (s0 + (s1 - s0) * f).toInt().toShort()
        }
        return Pcm(to, out)
    }

    fun writeWav(f: File): File {
        val bb = ByteBuffer.allocate(44 + data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()).putInt(36 + data.size * 2).put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        bb.put("data".toByteArray()).putInt(data.size * 2)
        for (s in data) bb.putShort(s)
        f.writeBytes(bb.array()); return f
    }

    companion object {
        fun concat(parts: List<Pcm>, gapMs: Int): Pcm {
            val rate = parts.first().rate
            val rs = parts.map { it.resample(rate) }
            val gap = rate * gapMs / 1000
            val out = ShortArray(rs.sumOf { it.data.size } + gap * (rs.size - 1))
            var o = 0
            rs.forEachIndexed { i, p -> System.arraycopy(p.data, 0, out, o, p.data.size); o += p.data.size + if (i < rs.size - 1) gap else 0 }
            return Pcm(rate, out)
        }

        /**
         * Joins spoken pieces naturally: trims long silence at the edges of each piece (keeps a short
         * natural tail), fades each edge over 8 ms so there are no clicks, and leaves a short breath
         * pause (~240 ms) between pieces.
         */
        fun joinNatural(parts: List<Pcm>, pauseMs: Int = 240): Pcm {
            val good = parts.filter { it.data.isNotEmpty() }
            if (good.isEmpty()) return Pcm(24000, ShortArray(0))
            val rate = good.first().rate
            val trimmed = good.map { trimEdges(it.resample(rate)) }
            val pause = rate * pauseMs / 1000
            val out = ShortArray(trimmed.sumOf { it.data.size } + pause * (trimmed.size - 1))
            var o = 0
            trimmed.forEachIndexed { i, p ->
                System.arraycopy(p.data, 0, out, o, p.data.size); o += p.data.size
                if (i < trimmed.size - 1) o += pause
            }
            return Pcm(rate, out)
        }

        private fun trimEdges(p: Pcm): Pcm {
            val d = p.data
            if (d.isEmpty()) return p
            var peak = 0
            for (s in d) { val a = kotlin.math.abs(s.toInt()); if (a > peak) peak = a }
            val thr = maxOf(250, peak / 40)
            var s0 = 0
            while (s0 < d.size && kotlin.math.abs(d[s0].toInt()) < thr) s0++
            var e0 = d.size
            while (e0 > s0 && kotlin.math.abs(d[e0 - 1].toInt()) < thr) e0--
            if (s0 >= e0) return p
            val keepBefore = p.rate * 40 / 1000
            val keepAfter = p.rate * 120 / 1000
            val a = (s0 - keepBefore).coerceAtLeast(0)
            val b = (e0 + keepAfter).coerceAtMost(d.size)
            val out = d.copyOfRange(a, b)
            val fade = (p.rate * 8 / 1000).coerceAtMost(out.size / 2)
            for (i in 0 until fade) {
                val g = i.toFloat() / fade
                out[i] = (out[i] * g).toInt().toShort()
                out[out.size - 1 - i] = (out[out.size - 1 - i] * g).toInt().toShort()
            }
            return Pcm(p.rate, out)
        }

        /** Reads a WAV file (16-bit, 32-bit int/float, 8-bit; any channels) into mono PCM. */
        fun readWav(f: File): Pcm {
            val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            b.position(12)
            var fmt = 1; var ch = 1; var rate = 24000; var bits = 16
            while (b.remaining() >= 8) {
                val id = ByteArray(4).also { b.get(it) }.let { String(it) }
                var size = b.int
                if (id == "fmt ") {
                    val p = b.position(); fmt = b.short.toInt() and 0xffff; ch = b.short.toInt(); rate = b.int; b.int; b.short; bits = b.short.toInt()
                    if (fmt == 0xFFFE && size >= 26) { b.position(p + 24); fmt = b.short.toInt() and 0xffff }
                    b.position(p + size)
                } else if (id == "data") {
                    if (size <= 0 || size > b.remaining()) size = b.remaining()
                    val bps = bits / 8; val frames = size / (bps * ch)
                    val out = ShortArray(frames)
                    val start = b.position()
                    for (i in 0 until frames) {
                        var acc = 0.0
                        for (c in 0 until ch) {
                            val pos = start + (i * ch + c) * bps
                            acc += when {
                                bits == 16 -> b.getShort(pos) / 32768.0
                                bits == 32 && fmt == 3 -> b.getFloat(pos).toDouble()
                                bits == 32 -> b.getInt(pos) / 2147483648.0
                                bits == 24 -> ((b.get(pos).toInt() and 0xff) or ((b.get(pos + 1).toInt() and 0xff) shl 8) or (b.get(pos + 2).toInt() shl 16)) / 8388608.0
                                else -> ((b.get(pos).toInt() and 0xff) - 128) / 128.0
                            }
                        }
                        out[i] = (acc / ch * 32767).coerceIn(-32768.0, 32767.0).toInt().toShort()
                    }
                    return Pcm(rate, out)
                } else b.position((b.position() + size + (size and 1)).coerceAtMost(b.limit()))
            }
            throw Exception("Could not read the audio from the server")
        }
    }
}

class Encoded(val format: MediaFormat, val samples: List<Pair<ByteArray, MediaCodec.BufferInfo>>)

object Media {
    private const val TIMEOUT = 10_000L

    fun audioTrack(ex: MediaExtractor): Int {
        for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) return i
        return -1
    }

    fun videoTrack(ex: MediaExtractor): Int {
        for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) return i
        return -1
    }

    /**
     * Pulls the sound out of a video or audio file, up to [maxUs]. AAC sound is copied as-is into an .m4a (small, fast);
     * anything else is decoded and saved as a 24 kHz mono .wav.
     */
    fun extractAudio(ctx: Context, uri: Uri, maxUs: Long, outNoExt: File): File {
        val ex = MediaExtractor(); ex.setDataSource(ctx, uri, null)
        try {
            val t = audioTrack(ex)
            if (t < 0) throw Exception("That file has no sound in it")
            val fmt = ex.getTrackFormat(t)
            ex.selectTrack(t)
            if (fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC) {
                val out = File(outNoExt.path + ".m4a")
                val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val track = mux.addTrack(fmt); mux.start()
                val buf = ByteBuffer.allocate(256 * 1024); val info = MediaCodec.BufferInfo()
                var n = 0
                while (true) {
                    val size = ex.readSampleData(buf, 0)
                    if (size < 0 || ex.sampleTime > maxUs) break
                    info.set(0, size, ex.sampleTime, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    mux.writeSampleData(track, buf, info); n++
                    ex.advance()
                }
                mux.stop(); mux.release()
                if (n > 0) return out
                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }
            return decode(ex, fmt, maxUs).resample(24000).writeWav(File(outNoExt.path + ".wav"))
        } finally { ex.release() }
    }

    fun decodeFile(ctx: Context, uri: Uri, maxUs: Long): Pcm {
        val ex = MediaExtractor(); ex.setDataSource(ctx, uri, null)
        try {
            val t = audioTrack(ex); if (t < 0) throw Exception("That file has no sound in it")
            ex.selectTrack(t); return decode(ex, ex.getTrackFormat(t), maxUs)
        } finally { ex.release() }
    }

    private fun decode(ex: MediaExtractor, fmt: MediaFormat, maxUs: Long): Pcm {
        val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        dec.configure(fmt, null, null, 0); dec.start()
        var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE); var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val out = ShortList(); val info = MediaCodec.BufferInfo()
        var inDone = false; var outDone = false
        try {
            while (!outDone) {
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(TIMEOUT)
                    if (i >= 0) {
                        val b = dec.getInputBuffer(i)!!
                        val n = ex.readSampleData(b, 0)
                        if (n < 0 || ex.sampleTime > maxUs) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, TIMEOUT)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = dec.outputFormat; rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val sb = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder()); sb.position(info.offset); sb.limit(info.offset + info.size)
                        val s = sb.asShortBuffer(); val frames = s.remaining() / ch
                        for (k in 0 until frames) { var acc = 0; for (c in 0 until ch) acc += s.get(k * ch + c); out.add((acc / ch).toShort()) }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally { dec.stop(); dec.release() }
        return Pcm(rate, out.toArray())
    }

    /** Encodes PCM to AAC samples ready for the muxer. */
    fun encodeAac(pcm0: Pcm): Encoded {
        val pcm = pcm0.resample(44100)
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 1)
        f.setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()
        val samples = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outFmt: MediaFormat? = null
        var pos = 0; var inDone = false; var outDone = false
        val info = MediaCodec.BufferInfo()
        try {
            while (!outDone) {
                if (!inDone) {
                    val i = enc.dequeueInputBuffer(TIMEOUT)
                    if (i >= 0) {
                        val b = enc.getInputBuffer(i)!!.order(ByteOrder.nativeOrder()); b.clear()
                        val n = minOf(b.capacity() / 2, 2048, pcm.data.size - pos)
                        val pts = pos * 1_000_000L / 44100
                        if (n <= 0) { enc.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { b.asShortBuffer().put(pcm.data, pos, n); pos += n; enc.queueInputBuffer(i, 0, n * 2, pts, 0) }
                    }
                }
                val o = enc.dequeueOutputBuffer(info, TIMEOUT)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) outFmt = enc.outputFormat
                else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val b = enc.getOutputBuffer(o)!!; b.position(info.offset); b.limit(info.offset + info.size)
                        val arr = ByteArray(info.size); b.get(arr)
                        samples.add(arr to MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, 0) })
                    }
                    enc.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }
        } finally { enc.stop(); enc.release() }
        return Encoded(outFmt ?: throw Exception("Sound encoder failed"), samples)
    }

    /** Copies one track's samples into memory. */
    fun copyTrack(ctx: Context, uri: Uri, audio: Boolean): Encoded? {
        val ex = MediaExtractor(); ex.setDataSource(ctx, uri, null)
        try {
            val t = if (audio) audioTrack(ex) else videoTrack(ex)
            if (t < 0) return null
            ex.selectTrack(t)
            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val list = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
            while (true) {
                val n = ex.readSampleData(buf, 0); if (n < 0) break
                val arr = ByteArray(n); buf.position(0); buf.get(arr, 0, n)
                list.add(arr to MediaCodec.BufferInfo().apply { set(0, n, ex.sampleTime, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0) })
                ex.advance()
            }
            return Encoded(ex.getTrackFormat(t), list)
        } finally { ex.release() }
    }
}

class ShortList {
    private var a = ShortArray(1 shl 16); var size = 0; private set
    fun add(s: Short) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = s }
    fun toArray(): ShortArray = a.copyOf(size)
}
