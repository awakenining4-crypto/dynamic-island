package com.mai.dynamicisland

import android.content.Context
import android.graphics.*
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.resources.Density
import org.junit.Rule
import org.junit.Test

class ShotsTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 760, softButtons = false),
        theme = "android:Theme.Material.Light.NoActionBar",
        maxPercentDifference = 100.0,
    )

    private val noop = object : IslandActions {
        override fun onTap(mode: Mode, hit: String?) {}
        override fun onLongPress(mode: Mode) {}
        override fun onSwipeUp(mode: Mode) {}
        override fun onCollapsed() {}
        override fun onClosePanel() {}
        override fun onPanelUsed() {}
        override fun onBoundsNeeded(r: RectF) {}
    }

    /** Fake phone top: wallpaper + status bar, with the island drawn on top. */
    private fun phone(ctx: Context, setup: (IslandView) -> Unit): View {
        val fl = FrameLayout(ctx)
        fl.addView(object : View(ctx) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(c: Canvas) {
                p.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), 0xFF2E1A47.toInt(), 0xFF7A3E6E.toInt(), Shader.TileMode.CLAMP)
                c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), p)
                p.shader = null; p.color = Color.WHITE; p.textSize = 40f; p.isFakeBoldText = true
                c.drawText("9:41", 48f, 62f, p)
                c.drawText("85%", width - 48f - p.measureText("85%"), 62f, p)
            }
        }, ViewGroup.LayoutParams(-1, -1))
        val s = Prefs.load(ctx)
        val v = IslandView(ctx, noop)
        v.settings = s
        fl.addView(v, ViewGroup.LayoutParams(-1, -1))
        v.post { }
        v.updateScreen(ctx.resources.displayMetrics.widthPixels)
        setup(v)
        return fl
    }

    private fun avatar(): Bitmap {
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFF25D366.toInt(); c.drawCircle(48f, 48f, 48f, p)
        p.color = Color.WHITE; p.textSize = 50f; p.isFakeBoldText = true; c.drawText("W", 48f - p.measureText("W") / 2, 66f, p)
        return b
    }

    private fun art(): Bitmap {
        val b = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val c = Canvas(b); val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 128f, 128f, 0xFFFF8DC7.toInt(), 0xFF8E3BFF.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 128f, 128f, p); p.shader = null; p.color = 0x66FFFFFF; c.drawCircle(64f, 64f, 34f, p)
        p.color = Color.WHITE; c.drawCircle(64f, 64f, 10f, p)
        return b
    }

    private val song get() = MediaInfo("Pink Pony Club", "Chappell Roan", art(), true, "demo")

    @Test fun pill_idle() = paparazzi.snapshot(phone(paparazzi.context) { it.snapTo(Mode.COMPACT) })
    @Test fun pill_music_compact() = paparazzi.snapshot(phone(paparazzi.context) { it.media = song; it.snapTo(Mode.COMPACT) })
    @Test fun pill_charging_compact() = paparazzi.snapshot(phone(paparazzi.context) { it.charging = true; it.battery = 54; it.snapTo(Mode.COMPACT) })
    @Test fun pill_notification() = paparazzi.snapshot(phone(paparazzi.context) {
        it.snapTo(Mode.NOTIF, NotifItem("k", "com.whatsapp", "Ada", "Are you coming to the party tonight? 🎉", avatar(), null))
    })
    @Test fun pill_music_expanded() = paparazzi.snapshot(phone(paparazzi.context) { it.media = song; it.snapTo(Mode.MEDIA) })
    @Test fun pill_charging_expanded() = paparazzi.snapshot(phone(paparazzi.context) { it.charging = true; it.battery = 54; it.snapTo(Mode.CHARGE) })
    @Test fun pill_call() = paparazzi.snapshot(phone(paparazzi.context) {
        it.snapTo(Mode.CALL, NotifItem("c", "dialer", "Mum ❤️", "", avatar(), null, isCall = true, incoming = true))
    })
}

class SettingsShotTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5.copy(screenHeight = 1700, softButtons = false),
        theme = "AppTheme",
        maxPercentDifference = 100.0,
    )

    private fun page(offset: Int): View {
        val ctx = paparazzi.context
        val fl = FrameLayout(ctx)
        fl.setBackgroundColor(0xFFFFF3F8.toInt())
        val v = SettingsScreen(ctx) {}.view
        fl.addView(v, FrameLayout.LayoutParams(-1, offset + 1700).apply { topMargin = -offset })
        return fl
    }

    @Test fun settings_1() = paparazzi.snapshot(page(0))
    @Test fun settings_2() = paparazzi.snapshot(page(1600))
    @Test fun settings_3() = paparazzi.snapshot(page(3200))
    @Test fun settings_4() = paparazzi.snapshot(page(4800))
}
