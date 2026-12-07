package com.mai.dynamicisland

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.Interpolator
import kotlin.math.*

/** Damped spring curve: quick, with a small iOS-like overshoot. Cheap to evaluate. */
class SpringInterpolator(private val damping: Float, private val freq: Float) : Interpolator {
    override fun getInterpolation(t: Float): Float =
        if (t >= 1f) 1f else (1f - exp(-damping * t) * cos(freq * t))
}

enum class Mode { COMPACT, NOTIF, MEDIA, CHARGE, CALL, CLIPS }
enum class Compact { NONE, MEDIA, CHARGE, CALL }

interface IslandActions {
    fun onTap(mode: Mode, hit: String?)
    fun onLongPress(mode: Mode)
    fun onSwipeUp(mode: Mode)
    fun onCollapsed()
    fun onClosePanel()
    fun onPanelUsed()
    /** Window must cover [r] (screen coordinates). */
    fun onBoundsNeeded(r: RectF)
}

/**
 * The pill. Everything is drawn on one Canvas (no child views) so it stays light on old phones.
 * All geometry is in screen coordinates; we subtract the window origin when drawing.
 */
@SuppressLint("ViewConstructor")
class IslandView(ctx: Context, private val actions: IslandActions) : View(ctx) {
    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    var settings: IslandSettings = Prefs.load(ctx)
    var screenW = resources.displayMetrics.widthPixels
    var mode = Mode.COMPACT; private set
    var compact = Compact.NONE; private set
    var notif: NotifItem? = null; private set
    var media: MediaInfo? = null
    var battery = -1
    var charging = false
    var hiddenByUser = false
    var clips: List<Clips.Clip> = emptyList()
    var clipScroll = 0f

