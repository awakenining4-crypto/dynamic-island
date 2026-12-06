package com.mai.dynamicisland

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Calls the real free servers through the app's own code. Run with LIVE=1. */
class BackendLiveTest {
    private val out = File(System.getenv("LIVE_OUT") ?: "/tmp/live").apply { mkdirs() }

    @Test fun chunking() {
        val c = Voice.chunks("Hi there. " + "This is a long sentence, with commas, that goes on and on ".repeat(10) + "End!")
        assertTrue(c.all { it.length <= 261 } && c.size > 1)
    }

    @Test fun speakClonedVoice() {
        assumeTrue(System.getenv("LIVE") == "1")
        val pcm = Voice.speak("Oh hey! I made this with my own cloned voice. Pretty cool, right? Let's make another one tomorrow.",
            File("src/main/res/raw/preset_woman.m4a"), null, out) { println("speak: $it") }
        pcm.writeWav(File(out, "app_tts.wav"))
        println("speak: ${pcm.durationUs / 1000} ms at ${pcm.rate} Hz")
        assertTrue(pcm.durationUs > 2_000_000)
    }

    @Test fun convertVoice() {
        assumeTrue(System.getenv("LIVE") == "1")
        val pcm = Voice.convert(File("/tmp/srcM.wav"), File("src/main/res/raw/preset_woman.m4a"), null, out) { println("vc: $it") }
        pcm.writeWav(File(out, "app_vc.wav"))
        println("vc: ${pcm.durationUs / 1000} ms")
        assertTrue(pcm.durationUs > 5_000_000)
    }
}
