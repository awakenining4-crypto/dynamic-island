package com.mai.dynamicisland

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.WindowManager

/**
 * Owns the overlay window. Hosted by the AccessibilityService (preferred: it can draw over the
 * status bar with no extra permission) or, as a fallback, by the notification listener using
 * "display over other apps".
 */
object Island : IslandActions {
    private const val TAG = "Island"
    const val PRIO_OVERLAY = 1
    const val PRIO_A11Y = 2

    private val main = Handler(Looper.getMainLooper())
    private var host: Context? = null
    private var hostPrio = 0
    private var wm: WindowManager? = null
    private var view: IslandView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var settings: IslandSettings? = null

    var media: MediaInfo? = null; private set
    private var realMedia: MediaInfo? = null
    var mediaControl: ((String) -> Unit)? = null
    var mediaOpen: PendingIntent? = null
    private var battery = -1
    private var charging = false
    private var batteryRegistered = false
    private val queue = ArrayDeque<NotifItem>()
    private var call: NotifItem? = null
    var statusListener: (() -> Unit)? = null

    val hostName: String get() = when (hostPrio) { PRIO_A11Y -> "accessibility"; PRIO_OVERLAY -> "overlay"; else -> "none" }
    val isShowing: Boolean get() = view != null

    // ---------------- hosting ----------------
    fun attach(ctx: Context, prio: Int) = main.post {
        try {
            if (host != null && hostPrio >= prio) {
                if (view == null && (settings ?: Prefs.load(ctx)).enabled) addWindow()
                return@post
            }
            if (host != null) removeWindow()
            host = ctx; hostPrio = prio
            wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val sp = Prefs.sp(ctx)
            sp.unregisterOnSharedPreferenceChangeListener(prefListener)
            sp.registerOnSharedPreferenceChangeListener(prefListener)
            settings = IslandSettings(sp)
            registerBattery(ctx.applicationContext)
            if (settings!!.enabled) addWindow()
        } catch (t: Throwable) { Log.w(TAG, "attach failed", t) }
        statusListener?.invoke()
    }

    fun detach(ctx: Context) = main.post {
        if (host !== ctx) return@post
        removeWindow()
        host = null; hostPrio = 0
        // fall back to overlay mode if possible
        IslandNotificationService.instance?.let { tryOverlayHost(it) }
        statusListener?.invoke()
    }

    fun tryOverlayHost(ctx: Context) {
        if (canDrawOverlays(ctx) && hostPrio < PRIO_OVERLAY) attach(ctx, PRIO_OVERLAY)
    }

