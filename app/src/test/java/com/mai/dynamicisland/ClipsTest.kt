package com.mai.dynamicisland

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipsTest {
    @Test fun voiceCallStreamDuringACall() {
        assertEquals(AudioManager.STREAM_VOICE_CALL, Clips.streamForMode(AudioManager.MODE_IN_CALL))
        assertEquals(AudioManager.STREAM_VOICE_CALL, Clips.streamForMode(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals(AudioManager.STREAM_MUSIC, Clips.streamForMode(AudioManager.MODE_NORMAL))
        assertEquals(AudioManager.STREAM_MUSIC, Clips.streamForMode(AudioManager.MODE_RINGTONE))
    }

    @Test fun clipLabels() {
        assertEquals("hello world", Clips.label("hello_world.wav"))
        val label = Clips.label("voice_1733480000000.wav")
        assertFalse(label.startsWith("voice_"))
        assertTrue(label.contains(","))
        assertEquals("Oh wow, I can't believe it actually work…",
            Clips.label("voice_1.wav", "Oh wow, I can't believe it actually worked! Honestly this is the best day."))
        assertEquals("Hello Mai", Clips.label("voice_1.wav", "  Hello   Mai  "))
    }
}
