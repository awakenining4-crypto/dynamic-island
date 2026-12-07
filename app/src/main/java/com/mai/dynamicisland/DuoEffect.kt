package com.mai.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.Executors

/**
 * "iPhone Duo" glass effect for the home screen.
 *
 * When the home screen appears (or the phone is unlocked) and "Glass effect" is on, a full-screen
 * blurred copy of the home screen is laid over it for a moment and then fades away, revealing the
 * sharp home screen. With "Tilt" on, the blurred layer slides a little as the phone is tilted.
 *
 * The picture comes from the accessibility screenshot (Android 11+). On older Android, or if the
 * screenshot fails, the home-screen wallpaper is used when the system lets us read it; otherwise a
 * soft frosted veil is shown instead.
 *
 * The overlay never takes touches (FLAG_NOT_TOUCHABLE) and is always removed: after the fade, when
 * the user leaves the home screen, and by a hard timeout.
 */
object DuoEffect {
    private const val TAG = "DuoEffect"
    const val HOLD_MS = 650L
    const val FADE_MS = 1400L
    const val HARD_TIMEOUT_MS = 4500L
    private const val RETRIGGER_GAP_MS = 1200L
    private val KNOWN_LAUNCHERS = setOf(
        "com.sec.android.app.launcher", "com.google.android.apps.nexuslauncher", "com.android.launcher3",
        "com.miui.home", "com.mi.android.globallauncher", "com.oppo.launcher", "com.android.launcher",
        "com.huawei.android.launcher", "com.transsion.XOSLauncher", "com.transsion.hilauncher",
        "com.motorola.launcher3", "com.nothing.launcher", "com.oneplus.launcher", "com.realme.launcher",
    )

    private val main = Handler(Looper.getMainLooper())
    private val blurPool = Executors.newSingleThreadExecutor()

    private var svc: AccessibilityService? = null
    private var wm: WindowManager? = null
    private var view: DuoGlassView? = null
    private var fadeTick: Runnable? = null
    private var receiversOn = false

    private var homePackages: Set<String> = emptySet()
    private var homePackagesAt = 0L
    @Volatile private var launcherWasVisible = false
    private var lastShownAt = 0L
    private var generation = 0
    private var capturing = false

