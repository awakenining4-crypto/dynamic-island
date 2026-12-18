package com.mai.dynamicisland

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Tiny client for public Hugging Face Spaces (Gradio 4/5/6 "call" API). No account needed. */
class Gradio(private val base: String, private val token: String?) {

    class Busy(msg: String) : Exception(msg)

    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 15 * 60_000
        c.setRequestProperty("User-Agent", "DynamicIsland-Android")
        if (!token.isNullOrBlank()) c.setRequestProperty("Authorization", "Bearer ${token.trim()}")
        return c
    }

    private fun readAll(c: HttpURLConnection): String {
        val code = c.responseCode
        val s = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            if (code == 429 || code == 503) throw Busy("Server busy ($code)")
            throw Exception("Server error $code: ${s.take(160)}")
        }
        return s
    }

    /** Uploads a file and returns a Gradio FileData object to pass as an input. */
    fun upload(f: File): JSONObject {
        val boundary = "----mai" + System.nanoTime()
        val c = open("$base/gradio_api/upload")
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        c.setChunkedStreamingMode(64 * 1024)
        c.outputStream.use { o ->
            o.write("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"${f.name}\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
            f.inputStream().use { it.copyTo(o) }
            o.write("\r\n--$boundary--\r\n".toByteArray())
        }
        val path = JSONArray(readAll(c)).getString(0)
        return JSONObject().put("path", path).put("orig_name", f.name).put("meta", JSONObject().put("_type", "gradio.FileData"))
    }

    /** Runs an endpoint and returns the URL of the first output file. */
    fun callForFile(api: String, data: JSONArray): String {
        val c = open("$base/gradio_api/call/$api")
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("data", data).toString().toByteArray()) }
        val id = JSONObject(readAll(c)).getString("event_id")
        val r = open("$base/gradio_api/call/$api/$id")
        if (r.responseCode !in 200..299) readAll(r)
        BufferedReader(InputStreamReader(r.inputStream)).use { br ->
            var event = ""
            while (true) {
                val line = br.readLine() ?: break
                when {
                    line.startsWith("event:") -> event = line.substring(6).trim()
                    line.startsWith("data:") -> {
                        val d = line.substring(5).trim()
                        if (event == "error") {
                            val msg = if (d == "null") "The voice server failed" else d
                            if (msg.contains("quota", true) || msg.contains("limit", true) || msg.contains("GPU", false)) throw Busy(msg)
                            throw Exception(msg.take(200))
                        }
                        if (event == "complete") {
                            val arr = JSONArray(d)
                            for (i in 0 until arr.length()) {
                                val o = arr.opt(i)
                                if (o is JSONObject) {
                                    val u = o.optString("url", "")
                                    if (u.isNotEmpty()) return u
                                    val p = o.optString("path", "")
                                    if (p.isNotEmpty()) return "$base/gradio_api/file=$p"
                                }
                            }
                            throw Exception("The voice server sent no audio")
                        }
                    }
                }
            }
        }
        throw Busy("Connection to the voice server was cut")
    }

    /** Runs an endpoint and returns the first string output. */
    fun callForText(api: String, data: JSONArray, cancelled: () -> Boolean = { false }): String {
        val c = open("$base/gradio_api/call/$api")
        c.requestMethod = "POST"; c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("data", data).toString().toByteArray()) }
        val id = JSONObject(readAll(c)).getString("event_id")
        val r = open("$base/gradio_api/call/$api/$id")
        if (r.responseCode !in 200..299) readAll(r)
        BufferedReader(InputStreamReader(r.inputStream)).use { br ->
            var event = ""
            while (true) {
                if (cancelled()) throw VoiceTranslator.Cancelled()
                val line = br.readLine() ?: break
                when {
                    line.startsWith("event:") -> event = line.substring(6).trim()
                    line.startsWith("data:") -> {
                        val d = line.substring(5).trim()
                        if (event == "error") {
                            val msg = if (d == "null") "The server failed" else d
                            if (msg.contains("quota", true) || msg.contains("limit", true) || msg.contains("GPU", false)) throw Busy(msg)
                            throw Exception(msg.take(200))
                        }
                        if (event == "complete") {
                            val arr = JSONArray(d)
                            for (i in 0 until arr.length()) {
                                val s = arr.optString(i, "")
                                if (s.isNotEmpty() && s != "null") return s
                            }
                            throw Exception("The server returned no text")
                        }
                    }
                }
            }
        }
        throw Busy("Connection to the server was cut")
    }

    fun download(url: String, out: File): File {
        val c = open(url)
        if (c.responseCode !in 200..299) readAll(c)
        c.inputStream.use { i -> out.outputStream().use { i.copyTo(it) } }
        return out
    }
}