    private val cur = RectF()
    private val from = RectF()
    private val to = RectF()
    private var curR = 0f; private var fromR = 0f; private var toR = 0f
    private var contentAlpha = 1f
    private var anim: ValueAnimator? = null
    private var shownMode = Mode.COMPACT // content being drawn (lags during collapse fade)
    private var shownCompact = Compact.NONE
    private val loc = IntArray(2)

    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textSize = dp(15f) }
    private val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = dp(13f) }
    private val small = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD; textSize = dp(12f) }
    private var shader: LinearGradient? = null
    private val shaderM = Matrix()
    private val path = Path()
    private val tmp = RectF()
    private val hits = LinkedHashMap<String, RectF>()

    init {
        isClickable = true
        applySettings(settings, animate = false)
    }

    fun applySettings(s: IslandSettings, animate: Boolean = true) {
        settings = s
        val c = s.color
        shader = if (s.gradient) LinearGradient(0f, 0f, 1f, 1f, lighten(c, 0.22f), darken(c, 0.12f), Shader.TileMode.CLAMP) else null
        pill.shader = shader
        pill.color = c
        refresh(animate)
    }

    fun updateScreen(w: Int) { screenW = w; refresh(false) }

    // ---------- geometry ----------
    private fun clipsSlot(h: Float = dp(settings.height.toFloat())) = if (settings.clips) h * 1.15f else 0f
    private fun compactWidthExtra(k: Compact) =
        (if (k == Compact.NONE) 0f else dp(settings.height * 1.5f)) + clipsSlot()

    private fun compactRect(k: Compact, out: RectF) {
        val w = dp(settings.width.toFloat()) + compactWidthExtra(k)
        val h = dp(settings.height.toFloat())
        val cx = centerX()
        val top = dp(settings.offsetY.toFloat())
        val left = (cx - w / 2f).coerceIn(dp(4f), max(dp(4f), screenW - w - dp(4f)))
        out.set(left, top, left + w, top + h)
    }

    private fun centerX() = screenW * (settings.hpos / 100f)

    private fun expandedRect(m: Mode, out: RectF) {
        val w = min(screenW - dp(20f), dp(400f))
        val h = dp(when (m) {
            Mode.NOTIF -> 74f; Mode.MEDIA -> 150f; Mode.CHARGE -> 58f; Mode.CALL -> 82f
            Mode.CLIPS -> {
                val rows = if (clips.isEmpty()) 1 else min(clips.size, 5)
                50f + 44f * rows + if (clips.size > 5) 8f else 0f
            }
            else -> settings.height.toFloat()
        })
        val left = (centerX() - w / 2f).coerceIn(dp(10f), max(dp(10f), screenW - w - dp(10f)))
        val top = dp(settings.offsetY.toFloat())
        out.set(left, top, left + w, top + h)
    }

    private fun computeCompact(): Compact = when {
        notifCall != null && settings.call -> Compact.CALL
        media?.playing == true && settings.media -> Compact.MEDIA
        charging && settings.charge -> Compact.CHARGE
        else -> Compact.NONE
    }

    /** an ongoing (already answered) call shown in compact */
    var notifCall: NotifItem? = null

    // ---------- state changes ----------
    fun refresh(animate: Boolean = true) {
        val k = computeCompact()
        if (mode == Mode.COMPACT) {
            val changed = k != compact
            compact = k
            compactRect(k, tmp)
            if (!animate || cur.isEmpty) { snap(tmp, tmp.height() / 2f); shownCompact = k; actions.onBoundsNeeded(cur) }
            else if (changed || tmp != to) animateTo(tmp, tmp.height() / 2f, expand = false)
        } else {
            compact = k
            expandedRect(mode, tmp)
            if (tmp != to) animateTo(tmp, cornerFor(mode), expand = true)
        }
        invalidate()
    }

    private fun cornerFor(m: Mode) = if (m == Mode.COMPACT) dp(settings.height / 2f) else dp(30f)

    fun expand(m: Mode, item: NotifItem? = null) {
        hiddenByUser = false
        mode = m
        notif = item
        expandedRect(m, tmp)
        animateTo(tmp, cornerFor(m), expand = true)
        if (settings.notif || m != Mode.NOTIF) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun collapse() {
        compact = computeCompact()
        compactRect(compact, tmp)
        if (mode == Mode.COMPACT) {
            snap(tmp, tmp.height() / 2f)
            shownCompact = compact
            actions.onBoundsNeeded(RectF(cur).apply { inset(-dp(2f), -dp(2f)) })
            invalidate()
            return
        }
        mode = Mode.COMPACT
        animateTo(tmp, tmp.height() / 2f, expand = false)
    }

    /** Jump straight to a state with no animation (used for previews/screenshots). */
    fun snapTo(m: Mode, item: NotifItem? = null) {
        mode = m; notif = item
        compact = computeCompact()
        if (m == Mode.COMPACT) compactRect(compact, tmp) else expandedRect(m, tmp)
        snap(tmp, if (m == Mode.COMPACT) tmp.height() / 2f else cornerFor(m))
        shownCompact = compact
        invalidate()
    }

    fun setHidden(h: Boolean) { hiddenByUser = h; alpha = if (h) 0f else 1f }

    private fun snap(r: RectF, radius: Float) {
        anim?.cancel()
        cur.set(r); to.set(r); curR = radius; toR = radius; contentAlpha = 1f
        shownMode = mode
    }

    private fun animateTo(target: RectF, radius: Float, expand: Boolean) {
        anim?.cancel()
        from.set(cur); fromR = curR
        to.set(target); toR = radius
        val prevShown = shownMode
        val switchingContent = prevShown != mode
        // window must hold start, end and the spring overshoot
        tmp.set(from); tmp.union(to)
        val pad = max(abs(to.width() - from.width()), abs(to.height() - from.height())) * 0.12f + dp(6f)
        tmp.inset(-pad, -pad)
        actions.onBoundsNeeded(RectF(tmp))
        val a = ValueAnimator.ofFloat(0f, 1f)
        a.duration = if (expand) 560 else 460
        a.interpolator = if (expand) SpringInterpolator(7.2f, 9.5f) else SpringInterpolator(9f, 9f)
        a.addUpdateListener {
            val f = it.animatedValue as Float
            cur.set(lerp(from.left, to.left, f), lerp(from.top, to.top, f), lerp(from.right, to.right, f), lerp(from.bottom, to.bottom, f))
            curR = max(0f, lerp(fromR, toR, f))
            val lin = it.animatedFraction
            // old content fades out quickly, new content fades in after the shape has mostly grown
            if (switchingContent || shownCompact != compact) {
                if (lin < 0.25f) contentAlpha = 1f - lin / 0.25f
                else { shownMode = mode; shownCompact = compact; contentAlpha = ((lin - 0.35f) / 0.4f).coerceIn(0f, 1f) }
            }
            invalidate()
        }
        a.addListener(object : AnimatorListenerAdapter() {
            var cancelled = false
            override fun onAnimationCancel(animation: Animator) { cancelled = true }
            override fun onAnimationEnd(animation: Animator) {
                if (cancelled) return
                cur.set(to); curR = toR; contentAlpha = 1f; shownMode = mode; shownCompact = compact
                actions.onBoundsNeeded(RectF(cur).apply { inset(-dp(2f), -dp(2f)) })
                if (mode == Mode.COMPACT) actions.onCollapsed()
                invalidate()
            }
        })
        anim = a
        a.start()
    }

    private fun lerp(a: Float, b: Float, f: Float) = a + (b - a) * f

    // ---------- drawing ----------
    override fun onDraw(c: Canvas) {
        if (cur.isEmpty) return
        getLocationOnScreen(loc)
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat())
        shader?.let {
            shaderM.setScale(cur.width(), cur.height()); shaderM.postTranslate(cur.left, cur.top)
            it.setLocalMatrix(shaderM)
        }
        c.drawRoundRect(cur, curR, curR, pill)
        hits.clear()
        val a = (contentAlpha * 255).toInt().coerceIn(0, 255)
        if (a > 4) {
            c.save()
            c.clipRect(cur)
            when (shownMode) {
                Mode.COMPACT -> drawCompact(c, a)
                Mode.NOTIF -> notif?.let { drawNotif(c, it, a) }
                Mode.MEDIA -> drawMedia(c, a)
                Mode.CHARGE -> drawCharge(c, a)
                Mode.CALL -> notif?.let { drawCall(c, it, a) }
                Mode.CLIPS -> drawClips(c, a)
            }
            c.restore()
        }
        c.restore()
        val waving = (shownMode == Mode.COMPACT && shownCompact == Compact.MEDIA || shownMode == Mode.MEDIA) &&
            media?.playing == true && settings.wave && !hiddenByUser
        if (waving || Clips.playing) postInvalidateDelayed(40)
    }

    private fun drawCompact(c: Canvas, a: Int) {
        val h = cur.height()
        val cy = cur.centerY()
        val slot = clipsSlot(h)
        val right = cur.right - slot
        when (shownCompact) {
            Compact.NONE -> {}
            Compact.MEDIA -> {
                val r = h * 0.36f
                drawRoundBitmap(c, media?.art, cur.left + h * 0.55f - r, cy - r, r * 2, r, a)
                if (settings.wave) drawWave(c, right - h * 0.55f, cy, h * 0.55f, h, a)
            }
            Compact.CHARGE -> {
                drawBolt(c, cur.left + h * 0.58f, cy, h * 0.52f, 0xFF7CFFB0.toInt(), a)
                small.alpha = a; small.textSize = h * 0.38f
                val t = "$battery%"
                c.drawText(t, right - h * 0.4f - small.measureText(t), cy + small.textSize * 0.36f, small)
            }
            Compact.CALL -> {
                fill.color = 0xFF34C759.toInt(); fill.alpha = a
                c.drawCircle(cur.left + h * 0.55f, cy, h * 0.34f, fill)
                drawPhone(c, cur.left + h * 0.55f, cy, h * 0.36f, Color.WHITE, a, -45f)
                val pulse = 0.5f + 0.5f * sin(System.currentTimeMillis() / 300f)
                fill.color = 0xFF34C759.toInt(); fill.alpha = (a * (0.5f + 0.5f * pulse)).toInt()
                c.drawCircle(right - h * 0.55f, cy, h * 0.14f, fill)
                postInvalidateDelayed(60)
            }
        }
        if (settings.clips && slot > 0f) {
            val cx = cur.right - slot / 2f
            fill.color = Color.WHITE; fill.alpha = (a * 0.22f).toInt()
            c.drawCircle(cx, cy, h * 0.34f, fill)
            if (Clips.playing) {
                fill.color = Color.WHITE; fill.alpha = a
                val bw = h * 0.08f; val bh = h * 0.22f
                c.drawRoundRect(cx - bw * 1.6f, cy - bh, cx - bw * 0.4f, cy + bh, bw / 2, bw / 2, fill)
                c.drawRoundRect(cx + bw * 0.4f, cy - bh, cx + bw * 1.6f, cy + bh, bw / 2, bw / 2, fill)
            } else {
                drawTriangle(c, cx + h * 0.04f, cy, h * 0.16f, Color.WHITE, a)
            }
            hits["clips"] = RectF(cur.right - slot, cur.top, cur.right, cur.bottom)
        }
    }

    private fun drawNotif(c: Canvas, n: NotifItem, a: Int) {
        val pad = dp(14f)
        val icon = dp(46f)
        val cy = cur.centerY()
        drawRoundBitmap(c, n.icon, cur.left + pad, cy - icon / 2, icon, icon / 2, a)
        val x = cur.left + pad + icon + dp(12f)
        val avail = cur.right - pad - x
        title.alpha = a; body.alpha = (a * 0.88f).toInt()
        c.drawText(ell(n.title.ifBlank { appLabel(n.pkg) }, title, avail), x, cy - dp(3f), title)
        c.drawText(ell(n.text, body, avail), x, cy + dp(16f), body)
        hits["open"] = RectF(cur)
    }

    private fun drawMedia(c: Canvas, a: Int) {
        val m = media
        val pad = dp(16f)
        val art = dp(58f)
        drawRoundBitmap(c, m?.art, cur.left + pad, cur.top + pad, art, dp(14f), a)
        val x = cur.left + pad + art + dp(12f)
        val avail = cur.right - pad - dp(34f) - x
        title.alpha = a; body.alpha = (a * 0.85f).toInt()
        c.drawText(ell(m?.title ?: "Nothing playing", title, avail), x, cur.top + pad + dp(24f), title)
        c.drawText(ell(m?.artist ?: "", body, avail), x, cur.top + pad + dp(45f), body)
        if (settings.wave) drawWave(c, cur.right - pad - dp(14f), cur.top + pad + dp(18f), dp(22f), dp(30f), a)
        hits["open"] = RectF(cur.left, cur.top, cur.right, cur.top + pad + art)
        val by = cur.bottom - pad - dp(24f)
        val cx = cur.centerX()
        val gap = dp(70f)
        // prev / play / next
        drawSkip(c, cx - gap, by, dp(11f), a, forward = false)
        hits["prev"] = RectF(cx - gap - dp(26f), by - dp(26f), cx - gap + dp(26f), by + dp(26f))
        fill.color = Color.WHITE; fill.alpha = a
        c.drawCircle(cx, by, dp(23f), fill)
        val accent = settings.color
        if (m?.playing == true) {
            fill.color = accent; fill.alpha = a
            c.drawRoundRect(cx - dp(7f), by - dp(8f), cx - dp(2.5f), by + dp(8f), dp(1.5f), dp(1.5f), fill)
            c.drawRoundRect(cx + dp(2.5f), by - dp(8f), cx + dp(7f), by + dp(8f), dp(1.5f), dp(1.5f), fill)
        } else {
            drawTriangle(c, cx + dp(2f), by, dp(9f), accent, a)
        }
        hits["play"] = RectF(cx - dp(28f), by - dp(28f), cx + dp(28f), by + dp(28f))
        drawSkip(c, cx + gap, by, dp(11f), a, forward = true)
        hits["next"] = RectF(cx + gap - dp(26f), by - dp(26f), cx + gap + dp(26f), by + dp(26f))
    }

    private fun drawCharge(c: Canvas, a: Int) {
        val pad = dp(16f)
        val cy = cur.centerY()
        fill.color = 0x33FFFFFF; fill.alpha = (a * 0.25f).toInt()
        c.drawCircle(cur.left + pad + dp(15f), cy, dp(15f), fill)
        drawBolt(c, cur.left + pad + dp(15f), cy, dp(18f), if (charging) 0xFF7CFFB0.toInt() else Color.WHITE, a)
        title.alpha = a
        c.drawText(if (charging) "Charging" else "Battery", cur.left + pad + dp(40f), cy + dp(5f), title)
        val pct = "${max(battery, 0)}%"
        val big = title.textSize
        title.textSize = dp(20f)
        // battery bar
        val bw = dp(40f); val bh = dp(18f)
        val bx = cur.right - pad - bw - dp(3f)
        stroke.color = Color.WHITE; stroke.alpha = a; stroke.strokeWidth = dp(1.6f)
        tmp.set(bx, cy - bh / 2, bx + bw, cy + bh / 2)
        c.drawRoundRect(tmp, dp(5f), dp(5f), stroke)
        fill.color = Color.WHITE; fill.alpha = a
        c.drawRoundRect(bx + bw + dp(1.5f), cy - dp(4f), bx + bw + dp(3.5f), cy + dp(4f), dp(1f), dp(1f), fill)
        val lvl = (max(battery, 0) / 100f)
        fill.color = if (battery in 0..15 && !charging) 0xFFFF453A.toInt() else 0xFF7CFFB0.toInt(); fill.alpha = a
        c.drawRoundRect(bx + dp(3f), cy - bh / 2 + dp(3f), bx + dp(3f) + (bw - dp(6f)) * lvl, cy + bh / 2 - dp(3f), dp(3f), dp(3f), fill)
        c.drawText(pct, bx - dp(10f) - title.measureText(pct), cy + dp(7f), title)
        title.textSize = big
    }

    private fun drawCall(c: Canvas, n: NotifItem, a: Int) {
        val pad = dp(14f)
        val av = dp(46f)
        val cy = cur.centerY()
        drawRoundBitmap(c, n.icon, cur.left + pad, cy - av / 2, av, av / 2, a)
        val btn = dp(19f)
        val ansX = cur.right - pad - btn
        val decX = ansX - btn * 2 - dp(10f)
        val x = cur.left + pad + av + dp(12f)
        val avail = decX - btn - dp(8f) - x
        title.alpha = a; body.alpha = (a * 0.85f).toInt()
        c.drawText(ell(n.title.ifBlank { "Unknown caller" }, title, avail), x, cy - dp(3f), title)
        c.drawText(ell(if (n.incoming) "Incoming call" else n.text.ifBlank { "On a call" }, body, avail), x, cy + dp(16f), body)
        if (n.decline != null || n.incoming) {
            fill.color = 0xFFFF3B30.toInt(); fill.alpha = a
            c.drawCircle(decX, cy, btn, fill)
            drawPhone(c, decX, cy, btn * 0.9f, Color.WHITE, a, 135f)
            hits["decline"] = RectF(decX - btn - dp(6f), cy - btn - dp(6f), decX + btn + dp(6f), cy + btn + dp(6f))
        }
        if (n.answer != null || n.incoming) {
            fill.color = 0xFF34C759.toInt(); fill.alpha = a
            c.drawCircle(ansX, cy, btn, fill)
            drawPhone(c, ansX, cy, btn * 0.9f, Color.WHITE, a, -45f)
            hits["answer"] = RectF(ansX - btn - dp(6f), cy - btn - dp(6f), ansX + btn + dp(6f), cy + btn + dp(6f))
        }
        hits["open"] = RectF(cur)
    }

    private fun drawClips(c: Canvas, a: Int) {
        val pad = dp(16f)
        val headerH = dp(44f)
        title.alpha = a
        c.drawText("Your clips", cur.left + pad, cur.top + dp(30f), title)
        val by = cur.top + headerH / 2
        // Close (X) — always visible, far right
        val xR = dp(13f)
        val xCx = cur.right - pad - xR
        fill.color = 0x33FFFFFF; fill.alpha = (a * 0.4f).toInt()
        c.drawCircle(xCx, by, xR, fill)
        stroke.color = Color.WHITE; stroke.alpha = a; stroke.strokeWidth = dp(2f)
        val xArm = dp(5.5f)
        c.drawLine(xCx - xArm, by - xArm, xCx + xArm, by + xArm, stroke)
        c.drawLine(xCx + xArm, by - xArm, xCx - xArm, by + xArm, stroke)
        hits["close"] = RectF(xCx - xR - dp(8f), by - xR - dp(8f), xCx + xR + dp(8f), by + xR + dp(8f))
        if (Clips.playing) {
            val label = "Stop"
            small.alpha = a; small.textSize = dp(13f); small.color = Color.WHITE
            val tw = small.measureText(label)
            val bx = xCx - xR - dp(10f)
            fill.color = 0x33FFFFFF; fill.alpha = (a * 0.35f).toInt()
            tmp.set(bx - tw - dp(22f), by - dp(14f), bx, by + dp(14f))
            c.drawRoundRect(tmp, dp(14f), dp(14f), fill)
            c.drawText(label, bx - tw - dp(11f), by + dp(4.5f), small)
            hits["stop"] = RectF(tmp).apply { inset(-dp(6f), -dp(6f)) }
        }
        val listTop = cur.top + headerH
        val rowH = dp(44f)
        if (clips.isEmpty()) {
            body.alpha = (a * 0.9f).toInt()
            c.drawText(ell("No saved clips yet. In the studio, make a voice and tap Save.", body, cur.width() - pad * 2),
                cur.left + pad, listTop + dp(22f), body)
            return
        }
        val vis = 5
        val maxScroll = max(0f, clips.size * rowH - vis * rowH)
        clipScroll = clipScroll.coerceIn(0f, maxScroll)
        c.save()
        tmp.set(cur.left, listTop, cur.right, cur.bottom)
        c.clipRect(tmp)
        clips.forEachIndexed { i, clip ->
            val y = listTop + i * rowH - clipScroll
            if (y + rowH < listTop || y > cur.bottom) return@forEachIndexed
            val on = clip.name == Clips.playingName
            if (on) {
                fill.color = Color.WHITE; fill.alpha = (a * 0.16f).toInt()
                c.drawRoundRect(cur.left + dp(8f), y + dp(2f), cur.right - dp(8f), y + rowH - dp(2f), dp(12f), dp(12f), fill)
            }
            body.alpha = a; body.color = Color.WHITE; body.textSize = dp(14f)
            val tx = cur.left + pad
            c.drawText(ell(clip.label, body, cur.width() - pad * 2 - dp(28f)), tx, y + dp(28f), body)
            if (on) {
                fill.color = Color.WHITE; fill.alpha = a
                val sx = cur.right - pad - dp(8f); val sy = y + rowH / 2
                c.drawRoundRect(sx - dp(7f), sy - dp(7f), sx - dp(2f), sy + dp(7f), dp(1.5f), dp(1.5f), fill)
                c.drawRoundRect(sx + dp(2f), sy - dp(7f), sx + dp(7f), sy + dp(7f), dp(1.5f), dp(1.5f), fill)
            } else {
                drawTriangle(c, cur.right - pad - dp(6f), y + rowH / 2, dp(7f), Color.WHITE, a)
            }
            hits["clip:$i"] = RectF(cur.left, max(y, listTop), cur.right, min(y + rowH, cur.bottom))
        }
        c.restore()
    }

    // ---------- little drawing helpers ----------
    private fun drawWave(c: Canvas, cx: Float, cy: Float, w: Float, h: Float, a: Int) {
        val playing = media?.playing == true
        val t = System.currentTimeMillis() / 1000f
        val bars = 4
        val bw = w / (bars * 2 - 1)
        fill.color = lighten(settings.color, 0.65f); fill.alpha = a
        if (settings.color == DEFAULT_COLOR || isPinkish(settings.color)) fill.color = Color.WHITE
        fill.alpha = a
        for (i in 0 until bars) {
            val ph = i * 1.3f
            val amp = if (playing) 0.25f + 0.75f * abs(sin(t * (5.2f + i * 1.1f) + ph)) else 0.2f
            val bh = max(bw, h * 0.6f * amp)
            val x = cx - w / 2 + i * bw * 2
            c.drawRoundRect(x, cy - bh / 2, x + bw, cy + bh / 2, bw / 2, bw / 2, fill)
        }
    }

    private fun drawRoundBitmap(c: Canvas, b: Bitmap?, x: Float, y: Float, size: Float, radius: Float, a: Int) {
        tmp.set(x, y, x + size, y + size)
        if (b == null || b.isRecycled) {
            fill.color = Color.WHITE; fill.alpha = (a * 0.22f).toInt()
            c.drawRoundRect(tmp, radius, radius, fill)
            // music-note-ish dot
            fill.alpha = (a * 0.8f).toInt()
            c.drawCircle(tmp.centerX(), tmp.centerY(), size * 0.14f, fill)
            return
        }
        c.save()
        path.reset(); path.addRoundRect(tmp, radius, radius, Path.Direction.CW)
        c.clipPath(path)
        bmpPaint.alpha = a
        c.drawBitmap(b, null, tmp, bmpPaint)
        c.restore()
    }

    private fun drawBolt(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, a: Int) {
        path.reset()
        path.moveTo(cx + s * 0.10f, cy - s * 0.50f)
        path.lineTo(cx - s * 0.32f, cy + s * 0.08f)
        path.lineTo(cx - s * 0.02f, cy + s * 0.08f)
        path.lineTo(cx - s * 0.10f, cy + s * 0.50f)
        path.lineTo(cx + s * 0.32f, cy - s * 0.08f)
        path.lineTo(cx + s * 0.02f, cy - s * 0.08f)
        path.close()
        fill.color = color; fill.alpha = a
        c.drawPath(path, fill)
    }

    private fun drawTriangle(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, a: Int) {
        path.reset()
        path.moveTo(cx - s * 0.75f, cy - s); path.lineTo(cx + s, cy); path.lineTo(cx - s * 0.75f, cy + s); path.close()
        fill.color = color; fill.alpha = a
        c.drawPath(path, fill)
    }

    private fun drawSkip(c: Canvas, cx: Float, cy: Float, s: Float, a: Int, forward: Boolean) {
        c.save()
        if (!forward) c.scale(-1f, 1f, cx, cy)
        drawTriangle(c, cx - s * 0.55f, cy, s * 0.7f, Color.WHITE, a)
        drawTriangle(c, cx + s * 0.45f, cy, s * 0.7f, Color.WHITE, a)
        fill.color = Color.WHITE; fill.alpha = a
        c.drawRoundRect(cx + s * 1.05f, cy - s * 0.7f, cx + s * 1.3f, cy + s * 0.7f, s * 0.1f, s * 0.1f, fill)
        c.restore()
    }

    /** Simple handset: a thick arc with round ends. */
    private fun drawPhone(c: Canvas, cx: Float, cy: Float, s: Float, color: Int, a: Int, rot: Float) {
        c.save()
        c.rotate(rot, cx, cy)
        stroke.color = color; stroke.alpha = a; stroke.strokeWidth = s * 0.28f
        val rr = s * 0.42f
        tmp.set(cx - rr, cy - rr, cx + rr, cy + rr)
        c.drawArc(tmp, 205f, 130f, false, stroke)
        // ear and mouth pieces
        fill.color = color; fill.alpha = a
        for (ang in floatArrayOf(205f, 335f)) {
            val rad = Math.toRadians(ang.toDouble())
            c.drawCircle(cx + (rr * cos(rad)).toFloat(), cy + (rr * sin(rad)).toFloat(), s * 0.21f, fill)
        }
        c.restore()
    }

    private val ellCache = HashMap<String, String>()
    private fun ell(t: String, p: TextPaint, w: Float): String {
        if (w <= 0) return ""
        val k = "${p.textSize}|${w.toInt()}|$t"
        return ellCache.getOrPut(k) {
            if (ellCache.size > 60) ellCache.clear()
            TextUtils.ellipsize(t.replace('\n', ' '), p, w, TextUtils.TruncateAt.END).toString()
        }
    }

    private fun appLabel(pkg: String): String = try {
        context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (t: Throwable) { pkg }

    // ---------- touch ----------
    private var downX = 0f; private var downY = 0f; private var lastY = 0f
    private var longFired = false; private var swiped = false; private var tracking = false
    private var listDragging = false
    private val longPress = Runnable {
        if (tracking && !swiped) {
            longFired = true
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            actions.onLongPress(mode)
        }
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP
            && mode != Mode.COMPACT && mode != Mode.CALL) {
            actions.onClosePanel(); return true
        }
        return super.dispatchKeyEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (hiddenByUser) return false
        val x = e.rawX; val y = e.rawY
        when (e.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> {
                if (mode != Mode.COMPACT && mode != Mode.CALL) actions.onClosePanel()
                return true
            }
            MotionEvent.ACTION_DOWN -> {
                tmp.set(cur); tmp.inset(-dp(6f), -dp(6f))
                if (!tmp.contains(x, y)) {
                    if (mode != Mode.COMPACT && mode != Mode.CALL) actions.onSwipeUp(mode)
                    tracking = false
                    return mode != Mode.COMPACT
                }
                downX = x; downY = y; lastY = y; longFired = false; swiped = false; tracking = true; listDragging = false
                postDelayed(longPress, 420)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return true
                if (abs(x - downX) > dp(10f) || abs(y - downY) > dp(10f)) removeCallbacks(longPress)
                if (mode == Mode.CLIPS && y > cur.top + dp(44f)) {
                    val dy = lastY - y
                    lastY = y
                    if (abs(y - downY) > dp(8f)) listDragging = true
                    if (listDragging) {
                        val rowH = dp(44f)
                        val maxScroll = max(0f, clips.size * rowH - 5 * rowH)
                        clipScroll = (clipScroll + dy).coerceIn(0f, maxScroll)
                        actions.onPanelUsed()
                        invalidate()
                        return true
                    }
                }
                if (!swiped && !listDragging && downY - y > dp(22f)) { swiped = true; actions.onSwipeUp(mode) }
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                if (tracking && !longFired && !swiped && !listDragging && abs(y - downY) < dp(14f)) {
                    val hit = hits.entries.firstOrNull { it.key != "open" && it.value.contains(x, y) }?.key
                        ?: hits["open"]?.takeIf { it.contains(x, y) }?.let { "open" }
                    actions.onTap(mode, hit)
                }
                tracking = false
                return true
            }
            MotionEvent.ACTION_CANCEL -> { removeCallbacks(longPress); tracking = false; return true }
        }
        return true
    }

    /** small "boop" when tapped with nothing to show */
    fun bounce() {
        if (mode != Mode.COMPACT) return
        compactRect(compact, tmp)
        val base = RectF(tmp)
        tmp.inset(-dp(10f), -dp(2f))
        anim?.cancel()
        cur.set(tmp)
        animateTo(base, base.height() / 2f, expand = true)
    }

    companion object {
        fun lighten(c: Int, f: Float): Int = Color.argb(Color.alpha(c),
            (Color.red(c) + (255 - Color.red(c)) * f).toInt(), (Color.green(c) + (255 - Color.green(c)) * f).toInt(), (Color.blue(c) + (255 - Color.blue(c)) * f).toInt())
        fun darken(c: Int, f: Float): Int = Color.argb(Color.alpha(c),
            (Color.red(c) * (1 - f)).toInt(), (Color.green(c) * (1 - f)).toInt(), (Color.blue(c) * (1 - f)).toInt())
        fun isPinkish(c: Int): Boolean { val hsv = FloatArray(3); Color.colorToHSV(c, hsv); return hsv[0] > 290 || hsv[0] < 20 }
    }
}
