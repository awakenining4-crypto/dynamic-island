package com.mai.dynamicisland

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class UpdaterTest {
    @Test fun versionCompare() {
        assertTrue(Updater.isNewer("1.2.0", "1.1.0"))
        assertTrue(Updater.isNewer("v1.2.0", "1.1.0"))
        assertTrue(Updater.isNewer("1.10.0", "1.9.0"))
        assertTrue(Updater.isNewer("2.0", "1.9.9"))
        assertFalse(Updater.isNewer("1.2.0", "1.2.0"))
        assertFalse(Updater.isNewer("v1.1.0", "1.1.0"))
        assertFalse(Updater.isNewer("1.1.0", "1.2.0"))
        assertFalse(Updater.isNewer("1.2.0", "1.2"))
        assertTrue(Updater.isNewer("1.2.1", "1.2"))
    }

    @Test fun parseGithubRelease() {
        val json = """
        {
          "tag_name": "v1.2.0",
          "assets": [
            {"name": "notes.txt", "size": 10, "browser_download_url": "https://example.com/notes.txt"},
            {"name": "DynamicIsland-1.2.0.apk", "size": 8700000, "browser_download_url": "https://github.com/awakenining4-crypto/dynamic-island-app/releases/download/v1.2.0/DynamicIsland-1.2.0.apk"}
          ]
        }
        """.trimIndent()
        val r = Updater.parseRelease(json)!!
        assertEquals("1.2.0", r.version)
        assertEquals("v1.2.0", r.tag)
        assertEquals("DynamicIsland-1.2.0.apk", r.apkName)
        assertEquals(8700000L, r.size)
        assertTrue(r.apkUrl.endsWith("DynamicIsland-1.2.0.apk"))
        assertTrue(Updater.isNewer(r.version, "1.1.0"))
        assertFalse(Updater.isNewer(r.version, "1.2.0"))
    }

    @Test fun resumeAfterDropAt96kb() {
        val payload = ByteArray(400_000) { i -> if (i == 0) 'P'.code.toByte() else if (i == 1) 'K'.code.toByte() else (i % 251).toByte() }
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(0), 0)
        server.executor = Executors.newSingleThreadExecutor()
        server.createContext("/app.apk") { ex ->
            val n = hits.incrementAndGet()
            val range = ex.requestHeaders.getFirst("Range")
            val start = if (range != null && range.startsWith("bytes=")) range.removePrefix("bytes=").removeSuffix("-").toLong().toInt() else 0
            val endExclusive = if (n == 1 && start == 0) 96 * 1024 else payload.size
            val slice = payload.copyOfRange(start, endExclusive)
            val code = if (start > 0) 206 else 200
            if (code == 206) ex.responseHeaders.add("Content-Range", "bytes $start-${endExclusive - 1}/${payload.size}")
            ex.sendResponseHeaders(code, slice.size.toLong())
            ex.responseBody.use { it.write(slice) }
        }
        server.start()
        try {
            val dest = File.createTempFile("upd", ".apk")
            dest.deleteOnExit()
            dest.delete()
            Updater.download("http://127.0.0.1:${server.address.port}/app.apk", dest, payload.size.toLong())
            assertEquals(payload.size.toLong(), dest.length())
            assertTrue(Updater.looksLikeApk(dest))
            assertArrayEquals(payload, dest.readBytes())
            assertTrue("should have resumed after the 96 KB drop", hits.get() >= 2)
        } finally { server.stop(0) }
    }

    @Test fun liveApiDetectsUpdateFrom110() {
        val rel = Updater.fetchRelease()
        assertTrue("latest should have an apk, got $rel", rel.apkName.endsWith(".apk"))
        assertTrue("a 1.1.0 install must see ${rel.version} as newer (is latest ${rel.tag}?)", Updater.isNewer(rel.version, "1.1.0"))
        val dest = File.createTempFile("live", ".apk")
        dest.deleteOnExit()
        dest.delete()
        Updater.download(rel.apkUrl, dest, rel.size)
        assertTrue(Updater.looksLikeApk(dest))
        if (rel.size > 0) assertEquals("downloaded size", rel.size, dest.length())
        System.out.println("LIVE: 1.1.0 would be offered ${rel.tag} (${rel.apkName}, ${rel.size} bytes)")
    }
}
