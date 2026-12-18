package com.mai.dynamicisland

import android.content.SharedPreferences
import android.content.Context
import android.telecom.Call
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Minimal in-memory SharedPreferences, because the JVM unit-test android.jar stubs do nothing. */
class MemPrefs : SharedPreferences {
    val map = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String, defValue: String?): String? = (map[key] as? String) ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = (map[key] as? MutableSet<String>) ?: defValues
    override fun getInt(key: String, defValue: Int) = (map[key] as? Int) ?: defValue
    override fun getLong(key: String, defValue: Long) = (map[key] as? Long) ?: defValue
    override fun getFloat(key: String, defValue: Float) = (map[key] as? Float) ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = (map[key] as? Boolean) ?: defValue
    override fun contains(key: String) = map.containsKey(key)
    override fun edit(): SharedPreferences.Editor = MemEditor(this)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
}

class MemEditor(private val p: MemPrefs) : SharedPreferences.Editor {
    private val pending = HashMap<String, Any?>()
    private val removed = HashSet<String>()
    private var clearAll = false
    private fun put(k: String, v: Any?): SharedPreferences.Editor { pending[k] = v; removed.remove(k); return this }
    override fun putString(key: String, value: String?) = put(key, value)
    override fun putStringSet(key: String, values: MutableSet<String>?) = put(key, values)
    override fun putInt(key: String, value: Int) = put(key, value)
    override fun putLong(key: String, value: Long) = put(key, value)
    override fun putFloat(key: String, value: Float) = put(key, value)
    override fun putBoolean(key: String, value: Boolean) = put(key, value)
    override fun remove(key: String): SharedPreferences.Editor { removed.add(key); pending.remove(key); return this }
    override fun clear(): SharedPreferences.Editor { clearAll = true; return this }
    private fun flush() {
        if (clearAll) p.map.clear()
        removed.forEach { p.map.remove(it) }
        p.map.putAll(pending)
    }
    override fun commit(): Boolean { flush(); return true }
    override fun apply() { flush() }
}

class DndTest {
    private val sp = MemPrefs()
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5, theme = "android:Theme.Material.Light.NoActionBar")

    // Context is never read for storage because the store is injected.
    private val ctx: Context get() = paparazzi.context

    init { Dnd.testStore = sp }

    @Test fun prefToggles() {
        assertFalse(Dnd.isOn(ctx))
        Dnd.setOn(ctx, true)
        assertTrue(Dnd.isOn(ctx))
        assertTrue(sp.getLong(Dnd.SINCE, 0L) > 0L)
        Dnd.setOn(ctx, false)
        assertFalse(Dnd.isOn(ctx))
    }

    @Test fun blockedHistoryOrderCapAndClear() {
        assertTrue(Dnd.blocked(ctx).isEmpty())
        for (i in 1..55) Dnd.logBlocked(ctx, "0800000%04d".format(i), 1000L + i)
        val list = Dnd.blocked(ctx)
        assertEquals(50, list.size)
        assertEquals("08000000055", list.first().number)
        assertEquals(1055L, list.first().time)
        assertEquals("08000000006", list.last().number)
        Dnd.logBlocked(ctx, "  ", 2000L)
        assertEquals("Unknown number", Dnd.blocked(ctx).first().number)
        assertEquals(50, Dnd.blocked(ctx).size)
        Dnd.logBlocked(ctx, null, 2001L)
        assertEquals("Unknown number", Dnd.blocked(ctx).first().number)
        Dnd.clearBlocked(ctx)
        assertTrue(Dnd.blocked(ctx).isEmpty())
    }

    @Test fun encodeRoundTrip() {
        val l = listOf(Dnd.Blocked("+234 801", 5L), Dnd.Blocked("Unknown number", 4L))
        assertEquals(l, Dnd.decode(Dnd.encode(l)))
        assertTrue(Dnd.decode("garbage").isEmpty())
        assertTrue(Dnd.decode(null).isEmpty())
    }

    @Test fun decisionOnlyBlocksIncomingWhenOn() {
        val inc = Call.Details.DIRECTION_INCOMING
        val out = Call.Details.DIRECTION_OUTGOING
        val unk = Call.Details.DIRECTION_UNKNOWN
        assertTrue(Dnd.shouldBlock(true, 35, inc, -1))
        assertFalse(Dnd.shouldBlock(false, 35, inc, -1))
        assertFalse(Dnd.shouldBlock(true, 35, out, -1))
        assertFalse(Dnd.shouldBlock(true, 35, unk, Call.STATE_RINGING))
        assertTrue(Dnd.shouldBlock(true, 24, unk, Call.STATE_RINGING))
        assertFalse(Dnd.shouldBlock(true, 24, unk, Call.STATE_DIALING))
    }

    @Test fun allowDataCallsToggle() {
        assertTrue(Dnd.allowDataCalls(ctx)) // default ON
        Dnd.setAllowDataCalls(ctx, false)
        assertFalse(Dnd.allowDataCalls(ctx))
        Dnd.setAllowDataCalls(ctx, true)
        assertTrue(Dnd.allowDataCalls(ctx))
    }

    @Test fun phoneAppsVsInternetCallApps() {
        for (p in listOf("com.samsung.android.incallui", "com.android.dialer", "com.google.android.dialer",
            "com.android.server.telecom", "com.samsung.android.dialer", "com.android.phone")) assertTrue(p, Dnd.isPhoneApp(p))
        for (p in listOf("com.whatsapp", "org.telegram.messenger", "com.facebook.orca", "com.snapchat.android", "com.instagram.android"))
            assertFalse(p, Dnd.isPhoneApp(p))
    }

    @Test fun dndHidesCallsDependingOnDataToggle() {
        assertFalse(Dnd.suppressCall(false, true, "com.samsung.android.incallui"))
        assertFalse(Dnd.suppressCall(false, false, "com.whatsapp"))
        // DND on, data calls allowed: SIM calls hidden, internet calls shown
        assertTrue(Dnd.suppressCall(true, true, "com.samsung.android.incallui"))
        assertTrue(Dnd.suppressCall(true, true, "com.google.android.dialer"))
        assertFalse(Dnd.suppressCall(true, true, "com.whatsapp"))
        assertFalse(Dnd.suppressCall(true, true, "org.telegram.messenger"))
        // DND on, data calls not allowed: everything hidden
        assertTrue(Dnd.suppressCall(true, false, "com.samsung.android.incallui"))
        assertTrue(Dnd.suppressCall(true, false, "com.whatsapp"))
        assertTrue(Dnd.suppressCall(true, false, "org.telegram.messenger"))
    }

    @Test fun blockResponseFlags() {
        val f = Dnd.BLOCK_FLAGS
        assertTrue(f.disallowCall)
        assertTrue(f.rejectCall)
        assertFalse(f.skipCallLog)      // stays in call history
        assertTrue(f.skipNotification)  // no missed-call notification
        val a = Dnd.ALLOW_FLAGS
        assertFalse(a.disallowCall)
        assertFalse(a.rejectCall)
    }
}