    // ---------------- lifecycle (accessibility service) ----------------
    fun onServiceConnected(s: AccessibilityService) {
        svc = s
        wm = s.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (!receiversOn) {
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            try {
                if (Build.VERSION.SDK_INT >= 33) s.registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED)
                else s.registerReceiver(screenReceiver, f)
                receiversOn = true
            } catch (t: Throwable) { Log.w(TAG, "receiver", t) }
        }
        homePackagesAt = 0
    }

    fun onServiceGone(s: AccessibilityService) {
        if (svc !== s) return
        main.post { hide() }
        if (receiversOn) { try { s.unregisterReceiver(screenReceiver) } catch (_: Exception) {}; receiversOn = false }
        svc = null
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> main.post { hide() }
                Intent.ACTION_USER_PRESENT -> main.post { unlocked() }
                // Phones with no lock screen don't send USER_PRESENT.
                Intent.ACTION_SCREEN_ON -> main.postDelayed({
                    val c = svc ?: return@postDelayed
                    try {
                        val km = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                        if (!km.isKeyguardLocked) unlocked()
                    } catch (_: Throwable) {}
                }, 400)
            }
        }
    }

    /**
     * After unlock: if the launcher's own window event didn't already start the effect (it can fire
     * just before the keyguard goes away), and the home screen was the last thing in front, show it.
     */
    private fun unlocked() {
        if (launcherWasVisible) main.post { trigger("unlock") }
    }

    /**
     * Window-state events: detect the home screen coming to the front (or leaving it).
     * Uses only the event's package name, so the service doesn't need to read screen content.
     */
    fun onEvent(event: AccessibilityEvent?) {
        val s = svc ?: return
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: ""
        if (pkg == s.packageName) {
            // Our own settings / studio screen is in front: hide. Our overlay windows don't count.
            if (cls.startsWith(s.packageName) && cls.endsWith("Activity")) {
                launcherWasVisible = false
                main.post { if (view != null) hide() }
            }
            return
        }
        if (isTransient(pkg) || isDialogClass(cls)) return
        if (pkg in homes(s)) {
            val was = launcherWasVisible
            launcherWasVisible = true
            if (!was) main.post { trigger("home") }
        } else {
            launcherWasVisible = false
            main.post { if (view != null) hide() }
        }
    }

    private fun isDialogClass(cls: String): Boolean {
        val c = cls.lowercase()
        return c.contains("dialog") || c.contains("popup") || c.contains("toast")
    }

    // ---------------- detection helpers ----------------
    private fun glassOn(c: Context) = Prefs.sp(c).getBoolean(Prefs.DUO_GLASS, true)
    private fun tiltOn(c: Context) = Prefs.sp(c).getBoolean(Prefs.DUO_TILT, true)

    private fun homes(s: Context): Set<String> {
        val now = SystemClock.uptimeMillis()
        if (homePackages.isEmpty() || now - homePackagesAt > 60_000) {
            try {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                homePackages = s.packageManager.queryIntentActivities(i, PackageManager.MATCH_ALL)
                    .mapNotNull { it.activityInfo?.packageName }.toSet() + KNOWN_LAUNCHERS
            } catch (_: Throwable) {}
            homePackagesAt = now
        }
        return homePackages
    }

    /** System UI (shade, volume), keyboards and permission dialogs on top of home don't count as leaving it. */
    private fun isTransient(pkg: String): Boolean {
        if (pkg == "com.android.systemui" || pkg == "android") return true
        if (pkg.contains("inputmethod") || pkg.contains("keyboard") || pkg.contains("honeyboard")) return true
        if (pkg.contains("permissioncontroller")) return true
        return false
    }

    private fun screenOnAndUnlocked(c: Context): Boolean {
        return try {
            val pm = c.getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = c.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            pm.isInteractive && !km.isKeyguardLocked
        } catch (_: Throwable) { true }
    }

    // ---------------- show / hide ----------------
    private fun trigger(reason: String) {
        val s = svc ?: return
        if (!glassOn(s)) return
        if (!screenOnAndUnlocked(s)) return
        val now = SystemClock.uptimeMillis()
        if (now - lastShownAt < RETRIGGER_GAP_MS) return
        if (capturing) return
        removeOverlay()
        lastShownAt = now
        capturing = true
        val gen = ++generation
        Log.d(TAG, "trigger $reason")
        if (Build.VERSION.SDK_INT >= 30) {
            var done = false
            val fallback = Runnable {
                if (done || gen != generation) return@Runnable
                done = true
                capturing = false
                showFallback(s, gen)
            }
            main.postDelayed(fallback, 1200)
            try {
                s.takeScreenshot(Display.DEFAULT_DISPLAY, blurPool, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(shot: AccessibilityService.ScreenshotResult) {
                        val small = try { screenshotToSmall(shot) } catch (t: Throwable) { Log.w(TAG, "shot", t); null }
                        val blurred = small?.let { try { frost(it) } catch (t: Throwable) { null } }
                        main.post {
                            if (done || gen != generation) { blurred?.recycle(); return@post }
                            done = true
                            main.removeCallbacks(fallback)
                            capturing = false
                            if (blurred != null) show(s, blurred, gen) else showFallback(s, gen)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.d(TAG, "screenshot failed $errorCode")
                        main.post { fallback.run() }
                    }
                })
            } catch (t: Throwable) {
                Log.w(TAG, "takeScreenshot", t)
                fallback.run()
            }
        } else {
            capturing = false
            showFallback(s, gen)
        }
    }

    private fun showFallback(s: AccessibilityService, gen: Int) {
        if (gen != generation) return
        blurPool.execute {
            val wall = try { wallpaperSmall(s) } catch (t: Throwable) { null }
            val blurred = wall?.let { try { frost(it) } catch (t: Throwable) { null } }
            main.post {
                if (gen != generation) { blurred?.recycle(); return@post }
                show(s, blurred, gen)
            }
        }
    }

    private fun show(s: AccessibilityService, bmp: Bitmap?, gen: Int) {
        if (gen != generation) { bmp?.recycle(); return }
        if (!glassOn(s)) { bmp?.recycle(); return }
        val w = wm ?: return
        removeOverlay()
        try {
            val v = DuoGlassView(s)
            v.image = bmp
            val (sw, sh) = realSize()
            val p = WindowManager.LayoutParams(
                sw, sh, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 28) {
                p.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= 30) p.setFitInsetsTypes(0)
            p.title = "DynamicIslandGlass"
            w.addView(v, p)
            view = v
            if (tiltOn(s)) v.startTilt(s)
            startFade(v)
        } catch (t: Throwable) {
            Log.w(TAG, "show failed", t)
            view = null
            bmp?.recycle()
        }
    }

    private var hardStop: Runnable? = null

    /**
     * Hold, then fade out, then remove. Driven by the clock (not ValueAnimator) so the phone's
     * "animator duration scale" setting can't make it vanish early or stretch it.
     */
    private fun startFade(v: DuoGlassView) {
        val t0 = SystemClock.uptimeMillis()
        fadeTick?.let { main.removeCallbacks(it) }
        val tick = object : Runnable {
            override fun run() {
                if (view !== v) return
                val t = SystemClock.uptimeMillis() - t0
                if (t < HOLD_MS) {
                    v.alpha = 1f
                } else {
                    val f = ((t - HOLD_MS).toFloat() / FADE_MS).coerceIn(0f, 1f)
                    // smooth ease in-out
                    v.alpha = 1f - (f * f * (3f - 2f * f))
                    if (f >= 1f) { removeOverlay(); return }
                }
                main.postDelayed(this, 16)
            }
        }
        fadeTick = tick
        main.post(tick)
        hardStop?.let { main.removeCallbacks(it) }
        val stop = Runnable { if (view === v) { Log.d(TAG, "hard timeout"); hide() } }
        hardStop = stop
        main.postDelayed(stop, HARD_TIMEOUT_MS)
    }

    /** Cancels anything pending and removes the overlay. Safe to call from any thread. */
    fun hide() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { hide() }; return }
        generation++
        capturing = false
        removeOverlay()
    }

    private fun removeOverlay() {
        fadeTick?.let { main.removeCallbacks(it) }
        fadeTick = null
        hardStop?.let { main.removeCallbacks(it) }
        hardStop = null
        val v = view ?: return
        v.stopTilt()
        try { wm?.removeViewImmediate(v) } catch (t: Throwable) {
            try { wm?.removeView(v) } catch (_: Throwable) {}
        }
        view = null
        v.image?.let { if (!it.isRecycled) it.recycle() }
        v.image = null
    }

    fun onConfigurationChanged() = main.post { hide() }

    @Suppress("DEPRECATION")
    private fun realSize(): Pair<Int, Int> = try {
        val dm = DisplayMetrics(); wm!!.defaultDisplay.getRealMetrics(dm); dm.widthPixels to dm.heightPixels
    } catch (t: Throwable) { 1080 to 1920 }

    // ---------------- pictures ----------------
    @android.annotation.TargetApi(30)
    private fun screenshotToSmall(shot: AccessibilityService.ScreenshotResult): Bitmap? {
        val hb = shot.hardwareBuffer
        try {
            val wrapped = Bitmap.wrapHardwareBuffer(hb, shot.colorSpace) ?: return null
            // Copy into a software bitmap first (a software Canvas can't draw hardware bitmaps).
            val src = if (wrapped.config == Bitmap.Config.HARDWARE) wrapped.copy(Bitmap.Config.ARGB_8888, false) else wrapped
            if (src == null) { wrapped.recycle(); return null }
            val w = (src.width / 4).coerceAtLeast(1); val h = (src.height / 4).coerceAtLeast(1)
            val small = Bitmap.createScaledBitmap(src, w, h, true)
            if (src !== wrapped) src.recycle()
            wrapped.recycle()
            return small
        } finally {
            hb.close()
        }
    }

    /** Home wallpaper, only if the system lets a normal app read it (often blocked on Android 13+). */
    private fun wallpaperSmall(c: Context): Bitmap? {
        // Since Android 13 the wallpaper is only readable by privileged apps; don't show the built-in default.
        if (Build.VERSION.SDK_INT >= 33) return null
        val wpm = WallpaperManager.getInstance(c) ?: return null
        val d = try { wpm.drawable } catch (t: Throwable) { return null } ?: return null
        val (sw, sh) = realSize()
        val w = (sw / 4).coerceAtLeast(1); val h = (sh / 4).coerceAtLeast(1)
        val iw = d.intrinsicWidth; val ih = d.intrinsicHeight
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        if (iw > 0 && ih > 0) {
            // center-crop like the launcher does
            val k = maxOf(w.toFloat() / iw, h.toFloat() / ih)
            val dw = (iw * k).toInt(); val dh = (ih * k).toInt()
            d.bounds = Rect((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2)
        } else d.bounds = Rect(0, 0, w, h)
        d.draw(cv)
        return out
    }

    /** Heavy frosted-glass blur on a small bitmap: three box-blur passes (~Gaussian). */
    fun frost(small: Bitmap): Bitmap {
        val w = small.width; val h = small.height
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val r = (minOf(w, h) / 22).coerceIn(3, 14)
        boxBlur(px, w, h, r)
        boxBlur(px, w, h, r)
        boxBlur(px, w, h, r)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        if (out !== small) small.recycle()
        return out
    }

    private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(px.size)
        val div = 2 * r + 1
        // horizontal
        for (y in 0 until h) {
            val row = y * w
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (i in -r..r) {
                val c = px[row + i.coerceIn(0, w - 1)]
                a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
            for (x in 0 until w) {
                tmp[row + x] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
                val add = px[row + (x + r + 1).coerceAtMost(w - 1)]
                val sub = px[row + (x - r).coerceAtLeast(0)]
                a += (add ushr 24) - (sub ushr 24)
                rr += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                g += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                b += (add and 0xFF) - (sub and 0xFF)
            }
        }
        // vertical
        for (x in 0 until w) {
            var a = 0; var rr = 0; var g = 0; var b = 0
            for (i in -r..r) {
                val c = tmp[i.coerceIn(0, h - 1) * w + x]
                a += c ushr 24; rr += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF
            }
            for (y in 0 until h) {
                px[y * w + x] = ((a / div) shl 24) or ((rr / div) shl 16) or ((g / div) shl 8) or (b / div)
                val add = tmp[(y + r + 1).coerceAtMost(h - 1) * w + x]
                val sub = tmp[(y - r).coerceAtLeast(0) * w + x]
                a += (add ushr 24) - (sub ushr 24)
                rr += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                g += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                b += (add and 0xFF) - (sub and 0xFF)
            }
        }
    }
}