    fun canDrawOverlays(ctx: Context) = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, _ ->
        main.post {
            val s = IslandSettings(sp)
            settings = s
            if (!s.enabled) { removeWindow(); statusListener?.invoke(); return@post }
            if (view == null) addWindow() else view?.applySettings(s)
            statusListener?.invoke()
        }
    }

    private fun windowType(): Int = when {
        hostPrio == PRIO_A11Y -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        Build.VERSION.SDK_INT >= 26 -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_SYSTEM_ERROR
    }

    private fun addWindow() {
        val ctx = host ?: return
        val w = wm ?: return
        if (view != null) {
            if (view!!.isAttachedToWindow) { view!!.refresh(false); return }
            dropView(view!!); view = null; lp = null
        }
        try {
            val v = IslandView(ctx, this)
            v.settings = settings ?: Prefs.load(ctx)
            v.updateScreen(screenWidth())
            v.media = media; v.battery = battery; v.charging = charging; v.notifCall = call?.takeIf { !it.incoming }
            val p = WindowManager.LayoutParams(
                10, 10, windowType(),
                compactFlags(),
                PixelFormat.TRANSLUCENT
            )
            p.gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 28) {
                p.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            p.title = "DynamicIsland"
            lp = p
            view = v
            w.addView(v, p)
            v.refresh(false)
        } catch (t: Throwable) {
            Log.w(TAG, "addView failed", t)
            view = null; lp = null
        }
    }

    private fun dropView(v: android.view.View) {
        val w = wm ?: return
        if (!v.isAttachedToWindow) return
        try { w.removeViewImmediate(v) } catch (t: Throwable) {
            try { w.removeView(v) } catch (t2: Throwable) { Log.w(TAG, "remove failed", t2) }
        }
    }

    /** Never lose a still-attached window: that would let us add a second pill on top of the first. */
    private fun removeWindow() {
        val v = view ?: return
        dropView(v)
        main.removeCallbacks(autoCollapse)
        if (v.isAttachedToWindow) { Log.w(TAG, "window still attached; keeping the same pill"); return }
        view = null; lp = null
    }

    private fun compactFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    /** Expanded panels can take the Back key; compact never steals keys or blocks the rest of the screen. */
    private fun setPanelOpen(open: Boolean) {
        val v = view ?: return; val p = lp ?: return
        var flags = compactFlags()
        if (open) flags = flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        if (v.hiddenByUser) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.flags = flags
        v.isFocusable = open
        v.isFocusableInTouchMode = open
        try { wm?.updateViewLayout(v, p) } catch (_: Throwable) {}
        if (open) v.requestFocus()
    }

    @Suppress("DEPRECATION")
    private fun screenWidth(): Int = try {
        val dm = DisplayMetrics(); wm!!.defaultDisplay.getRealMetrics(dm); dm.widthPixels
    } catch (t: Throwable) { host?.resources?.displayMetrics?.widthPixels ?: 1080 }

    fun relayout() = main.post { view?.updateScreen(screenWidth()) }

    override fun onBoundsNeeded(r: RectF) {
        val v = view ?: return
        val p = lp ?: return
        val sw = screenWidth(); val sh = screenHeight()
        val x = r.left.toInt().coerceIn(0, maxOf(0, sw - 1))
        val y = r.top.toInt().coerceIn(-sh / 4, sh - 8)
        val w = maxOf(1, Math.ceil(r.width().toDouble()).toInt()).coerceAtMost(sw)
        val h = maxOf(1, Math.ceil(r.height().toDouble()).toInt()).coerceAtMost((sh * 0.7f).toInt().coerceAtLeast(80))
        if (p.x == x && p.y == y && p.width == w && p.height == h) return
        p.x = x; p.y = y; p.width = w; p.height = h
        try { wm?.updateViewLayout(v, p) } catch (t: Throwable) { Log.w(TAG, "update failed", t) }
    }

    @Suppress("DEPRECATION")
    private fun screenHeight(): Int = try {
        val dm = DisplayMetrics(); wm!!.defaultDisplay.getRealMetrics(dm); dm.heightPixels
    } catch (t: Throwable) { host?.resources?.displayMetrics?.heightPixels ?: 1920 }

    private fun setTouchable(on: Boolean) {
        val v = view ?: return; val p = lp ?: return
        val f = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        p.flags = if (on) p.flags and f.inv() else p.flags or f
        try { wm?.updateViewLayout(v, p) } catch (_: Throwable) {}
    }

    private fun unhide() { view?.let { if (it.hiddenByUser) { it.setHidden(false); setTouchable(true) } } }

    // ---------------- events ----------------
    private val autoCollapse = Runnable { closePanel() }

    private fun schedule(ms: Long) { main.removeCallbacks(autoCollapse); main.postDelayed(autoCollapse, ms) }

    fun onNotification(n: NotifItem) = main.post {
        val s = settings ?: return@post
        val v = view ?: return@post
        if (n.isCall) { onCall(n); return@post }
        if (!s.notif) return@post
        unhide()
        if (v.mode == Mode.NOTIF || v.mode == Mode.CALL || v.mode == Mode.CHARGE) {
            if (v.mode == Mode.NOTIF && v.notif?.key == n.key) { v.expand(Mode.NOTIF, n); setPanelOpen(true); schedule(s.duration * 1000L); return@post }
            queue.removeAll { it.key == n.key }; queue.addLast(n); while (queue.size > 5) queue.removeFirst(); return@post
        }
        v.expand(Mode.NOTIF, n); setPanelOpen(true)
        schedule(s.duration * 1000L)
    }

    private fun onCall(n: NotifItem) {
        val s = settings ?: return
        val app = host
        if (n.incoming && app != null && Dnd.suppressCall(app, n.pkg)) return
        if (!s.call) return
        val v = view ?: return
        call = n
        unhide()
        if (n.incoming) {
            v.notifCall = null
            v.expand(Mode.CALL, n); setPanelOpen(false)
            main.removeCallbacks(autoCollapse)
        } else {
            v.notifCall = n
            if (v.mode == Mode.CALL) v.collapse() else v.refresh()
        }
    }

    fun onNotificationRemoved(key: String) = main.post {
        queue.removeAll { it.key == key }
        val v = view
        if (call?.key == key) {
            call = null
            v?.notifCall = null
            if (v?.mode == Mode.CALL) v.collapse() else v?.refresh()
        }
        if (v?.mode == Mode.NOTIF && v.notif?.key == key) v.collapse()
    }

    fun onMedia(m: MediaInfo?) = main.post {
        realMedia = m
        if (media?.fake == true && m == null) return@post
        val wasPlaying = media?.playing == true
        media = m
        val v = view ?: return@post
        v.media = m
        if (m?.playing == true && !wasPlaying) unhide()
        v.refresh()
        v.invalidate()
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val lvl = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    battery = if (lvl >= 0 && scale > 0) lvl * 100 / scale else -1
                    val nowCharging = plugged || st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
                    val started = nowCharging && !charging
                    charging = nowCharging
                    view?.let { v ->
                        v.battery = battery; v.charging = charging
                        if (started && settings?.charge == true && v.mode == Mode.COMPACT && batteryRegisteredFor > 1500) {
                            unhide(); v.expand(Mode.CHARGE); setPanelOpen(true); schedule(2600)
                        } else v.refresh()
                        v.invalidate()
                    }
                }
            }
        }
    }
    private var batteryRegAt = 0L
    private val batteryRegisteredFor get() = System.currentTimeMillis() - batteryRegAt

    private fun registerBattery(app: Context) {
        if (batteryRegistered) return
        try {
            batteryRegAt = System.currentTimeMillis()
            app.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            batteryRegistered = true
        } catch (t: Throwable) { Log.w(TAG, "battery", t) }
    }

    private fun openClips() {
        val ctx = host ?: return
        val v = view ?: return
        if (v.mode == Mode.CLIPS) { closePanel(); return }
        unhide()
        Thread {
            val list = try { Clips.list(ctx) } catch (t: Throwable) { Log.w(TAG, "list clips", t); emptyList() }
            main.post {
                view?.let {
                    it.clips = list; it.clipScroll = 0f; it.expand(Mode.CLIPS)
                    setPanelOpen(true)
                    pokeIdle()
                }
            }
        }.start()
    }

    override fun onClosePanel() { closePanel() }
    override fun onPanelUsed() { pokeIdle() }

    fun closePanel() {
        main.removeCallbacks(autoCollapse)
        val v = view ?: return
        setPanelOpen(false)
        v.collapse()
    }

    fun onLowMemory() = main.post {
        Clips.stop()
        closePanel()
    }

    private fun pokeIdle() {
        main.removeCallbacks(autoCollapse)
        if (view?.mode == Mode.CLIPS && !Clips.playing) schedule(10_000)
    }

    // ---------------- gestures ----------------
    override fun onTap(mode: Mode, hit: String?) {
        val v = view ?: return
        when (mode) {
            Mode.COMPACT -> when {
                hit == "clips" -> openClips()
                v.compact == Compact.MEDIA -> { v.expand(Mode.MEDIA); setPanelOpen(true); schedule(6000) }
                v.compact == Compact.CALL -> { send(call?.intent); }
                v.compact == Compact.CHARGE -> { v.expand(Mode.CHARGE); setPanelOpen(true); schedule(2600) }
                media != null && settings?.media == true -> { v.expand(Mode.MEDIA); setPanelOpen(true); schedule(6000) }
                else -> v.bounce()
            }
            Mode.NOTIF -> { send(v.notif?.intent); v.collapse() }
            Mode.MEDIA -> when (hit) {
                "play", "next", "prev" -> {
                    val m = media
                    if (m?.fake == true) {
                        if (hit == "play") { val nm = MediaInfo(m.title, m.artist, m.art, !m.playing, m.pkg, true); media = nm; v.media = nm; v.invalidate() }
                    } else mediaControl?.invoke(hit)
                    schedule(6000)
                }
                else -> { send(mediaOpen); v.collapse() }
            }
            Mode.CHARGE -> v.collapse()
            Mode.CALL -> when (hit) {
                "answer" -> send(call?.answer ?: call?.intent)
                "decline" -> send(call?.decline)
                else -> send(call?.intent)
            }
            Mode.CLIPS -> when {
                hit == "close" -> closePanel()
                hit == "stop" -> { Clips.stop(); pokeIdle(); v.invalidate() }
                hit?.startsWith("clip:") == true -> {
                    val i = hit.removePrefix("clip:").toIntOrNull() ?: return
                    val clip = v.clips.getOrNull(i) ?: return
                    main.removeCallbacks(autoCollapse)
                    try {
                        Clips.play(host ?: return, clip) {
                            main.post {
                                view?.invalidate()
                                if (view?.mode == Mode.CLIPS) closePanel()
                            }
                        }
                    } catch (t: Throwable) { Log.w(TAG, "clip play", t); pokeIdle() }
                    v.invalidate()
                }
                else -> pokeIdle()
            }
        }
    }

    override fun onLongPress(mode: Mode) {
        val v = view ?: return
        if (mode != Mode.COMPACT) return
        if (media != null && settings?.media != false) { v.expand(Mode.MEDIA); setPanelOpen(true); schedule(7000) }
        else { v.expand(Mode.CHARGE); setPanelOpen(true); schedule(2600) }
    }

    override fun onSwipeUp(mode: Mode) {
        val v = view ?: return
        main.removeCallbacks(autoCollapse)
        if (mode == Mode.COMPACT) {
            // hide until something new happens
            v.setHidden(true); setTouchable(false)
        } else closePanel()
    }

    override fun onCollapsed() {
        val v = view ?: return
        if (call?.incoming == true) { main.postDelayed({ call?.let { if (it.incoming && view?.mode == Mode.COMPACT) { view?.expand(Mode.CALL, it); setPanelOpen(false) } } }, 200); return }
        val next = queue.removeFirstOrNull() ?: return
        main.postDelayed({
            if (view?.mode == Mode.COMPACT) { view?.expand(Mode.NOTIF, next); setPanelOpen(true); schedule((settings?.duration ?: 4) * 1000L) }
        }, 220)
    }

    private fun send(pi: PendingIntent?) {
        if (pi == null) return
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val opts = android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                pi.send(host, 0, null, null, null, null, opts.toBundle())
            } else pi.send()
        } catch (t: Throwable) { Log.w(TAG, "send failed", t) }
    }

    // ---------------- demo (settings screen "Try it") ----------------
    fun demoNotification(ctx: Context) = onNotification(
        NotifItem("demo-${System.currentTimeMillis()}", ctx.packageName, "Mai 💕", "Your island is pink and ready! Tap to open.", demoAvatar(), null)
    )

    fun demoMedia() = main.post {
        val m = MediaInfo("Pink Pony Club", "Chappell Roan", demoArt(), true, "demo", fake = true)
        media = m
        view?.let { it.media = m; unhide(); it.refresh(); it.expand(Mode.MEDIA); setPanelOpen(true); schedule(6000) }
        main.postDelayed({ if (media?.fake == true) { media = realMedia; view?.media = realMedia; view?.refresh() } }, 15000)
    }

    fun demoCharge() = main.post { view?.let { unhide(); it.expand(Mode.CHARGE); setPanelOpen(true); schedule(2600) } }

    private fun demoAvatar(): Bitmap {
        val b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 96f, 96f, 0xFFFFB3D9.toInt(), 0xFFFF2D8A.toInt(), Shader.TileMode.CLAMP)
        c.drawCircle(48f, 48f, 48f, p)
        p.shader = null; p.color = Color.WHITE; p.textSize = 46f; p.isFakeBoldText = true
        c.drawText("M", 48f - p.measureText("M") / 2, 64f, p)
        return b
    }

    private fun demoArt(): Bitmap {
        val b = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 128f, 128f, 0xFFFF8DC7.toInt(), 0xFF8E3BFF.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 128f, 128f, p)
        p.shader = null; p.color = 0x66FFFFFF
        c.drawCircle(64f, 64f, 34f, p)
        p.color = Color.WHITE
        c.drawCircle(64f, 64f, 10f, p)
        return b
    }
}
