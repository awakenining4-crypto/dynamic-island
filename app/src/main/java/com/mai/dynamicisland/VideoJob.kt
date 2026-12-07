package com.mai.dynamicisland

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.*
import android.net.Uri
import android.os.Build
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Builds the new video: optional new sound track, optional new background (on-device person cut-out with ML Kit,
 * done at a small size so older phones like the Galaxy S6 can manage it).
 */
class VideoJob(private val ctx: Context, private val uri: Uri, private val progress: (String) -> Unit) {
    private val TIMEOUT = 10_000L
    var maxSide = 640
    @Volatile var cancelled = false
    private fun check() { if (cancelled) throw Exception("Cancelled") }

    fun run(newSound: Pcm?, background: Bitmap?, out: File): File {
        check()
        val audio: Encoded? = if (newSound != null) { progress("Preparing the new sound…"); Media.encodeAac(newSound) } else Media.copyTrack(ctx, uri, true)
        if (background == null) {
            val video = Media.copyTrack(ctx, uri, false) ?: throw Exception("That file has no video in it")
            val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux.setOrientationHint(rotation())
            val vt = mux.addTrack(video.format); val at = audio?.let { mux.addTrack(it.format) }
            mux.start()
            val w = Interleaver(mux, at, audio)
            for ((b, info) in video.samples) { w.upTo(info.presentationTimeUs); mux.writeSampleData(vt, ByteBuffer.wrap(b), info) }
            w.rest(); mux.stop(); mux.release()
            return out
        }
        return transcode(audio, background, out)
    }

    private class Interleaver(val mux: MediaMuxer, val track: Int?, val audio: Encoded?) {
        var i = 0
        fun upTo(us: Long) {
            if (track == null || audio == null) return
            while (i < audio.samples.size && audio.samples[i].second.presentationTimeUs <= us) { val (b, info) = audio.samples[i++]; mux.writeSampleData(track, ByteBuffer.wrap(b), info) }
        }
        fun rest() = upTo(Long.MAX_VALUE)
    }

    private fun rotation(): Int {
        val r = MediaMetadataRetriever()
        return try { r.setDataSource(ctx, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 } catch (_: Exception) { 0 } finally { r.release() }
    }

    private fun transcode(audio: Encoded?, bgSrc: Bitmap, out: File): File {
        val ex = MediaExtractor(); ex.setDataSource(ctx, uri, null)
        val vtIn = Media.videoTrack(ex); if (vtIn < 0) throw Exception("That file has no video in it")
        ex.selectTrack(vtIn)
        val inFmt = ex.getTrackFormat(vtIn)
        val rot = rotation()
        val srcW = inFmt.getInteger(MediaFormat.KEY_WIDTH); val srcH = inFmt.getInteger(MediaFormat.KEY_HEIGHT)
        val dispW = if (rot % 180 == 0) srcW else srcH; val dispH = if (rot % 180 == 0) srcH else srcW
        val scale = minOf(1f, maxSide.toFloat() / maxOf(dispW, dispH))
        val outW = maxOf(16, ((dispW * scale).toInt() / 16) * 16); val outH = maxOf(16, ((dispH * scale).toInt() / 16) * 16)
        val durUs = if (inFmt.containsKey(MediaFormat.KEY_DURATION)) inFmt.getLong(MediaFormat.KEY_DURATION) else 0L

        // Background, center-cropped to the output size.
        val bgBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        run {
            val s = maxOf(outW.toFloat() / bgSrc.width, outH.toFloat() / bgSrc.height)
            val m = Matrix(); m.postScale(s, s); m.postTranslate((outW - bgSrc.width * s) / 2f, (outH - bgSrc.height * s) / 2f)
            Canvas(bgBmp).drawBitmap(bgSrc, m, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val bg = IntArray(outW * outH); bgBmp.getPixels(bg, 0, outW, 0, 0, outW, outH); bgBmp.recycle()

        val dec = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
        inFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        dec.configure(inFmt, null, null, 0); dec.start()

        val fps = if (inFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) inFmt.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(10, 30) else 30
        val encFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH)
        encFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        encFmt.setInteger(MediaFormat.KEY_BIT_RATE, (outW * outH * 5).coerceAtLeast(600_000))
        encFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        encFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); enc.start()

        val segmenter = Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).enableRawSizeMask().build())
        val mux = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxVideo = -1; var inter: Interleaver? = null

        val frame = IntArray(outW * outH)
        val frameBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        var maskPrev: FloatArray? = null
        var map: IntArray? = null; var mapKey = ""
        var yArr = ByteArray(0); var uArr = ByteArray(0); var vArr = ByteArray(0)
        val info = MediaCodec.BufferInfo(); val eInfo = MediaCodec.BufferInfo()
        var inDone = false; var decDone = false; var encDone = false; var eosSent = false
        var lastPts = -1_000_000L; val minGap = 1_000_000L / 25 - 2000
        var frames = 0