/** Full-screen blurred layer. Oversized a little so it can slide with the tilt without showing edges. */
class DuoGlassView(ctx: Context) : View(ctx), SensorEventListener {
    companion object {
        const val OVERSCAN = 1.16f
        /** Tilt of this many degrees moves the layer all the way. */
        const val FULL_TILT_DEG = 22f
    }

    var image: Bitmap? = null
        set(value) { field = value; invalidate() }
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dst = android.graphics.RectF()
    private val veil = Paint()

    private var sm: SensorManager? = null
    private var sensor: Sensor? = null
    private var baseX = Float.NaN
    private var baseY = Float.NaN
    private var targetX = 0f
    private var targetY = 0f
    private var curX = 0f
    private var curY = 0f
    private val rot = FloatArray(9)
    private val gravity = FloatArray(3)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val img = image
        val maxDx = w * (OVERSCAN - 1f) / 2f * 0.9f
        val maxDy = h * (OVERSCAN - 1f) / 2f * 0.9f
        // ease toward the sensor target for smooth motion
        curX += (targetX - curX) * 0.25f
        curY += (targetY - curY) * 0.25f
        val dx = (curX * maxDx).coerceIn(-maxDx, maxDx)
        val dy = (curY * maxDy).coerceIn(-maxDy, maxDy)
        if (img != null && !img.isRecycled) {
            val k = maxOf(w / img.width, h / img.height) * OVERSCAN
            val dw = img.width * k; val dh = img.height * k
            val left = (w - dw) / 2f + dx; val top = (h - dh) / 2f + dy
            dst.set(left, top, left + dw, top + dh)
            c.drawBitmap(img, null, dst, paint)
            // light frosted tint
            veil.color = 0x14FFFFFF
            c.drawRect(0f, 0f, w, h, veil)
        } else {
            // No picture available: soft frosted veil with a gentle diagonal shade that moves with the tilt.
            veil.shader = android.graphics.LinearGradient(
                dx, dy, w + dx, h + dy, 0xB3F4F4F8.toInt(), 0x99DCDCE6.toInt(), android.graphics.Shader.TileMode.CLAMP
            )
            c.drawRect(0f, 0f, w, h, veil)
            veil.shader = null
        }
        if (Math.abs(targetX - curX) > 0.002f || Math.abs(targetY - curY) > 0.002f) postInvalidateOnAnimation()
    }

    // ---------------- tilt ----------------
    fun startTilt(c: Context) {
        val s = c.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val sn = s.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: s.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: s.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: s.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sm = s; sensor = sn
        baseX = Float.NaN; baseY = Float.NaN
        try { s.registerListener(this, sn, SensorManager.SENSOR_DELAY_GAME) } catch (_: Throwable) {}
    }

    fun stopTilt() {
        try { sm?.unregisterListener(this) } catch (_: Throwable) {}
        sm = null; sensor = null
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopTilt()
    }

    @Suppress("DEPRECATION")
    override fun onSensorChanged(e: SensorEvent) {
        // Gravity direction in device coordinates (unit vector, points up when the phone lies flat).
        var gx: Float; var gy: Float
        if (e.sensor.type == Sensor.TYPE_ACCELEROMETER || e.sensor.type == Sensor.TYPE_GRAVITY) {
            for (i in 0 until 3) gravity[i] = gravity[i] * 0.8f + e.values[i] * 0.2f
            gx = gravity[0] / SensorManager.GRAVITY_EARTH
            gy = gravity[1] / SensorManager.GRAVITY_EARTH
        } else {
            try {
                SensorManager.getRotationMatrixFromVector(rot, e.values)
            } catch (_: Throwable) { return }
            // Last row of the rotation matrix = world "up" expressed in device coordinates.
            gx = rot[6]; gy = rot[7]
        }
        // Turn into screen coordinates (x right, y down) for the current display rotation.
        val rotation = display?.rotation ?: Surface.ROTATION_0
        val sx: Float; val sy: Float
        when (rotation) {
            Surface.ROTATION_90 -> { sx = gy; sy = gx }
            Surface.ROTATION_180 -> { sx = -gx; sy = gy }
            Surface.ROTATION_270 -> { sx = -gy; sy = -gx }
            else -> { sx = gx; sy = -gy }
        }
        if (baseX.isNaN()) { baseX = sx; baseY = sy }
        val full = Math.sin(Math.toRadians(FULL_TILT_DEG.toDouble())).toFloat()
        val nx = (sx - baseX) / full
        val ny = (sy - baseY) / full
        // slowly follow the user's resting angle so it re-centres over time
        baseX += (sx - baseX) * 0.004f
        baseY += (sy - baseY) * 0.004f
        targetX = nx.coerceIn(-1f, 1f)
        targetY = ny.coerceIn(-1f, 1f)
        postInvalidateOnAnimation()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Test hook: place the layer as if the phone were tilted (values -1..1). */
    fun setTiltForTest(x: Float, y: Float) {
        targetX = x; targetY = y; curX = x; curY = y
        invalidate()
    }
}
