package com.mai.dynamicisland

import android.content.Context
import android.graphics.*
import android.view.View
import android.widget.FrameLayout
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/** Renders the Duo glass overlay over a fake home screen for visual checks (JVM layoutlib). */
class DuoTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_5,
        theme = "android:Theme.Material.Light.NoActionBar",
        maxPercentDifference = 100.0,
    )

    private fun home(ctx: Context): View = object : View(ctx) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val wall = BitmapFactory.decodeResource(ctx.resources, R.drawable.bg_living)
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val k = maxOf(w / wall.width, h / wall.height)
            val m = Matrix().apply { setScale(k, k); postTranslate((w - wall.width * k) / 2, (h - wall.height * k) / 2) }
            c.drawBitmap(wall, m, p)
            val d = resources.displayMetrics.density
            // clock widget
            p.color = Color.WHITE; p.textSize = 64 * d; p.typeface = Typeface.DEFAULT_BOLD
            c.drawText("16:17", 28 * d, 150 * d, p)
            // icons grid
            val cols = 4; val cell = w / cols
            val palette = intArrayOf(0xFFFF9500.toInt(), 0xFF34C759.toInt(), 0xFF0A84FF.toInt(), 0xFFFF2D55.toInt(),
                0xFFFFCC00.toInt(), 0xFF5856D6.toInt(), 0xFF30B0C7.toInt(), 0xFFFF3B30.toInt())
            var i = 0
            for (row in 0 until 4) for (col in 0 until cols) {
                val cx = cell * col + cell / 2; val cy = 260 * d + row * 110 * d
                p.color = palette[i++ % palette.size]
                c.drawRoundRect(cx - 30 * d, cy - 30 * d, cx + 30 * d, cy + 30 * d, 14 * d, 14 * d, p)
            }
            // dock
            p.color = 0x55FFFFFF
            c.drawRoundRect(16 * d, h - 110 * d, w - 16 * d, h - 16 * d, 30 * d, 30 * d, p)
            for (col in 0 until cols) {
                val cx = cell * col + cell / 2; val cy = h - 63 * d
                p.color = palette[(col + 3) % palette.size]
                c.drawRoundRect(cx - 30 * d, cy - 30 * d, cx + 30 * d, cy + 30 * d, 14 * d, 14 * d, p)
            }
        }
    }

    private fun blurredHome(ctx: Context): Bitmap {
        val dm = ctx.resources.displayMetrics
        val v = home(ctx)
        val full = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        v.measure(View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY))
        v.layout(0, 0, dm.widthPixels, dm.heightPixels)
        v.draw(Canvas(full))
        val small = Bitmap.createScaledBitmap(full, dm.widthPixels / 4, dm.heightPixels / 4, true)
        return DuoEffect.frost(small)
    }

    private fun compose(ctx: Context, tiltX: Float, tiltY: Float, alpha: Float): View {
        val fl = FrameLayout(ctx)
        fl.addView(home(ctx))
        val g = DuoGlassView(ctx)
        g.image = blurredHome(ctx)
        g.setTiltForTest(tiltX, tiltY)
        g.alpha = alpha
        fl.addView(g)
        return fl
    }

    @Test fun duo_1_sharp_home() = paparazzi.snapshot(home(paparazzi.context), "duo_1_sharp_home")
    @Test fun duo_2_glass() = paparazzi.snapshot(compose(paparazzi.context, 0f, 0f, 1f), "duo_2_glass")
    @Test fun duo_3_glass_tilt_left() = paparazzi.snapshot(compose(paparazzi.context, -1f, -0.6f, 1f), "duo_3_glass_tilt_left")
    @Test fun duo_4_glass_tilt_right() = paparazzi.snapshot(compose(paparazzi.context, 1f, 0.6f, 1f), "duo_4_glass_tilt_right")
    @Test fun duo_5_fading() = paparazzi.snapshot(compose(paparazzi.context, 0f, 0f, 0.45f), "duo_5_fading")
}