        fun drainEncoder(wait: Long) {
            while (true) {
                val o = enc.dequeueOutputBuffer(eInfo, wait)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxVideo = mux.addTrack(enc.outputFormat)
                    val at = audio?.let { mux.addTrack(it.format) }
                    mux.start(); inter = Interleaver(mux, at, audio)
                } else if (o >= 0) {
                    if (eInfo.size > 0 && eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && muxVideo >= 0) {
                        val b = enc.getOutputBuffer(o)!!; b.position(eInfo.offset); b.limit(eInfo.offset + eInfo.size)
                        inter?.upTo(eInfo.presentationTimeUs)
                        mux.writeSampleData(muxVideo, b, eInfo)
                    }
                    enc.releaseOutputBuffer(o, false)
                    if (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) { encDone = true; return }
                }
            }
        }

        try {
            while (!encDone) {
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(TIMEOUT)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                if (!decDone) {
                    val o = dec.dequeueOutputBuffer(info, TIMEOUT)
                    if (o >= 0) {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val pts = info.presentationTimeUs
                        if (info.size > 0 && pts - lastPts >= minGap) {
                            val img = dec.getOutputImage(o) ?: throw Exception("This phone can't read that video's frames")
                            val crop = img.cropRect
                            val p = img.planes
                            val key = "${crop}|${p[0].rowStride}|${p[0].pixelStride}|${p[1].rowStride}|${p[1].pixelStride}"
                            if (key != mapKey) { map = buildMap(crop.left, crop.top, crop.width(), crop.height(), rot, outW, outH, p[0].rowStride, p[0].pixelStride, p[1].rowStride, p[1].pixelStride); mapKey = key }
                            yArr = grab(p[0].buffer, yArr); uArr = grab(p[1].buffer, uArr); vArr = grab(p[2].buffer, vArr)
                            dec.releaseOutputBuffer(o, false)
                            yuvToArgb(yArr, uArr, vArr, map!!, frame)
                            frameBmp.setPixels(frame, 0, outW, 0, 0, outW, outH)
                            val mask = Tasks.await(segmenter.process(InputImage.fromBitmap(frameBmp, 0)))
                            val mw = mask.width; val mh = mask.height
                            val mb = mask.buffer.order(ByteOrder.nativeOrder()); mb.rewind()
                            val cur = FloatArray(mw * mh); mb.asFloatBuffer().get(cur)
                            val prev = maskPrev
                            if (prev != null && prev.size == cur.size) for (k in cur.indices) cur[k] = cur[k] * 0.65f + prev[k] * 0.35f
                            maskPrev = cur
                            composite(frame, bg, cur, mw, mh, outW, outH)
                            feedEncoder(enc, frame, outW, outH, pts) { drainEncoder(0) }
                            lastPts = pts; frames++
                            check()
                            if (frames % 5 == 0) progress(if (durUs > 0) "Changing background… ${(pts * 100 / durUs).coerceIn(0, 99)}%" else "Changing background… frame $frames")
                        } else dec.releaseOutputBuffer(o, false)
                        if (eos) decDone = true
                    }
                }
                if (decDone && !eosSent) {
                    val i = enc.dequeueInputBuffer(TIMEOUT)
                    if (i >= 0) { enc.queueInputBuffer(i, 0, 0, lastPts + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eosSent = true }
                }
                drainEncoder(if (eosSent) TIMEOUT else 0)
            }
            inter?.rest()
            if (muxVideo >= 0) mux.stop()
        } finally {
            try { dec.stop() } catch (_: Exception) {}; dec.release()
            try { enc.stop() } catch (_: Exception) {}; enc.release()
            try { mux.release() } catch (_: Exception) {}
            segmenter.close(); ex.release(); frameBmp.recycle()
        }
        if (frames == 0) throw Exception("No video frames found")
        return out
    }

    private fun grab(b: ByteBuffer, reuse: ByteArray): ByteArray {
        b.rewind(); val a = if (reuse.size == b.remaining()) reuse else ByteArray(b.remaining()); b.get(a); return a
    }

    /** For each output pixel: Y index (low 32 bits area) and chroma index, packed as pairs. */
    private fun buildMap(cl: Int, ct: Int, sw: Int, sh: Int, rot: Int, ow: Int, oh: Int, yRow: Int, yPix: Int, cRow: Int, cPix: Int): IntArray {
        val dw = if (rot % 180 == 0) sw else sh; val dh = if (rot % 180 == 0) sh else sw
        val m = IntArray(ow * oh * 2)
        for (oy in 0 until oh) for (ox in 0 until ow) {
            val dx = (ox * dw / ow).coerceIn(0, dw - 1); val dy = (oy * dh / oh).coerceIn(0, dh - 1)
            val sx: Int; val sy: Int
            when ((rot % 360 + 360) % 360) {
                90 -> { sx = dy; sy = sh - 1 - dx }
                180 -> { sx = sw - 1 - dx; sy = sh - 1 - dy }
                270 -> { sx = sw - 1 - dy; sy = dx }
                else -> { sx = dx; sy = dy }
            }
            val x = sx + cl; val y = sy + ct
            val k = (oy * ow + ox) * 2
            m[k] = y * yRow + x * yPix
            m[k + 1] = (y / 2) * cRow + (x / 2) * cPix
        }
        return m
    }

    private fun yuvToArgb(y: ByteArray, u: ByteArray, v: ByteArray, map: IntArray, out: IntArray) {
        for (i in out.indices) {
            val yi = map[i * 2]; val ci = map[i * 2 + 1]
            val Y = ((y.getOrElse(yi) { 0 }.toInt() and 0xff) - 16).coerceAtLeast(0) * 1192
            val U = (u.getOrElse(ci) { -128 }.toInt() and 0xff) - 128
            val V = (v.getOrElse(ci) { -128 }.toInt() and 0xff) - 128
            val r = ((Y + 1634 * V) shr 10).coerceIn(0, 255)
            val g = ((Y - 833 * V - 400 * U) shr 10).coerceIn(0, 255)
            val b = ((Y + 2066 * U) shr 10).coerceIn(0, 255)
            out[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun composite(fg: IntArray, bg: IntArray, mask: FloatArray, mw: Int, mh: Int, w: Int, h: Int) {
        // Bilinear mask upscaling for soft, clean edges.
        val fx = FloatArray(w); val ix = IntArray(w)
        for (xx in 0 until w) { val m = ((xx + 0.5f) * mw / w - 0.5f).coerceIn(0f, mw - 1.001f); ix[xx] = m.toInt(); fx[xx] = m - ix[xx] }
        for (yy in 0 until h) {
            val my = ((yy + 0.5f) * mh / h - 0.5f).coerceIn(0f, mh - 1.001f); val y0 = my.toInt(); val fy = my - y0
            val r0 = y0 * mw; val r1 = (y0 + 1) * mw
            for (xx in 0 until w) {
                val x0 = ix[xx]; val f0 = fx[xx]
                val top = mask[r0 + x0] * (1 - f0) + mask[r0 + x0 + 1] * f0
                val bot = mask[r1 + x0] * (1 - f0) + mask[r1 + x0 + 1] * f0
                var a = top * (1 - fy) + bot * fy
                a = ((a - 0.2f) / 0.6f).coerceIn(0f, 1f); a = a * a * (3 - 2 * a) // smooth edge
                val i = yy * w + xx
                if (a >= 0.999f) continue
                val f = fg[i]; val b = bg[i]
                if (a <= 0.001f) { fg[i] = b; continue }
                val ia = 1 - a
                val r = (((f shr 16) and 0xff) * a + ((b shr 16) and 0xff) * ia).toInt()
                val g = (((f shr 8) and 0xff) * a + ((b shr 8) and 0xff) * ia).toInt()
                val bl = ((f and 0xff) * a + (b and 0xff) * ia).toInt()
                fg[i] = (0xff shl 24) or (r shl 16) or (g shl 8) or bl
            }
        }
    }

    private fun feedEncoder(enc: MediaCodec, argb: IntArray, w: Int, h: Int, pts: Long, drain: () -> Unit) {
        var idx: Int
        while (true) { idx = enc.dequeueInputBuffer(TIMEOUT); if (idx >= 0) break; drain() }
        val img = try { enc.getInputImage(idx) } catch (_: Exception) { null }
        if (img != null) {
            val p = img.planes
            val yB = p[0].buffer; val yRow = p[0].rowStride; val yPix = p[0].pixelStride
            val uB = p[1].buffer; val vB = p[2].buffer; val cRow = p[1].rowStride; val cPix = p[1].pixelStride
            val row = ByteArray(w)
            for (yy in 0 until h) {
                for (xx in 0 until w) { val c = argb[yy * w + xx]; row[xx] = lumaOf(c).toByte() }
                if (yPix == 1) { yB.position(yy * yRow); yB.put(row) } else for (xx in 0 until w) yB.put(yy * yRow + xx * yPix, row[xx])
            }
            for (yy in 0 until h / 2) for (xx in 0 until w / 2) {
                val c = argb[(yy * 2) * w + xx * 2]
                val o = yy * cRow + xx * cPix
                uB.put(o, uOf(c).toByte()); vB.put(o, vOf(c).toByte())
            }
        } else {
            // Fallback: tightly packed NV12.
            val b = enc.getInputBuffer(idx)!!; b.clear()
            for (i in 0 until w * h) b.put(lumaOf(argb[i]).toByte())
            for (yy in 0 until h / 2) for (xx in 0 until w / 2) { val c = argb[(yy * 2) * w + xx * 2]; b.put(uOf(c).toByte()); b.put(vOf(c).toByte()) }
        }
        enc.queueInputBuffer(idx, 0, w * h * 3 / 2, pts, 0)
    }

    private fun lumaOf(c: Int): Int { val r = (c shr 16) and 0xff; val g = (c shr 8) and 0xff; val b = c and 0xff; return ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16 }
    private fun uOf(c: Int): Int { val r = (c shr 16) and 0xff; val g = (c shr 8) and 0xff; val b = c and 0xff; return ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128 }
    private fun vOf(c: Int): Int { val r = (c shr 16) and 0xff; val g = (c shr 8) and 0xff; val b = c and 0xff; return ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128 }
}
