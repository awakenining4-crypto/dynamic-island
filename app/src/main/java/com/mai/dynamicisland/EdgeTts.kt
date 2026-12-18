package com.mai.dynamicisland

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Direct client for Microsoft Edge's free online "Read aloud" neural voices (the same natural voices
 * the Edge browser uses). No account or key. Used as a backup when the Edge-TTS Hugging Face Space fails,
 * so translated voice notes stay natural instead of dropping to a basic robotic voice.
 */
object EdgeTts {
    private const val HOST = "speech.platform.bing.com"
    private const val TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM = "143.0.3650.75"

    /** Sec-MS-GEC: SHA-256 of (Windows file time rounded down to 5 min, in 100ns ticks) + trusted token. */
    fun secMsGec(unixSeconds: Long): String {
        var ticks = unixSeconds + 11644473600L
        ticks -= ticks % 300L
        val ticks100ns = ticks * 10_000_000L
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest("$ticks100ns$TOKEN".toByteArray(Charsets.US_ASCII)).joinToString("") { String.format("%02X", it) }
    }

    private fun b64(b: ByteArray): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder()
        var i = 0
        while (i < b.size) {
            val n = minOf(3, b.size - i)
            var v = 0
            for (k in 0 until 3) v = (v shl 8) or (if (k < n) b[i + k].toInt() and 0xFF else 0)
            sb.append(chars[(v shr 18) and 63]).append(chars[(v shr 12) and 63])
            sb.append(if (n > 1) chars[(v shr 6) and 63] else '=')
            sb.append(if (n > 2) chars[v and 63] else '=')
            i += 3
        }
        return sb.toString()
    }

    private fun dateString(): String {
        val f = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date()) + " GMT+0000 (Coordinated Universal Time)"
    }

    private fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
        .filter { it.code >= 32 || it == '\n' || it == '\t' }

    /** Synthesizes [text] with Edge neural [voice] (e.g. "en-NG-EzinneNeural") into an MP3 file. */
    fun synthesize(text: String, voice: String, out: File, cancelled: () -> Boolean = { false }): File {
        val audio = ByteArrayOutputStream()
        val socket = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(HOST, 443) as SSLSocket
        socket.soTimeout = 45_000
        try {
            socket.startHandshake()
            val input = DataInputStream(socket.inputStream.buffered())
            val output = socket.outputStream
            val keyBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val key = b64(keyBytes)
            val connId = UUID.randomUUID().toString().replace("-", "")
            val muid = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { String.format("%02X", it) }
            val path = "/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=$TOKEN&ConnectionId=$connId" +
                "&Sec-MS-GEC=${secMsGec(System.currentTimeMillis() / 1000)}&Sec-MS-GEC-Version=2-$CHROMIUM"
            val req = "GET $path HTTP/1.1\r\n" +
                "Host: $HOST\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\n" +
                "Sec-WebSocket-Version: 13\r\n" +
                "Pragma: no-cache\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n" +
                "User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0\r\n" +
                "Cookie: muid=$muid;\r\n" +
                "\r\n"
            output.write(req.toByteArray(Charsets.US_ASCII)); output.flush()
            val status = readHttpHead(input)
            if (!status.contains(" 101")) throw Exception("Edge voice connection refused (" + status.take(60) + ")")

            sendText(output, "X-Timestamp:${dateString()}\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n" +
                "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}," +
                "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n")
            val reqId = UUID.randomUUID().toString().replace("-", "")
            val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                "<voice name='$voice'><prosody pitch='+0Hz' rate='+0%' volume='+0%'>${xmlEscape(text)}</prosody></voice></speak>"
            sendText(output, "X-RequestId:$reqId\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:${dateString()}Z\r\nPath:ssml\r\n\r\n$ssml")

            var done = false
            val fragments = ByteArrayOutputStream()
            var fragOpcode = 0
            while (!done) {
                if (cancelled()) throw VoiceTranslator.Cancelled()
                val b0 = input.readUnsignedByte()
                val b1 = input.readUnsignedByte()
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong()
                else if (len == 127L) len = input.readLong()
                if (len > 20_000_000L) throw Exception("Edge voice sent too much data")
                val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
                val payload = ByteArray(len.toInt()); input.readFully(payload)
                if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()

                when (opcode) {
                    0x8 -> done = true
                    0x9 -> sendFrame(output, 0xA, payload)
                    0xA -> {}
                    else -> {
                        if (opcode != 0x0) { fragments.reset(); fragOpcode = opcode }
                        fragments.write(payload)
                        if (!fin) continue
                        val msg = fragments.toByteArray(); fragments.reset()
                        if (fragOpcode == 0x2) {
                            if (msg.size >= 2) {
                                val hlen = ((msg[0].toInt() and 0xFF) shl 8) or (msg[1].toInt() and 0xFF)
                                val header = String(msg, 2, hlen.coerceAtMost(msg.size - 2), Charsets.UTF_8)
                                if (header.contains("Path:audio") && msg.size > hlen + 2) audio.write(msg, hlen + 2, msg.size - hlen - 2)
                            }
                        } else if (fragOpcode == 0x1) {
                            if (String(msg, Charsets.UTF_8).contains("Path:turn.end")) done = true
                        }
                    }
                }
            }
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
        if (audio.size() < 500) throw Exception("Edge voice sent no audio")
        out.writeBytes(audio.toByteArray())
        return out
    }

    private fun readHttpHead(input: DataInputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) break
            sb.append(b.toChar())
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) break
            if (sb.length > 16_384) break
        }
        return sb.lineSequence().firstOrNull() ?: ""
    }

    private fun sendText(out: OutputStream, s: String) = sendFrame(out, 0x1, s.toByteArray(Charsets.UTF_8))

    private fun sendFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val head = ByteArrayOutputStream()
        head.write(0x80 or opcode)
        when {
            payload.size < 126 -> head.write(0x80 or payload.size)
            payload.size < 65536 -> { head.write(0x80 or 126); head.write(payload.size shr 8); head.write(payload.size and 0xFF) }
            else -> {
                head.write(0x80 or 127)
                for (i in 7 downTo 0) head.write(((payload.size.toLong() shr (8 * i)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4).also { SecureRandom().nextBytes(it) }
        head.write(mask)
        val masked = ByteArray(payload.size) { i -> (payload[i].toInt() xor mask[i % 4].toInt()).toByte() }
        out.write(head.toByteArray()); out.write(masked); out.flush()
    }
}
