package com.mai.dynamicisland

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*

private const val PINK = 0xFFFF2D8A.toInt()
private const val PINK_DARK = 0xFFC2185B.toInt()
private const val PINK_SOFT = 0xFFFFE3EF.toInt()
private const val INK = 0xFF2B0A1C.toInt()
private const val MUTED = 0xFF8A5A73.toInt()

class MainActivity : Activity() {
    companion object {
        const val EXTRA_DND_SETUP = "dnd_setup"
        private const val REQ_DND_ROLE = 41
        private const val REQ_DND_PERMS = 42
    }
    private var screen: SettingsScreen? = null

    /** Asks for whatever the call blocker needs: the call-screening role (Android 10+) or phone permissions (Android 9). */
    fun requestDndSetup() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(android.app.role.RoleManager::class.java) ?: return
                if (!rm.isRoleAvailable(android.app.role.RoleManager.ROLE_CALL_SCREENING)) {
                    Toast.makeText(this, "This phone doesn't let apps block calls.", Toast.LENGTH_LONG).show(); return
                }
                if (rm.isRoleHeld(android.app.role.RoleManager.ROLE_CALL_SCREENING)) { screen?.updateStatus(); return }
                startActivityForResult(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_CALL_SCREENING), REQ_DND_ROLE)
            } else if (Build.VERSION.SDK_INT == 28) {
                requestPermissions(arrayOf("android.permission.ANSWER_PHONE_CALLS", "android.permission.READ_PHONE_STATE"), REQ_DND_PERMS)
            } else {
                Toast.makeText(this, "Call blocking needs Android 9 or newer.", Toast.LENGTH_LONG).show()
            }
        } catch (t: Throwable) {
            Toast.makeText(this, "Couldn't open the call blocking permission.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DND_ROLE) {
            if (resultCode != RESULT_OK && Dnd.isOn(this)) Dnd.setOn(this, false)
            recreate()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_DND_PERMS) {
            if (!Dnd.ready(this) && Dnd.isOn(this)) Dnd.setOn(this, false)
            recreate()
        }
    }

    private fun maybeDndSetup() {
        if (intent?.getBooleanExtra(EXTRA_DND_SETUP, false) != true) return
        intent.removeExtra(EXTRA_DND_SETUP)
        if (!Dnd.ready(this)) requestDndSetup()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val sc = SettingsScreen(this) { recreate() }
        screen = sc
        setContentView(sc.view)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        Island.statusListener = { runOnUiThread { screen?.updateStatus() } }
        IslandNotificationService.instance?.let { Island.tryOverlayHost(it) }
        screen?.updateStatus()
        Updater.onResume(this) { screen?.setUpdateStatus(it) }
        maybeTipPopups()
        maybeDndSetup()
    }

    private fun maybeTipPopups() {
        val sp = Prefs.sp(this)
        if (sp.getBoolean(Prefs.TIP_POPUPS, false)) return
        if (!Island.isShowing) return
        sp.edit().putBoolean(Prefs.TIP_POPUPS, true).apply()
        AlertDialog.Builder(this)
            .setTitle("Hide the phone's own pop-ups")
            .setMessage("Your phone may still show its own banner above the island. Open settings and turn off pop-ups or Brief pop-up style. This doesn't turn off notifications, only the floating banner.")
            .setPositiveButton("Open settings") { _, _ -> openHeadsUpSettings(this) }
            .setNegativeButton("Later", null)
            .show()
    }

    override fun onPause() { super.onPause(); Island.statusListener = null }
}


/** Opens Samsung brief-pop-up settings if present, otherwise the system notification settings. */
fun openHeadsUpSettings(ctx: Context) {
    val tries = mutableListOf(
        Intent("com.samsung.settings.BRIEF_POPUP_STYLE_SETTINGS"),
        Intent().setClassName("com.android.settings", "com.samsung.android.settings.notification.BriefPopupStyleSettings"),
        Intent("com.samsung.settings.NOTIFICATION_SETTINGS"),
        Intent("android.settings.NOTIFICATION_SETTINGS"),
        Intent("android.settings.ALL_APPS_NOTIFICATION_SETTINGS"),
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (i in tries) {
        try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.resolveActivity(ctx.packageManager) != null) { ctx.startActivity(i); return }
        } catch (_: Exception) {}
    }
    try { ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
}

class SettingsScreen(private val ctx: Context, private val rebuild: () -> Unit) {
    val view: View
    private val d by lazy { ctx.resources.displayMetrics.density }
    private fun dp(v: Int) = (v * d).toInt()
    private lateinit var root: LinearLayout
    private lateinit var preview: PreviewView
    private val stepViews = ArrayList<Pair<TextView, () -> Boolean>>()
    private lateinit var statusLine: TextView
    private var duoStatus: TextView? = null
    private var a11yBanner: LinearLayout? = null
    private var duoLog: TextView? = null

    private val colors = listOf(
        "Hot pink" to 0xFFFF2D8A.toInt(), "Rose" to 0xFFFF5C93.toInt(), "Bubblegum" to 0xFFFF77C8.toInt(),
        "Magenta" to 0xFFD6007E.toInt(), "Lilac" to 0xFFB45CFF.toInt(), "Blue" to 0xFF2F7BFF.toInt(),
        "Mint" to 0xFF00B8A9.toInt(), "Black" to 0xFF000000.toInt()
    )


    init {
        val scroll = ScrollView(ctx).apply { setBackgroundColor(0xFFFFF3F8.toInt()); fitsSystemWindows = true; isVerticalScrollBarEnabled = false }
        root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(18), dp(18), dp(28)) }
        scroll.addView(root)
        view = scroll
        build()
        updateStatus()
    }

    private fun sp() = Prefs.sp(ctx)

    private fun build() {
        // Header
        root.addView(TextView(ctx).apply {
            text = "Dynamic Island"; textSize = 30f; setTextColor(INK); typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = "A pink island for any Android phone"; textSize = 15f; setTextColor(PINK_DARK); setPadding(0, dp(2), 0, dp(14))
        })
        preview = PreviewView(ctx)
        root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)).apply { bottomMargin = dp(14) })

        // Shown only when the Accessibility switch is off (an app update can switch it off by itself).
        a11yBanner = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply { setColor(0xFFFFEBEE.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0xFFEF9A9A.toInt()) }
        }
        a11yBanner!!.addView(TextView(ctx).apply {
            text = "Turn Dynamic Island back on in Accessibility"
            textSize = 16f; setTextColor(0xFFC62828.toInt()); typeface = Typeface.DEFAULT_BOLD
        })
        a11yBanner!!.addView(TextView(ctx).apply {
            text = "The island and the home screen glass effect need it. Updating the app can switch it off. Tap here, find \"Dynamic Island\". If it is off, switch it on. If it already looks on, switch it off and on again."
            textSize = 13f; setTextColor(INK); setPadding(0, dp(4), 0, dp(8))
        })
        a11yBanner!!.addView(pillButton("Open Accessibility", outline = false) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        a11yBanner!!.setOnClickListener { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        root.addView(a11yBanner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })

        // Setup
        card("Setup") { c ->
            statusLine = TextView(ctx).apply { textSize = 13f; setTextColor(MUTED); setPadding(0, 0, 0, dp(8)) }
            c.addView(statusLine)
            step(c, 1, "Accessibility", "Lets the island draw over the status bar. Find \"Dynamic Island\" in the list and switch it on.",
                { a11yOn() }) { open(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            step(c, 2, "Notification access", "Needed for notifications, music and calls. Switch on \"Dynamic Island\".",
                { notifOn() }) {
                open(Intent(if (Build.VERSION.SDK_INT >= 22) Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS else "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            }
            step(c, 3, "Display over apps (optional)", "Backup only, if your phone won't allow the accessibility switch.",
                { Island.canDrawOverlays(ctx) }) {
                if (Build.VERSION.SDK_INT >= 23) open(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
            }
            if (Build.VERSION.SDK_INT >= 33) {
                c.addView(TextView(ctx).apply {
                    text = "Switch greyed out? Open App info → ⋮ (top right) → \"Allow restricted settings\", then try step 1 again."
                    textSize = 13f; setTextColor(MUTED); setPadding(0, dp(6), 0, dp(6))
                })
                c.addView(pillButton("Open App info", outline = true) {
                    open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                })
            }
            c.addView(TextView(ctx).apply {
                text = "The phone may still show its own banner above the island. Open settings and turn off pop-ups or Brief pop-up style."
                textSize = 13f; setTextColor(MUTED); setPadding(0, dp(8), 0, dp(4))
            })
            c.addView(pillButton("Hide the phone's own pop-ups", outline = true) { openHeadsUpSettings(ctx) })
        }

        card("Island") { c ->
            switchRow(c, "Island on", "Show the pill at the top of the screen", Prefs.ENABLED, true)
        }

        card("Size & position") { c ->
            slider(c, "Width", Prefs.WIDTH, 120, 70, 240, "dp")
            slider(c, "Height", Prefs.HEIGHT, 34, 22, 52, "dp")
            slider(c, "Distance from top", Prefs.OFFSET_Y, 6, 0, 80, "dp")
            slider(c, "Left ↔ right", Prefs.HPOS, 50, 10, 90, "%")
            c.addView(pillButton("Center it", outline = true) { sp().edit().putInt(Prefs.HPOS, 50).apply(); rebuild() })
        }

        card("Color") { c ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val hs = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(row) }
            val sel = sp().getInt(Prefs.COLOR, DEFAULT_COLOR)
            colors.forEach { (name, col) ->
                val v = View(ctx)
                v.contentDescription = name
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    if (col != Color.BLACK) { colors = intArrayOf(IslandView.lighten(col, 0.25f), IslandView.darken(col, 0.1f)); orientation = GradientDrawable.Orientation.TL_BR }
                    else setColor(col)
                    setStroke(if (col == sel) dp(3) else 0, INK)
                }
                v.setOnClickListener { sp().edit().putInt(Prefs.COLOR, col).apply(); rebuild() }
                row.addView(v, LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(10) })
            }
            c.addView(hs)
            c.addView(TextView(ctx).apply { text = colors.firstOrNull { it.second == sel }?.first ?: "Custom"; setTextColor(MUTED); textSize = 13f; setPadding(0, dp(8), 0, 0) })
            switchRow(c, "Shiny gradient", "Soft glossy shade across the pill", Prefs.GRADIENT, true)
        }

        card("Features") { c ->
            switchRow(c, "Notifications", "Pops open with the app icon, title and text", Prefs.F_NOTIF, true)
            switchRow(c, "Music", "Album art and play / pause / next / back", Prefs.F_MEDIA, true)
            switchRow(c, "Waveform", "Little dancing bars while music plays", Prefs.F_WAVE, true)
            switchRow(c, "Charging", "Shows battery % when you plug in", Prefs.F_CHARGE, true)
            switchRow(c, "Calls", "Caller name with answer and decline", Prefs.F_CALL, true)
            switchRow(c, "Play button", "On the island, so you can play a saved voice over other apps, like on a speaker call", Prefs.F_CLIPS, true)
            slider(c, "Notification stays for", Prefs.DURATION, 4, 2, 10, "s")
        }

        card("Home screen glass (iPhone Duo)") { c ->
            switchRow(c, "Glass effect", "When your home screen appears, it shows frosted and blurry, then clears up by itself", Prefs.DUO_GLASS, true)
            switchRow(c, "Tilt", "Tilt the phone and the frosted layer moves a little with it", Prefs.DUO_TILT, true)
            duoStatus = TextView(ctx).apply { textSize = 13f; setPadding(0, dp(6), 0, dp(4)) }
            c.addView(duoStatus)
            duoLog = TextView(ctx).apply { textSize = 11f; setTextColor(MUTED); typeface = Typeface.MONOSPACE; setPadding(0, dp(6), 0, 0) }
            c.addView(pillButton("Test glass effect", outline = false) {
                val msg = DuoEffect.testNow(ctx)
                Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
                duoLog?.postDelayed({ updateDuoStatus() }, 2500)
            })
            c.addView(TextView(ctx).apply {
                text = "Tap Test, then press your Home button to see it on the home screen. It needs the Accessibility switch in Setup (step 1). Touches always go straight through. On Android 10 and older it uses your wallpaper for the blur, if the phone allows it, or a soft frosted layer."
                textSize = 12.5f; setTextColor(MUTED); setPadding(0, dp(6), 0, 0)
            })
            duoLog?.let { c.addView(it) }
            updateDuoStatus()
        }

        card("Try it") { c ->
            c.addView(TextView(ctx).apply { text = "Tap: open  •  Hold: expand  •  Swipe up: dismiss"; textSize = 13f; setTextColor(MUTED); setPadding(0, 0, 0, dp(10)) })
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(pillButton("Notification") { demo { Island.demoNotification(ctx) } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            row.addView(pillButton("Music") { demo { Island.demoMedia() } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
            row.addView(pillButton("Charging") { demo { Island.demoCharge() } }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            c.addView(row)
        }

        card("Voice & video studio") { c ->
            c.addView(TextView(ctx).apply { text = "Clone a voice, make it read your script, change a video's voice or background."; textSize = 13f; setTextColor(MUTED); setPadding(0, 0, 0, dp(4)) })
            c.addView(pillButton("Open studio") { open(Intent(ctx, StudioActivity::class.java)) })
        }

        card("Voice Translator") { c ->
            c.addView(TextView(ctx).apply { text = "Translate any voice note or speech to English or any language, and send a spoken voice note back."; textSize = 13f; setTextColor(MUTED); setPadding(0, 0, 0, dp(4)) })
            c.addView(pillButton("Open voice translator") { open(Intent(ctx, TranslatorActivity::class.java)) })
        }

        card("App Cloner") { c ->
            c.addView(TextView(ctx).apply { text = "Clone apps on your phone to install 2, 3, 4 or more separate copies."; textSize = 13f; setTextColor(MUTED); setPadding(0, 0, 0, dp(4)) })
            c.addView(pillButton("Open app cloner") { open(Intent(ctx, ClonerActivity::class.java)) })
        }

        dndCard()

        card("Updates") { c ->
            switchRow(c, "Auto update", "Check once a day and when you open the app, then download new versions for you", Updater.AUTO, true)
            c.addView(pillButton("Check for updates", outline = true) {
                Thread {
                    try { Updater.check(ctx, force = true, status = { s -> (ctx as? Activity)?.runOnUiThread { setUpdateStatus(s) } }) }
                    catch (e: Exception) { (ctx as? Activity)?.runOnUiThread { setUpdateStatus(e.message ?: "Couldn't check for updates") } }
                }.start()
            })
            updateLine = TextView(ctx).apply { textSize = 13f; setTextColor(MUTED); setPadding(0, dp(8), 0, 0) }
            c.addView(updateLine)
        }

        root.addView(pillButton("Reset to defaults", outline = true) { sp().edit().clear().apply(); rebuild() })
        val ver = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName } catch (_: Exception) { "1.2.0" }
        root.addView(TextView(ctx).apply {
            text = "Version $ver • Works on Android 6 and newer"; gravity = Gravity.CENTER; textSize = 12f; setTextColor(MUTED); setPadding(0, dp(16), 0, 0)
        })
    }

    private lateinit var updateLine: TextView
    fun setUpdateStatus(s: String) {
        if (!::updateLine.isInitialized) return
        updateLine.text = s
    }

    private fun demo(f: () -> Unit) {
        if (!Island.isShowing) {
            Toast.makeText(ctx, if (!sp().getBoolean(Prefs.ENABLED, true)) "Turn the island on first" else "Finish setup step 1 first", Toast.LENGTH_SHORT).show()
            return
        }
        f()
    }

    fun updateStatus() {
        stepViews.forEach { (chip, ok) -> styleChip(chip, ok()) }
        if (!::statusLine.isInitialized) return
        statusLine.text = when {
            !sp().getBoolean(Prefs.ENABLED, true) -> "Island is switched off."
            Island.isShowing && Island.hostName == "accessibility" -> if (notifOn()) "All set! Your island is live 💗" else "Island is live. Turn on step 2 for notifications and music."
            Island.isShowing -> "Island is live (backup mode). Step 1 gives the best result."
            else -> "Do steps 1 and 2 below to start your island."
        }
        preview.invalidate()
        updateDuoStatus()
    }

    private fun updateDuoStatus() {
        val glass = sp().getBoolean(Prefs.DUO_GLASS, true)
        val a11y = a11yOn()
        a11yBanner?.visibility = if (a11y) View.GONE else View.VISIBLE
        val t = duoStatus ?: return
        when {
            !a11y -> { t.text = "⚠ Turn Dynamic Island back on in Accessibility (Setup step 1). The glass effect can't see your home screen until then."; t.setTextColor(0xFFC62828.toInt()) }
            !glass -> { t.text = "Glass effect is switched off."; t.setTextColor(MUTED) }
            else -> { t.text = "✓ Ready. Go to your home screen to see the glass effect."; t.setTextColor(0xFF1B8A4B.toInt()) }
        }
        duoLog?.text = DuoEffect.diagnostics()
        updateDnd()
    }

    private fun a11yOn(): Boolean {
        // The settings screen lives in the same process as the service, so "running" tells the truth.
        // After an update the switch can still look on while the service is crashed / not bound.
        return IslandAccessibilityService.running
    }

    private fun notifOn(): Boolean {
        if (IslandNotificationService.connected) return true
        val s = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return s.split(':').any { ComponentName.unflattenFromString(it)?.packageName == ctx.packageName }
    }

    private fun open(i: Intent) {
        try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        catch (t: Throwable) {
            try { ctx.startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Throwable) {}
            Toast.makeText(ctx, "Open Settings and search for \"Dynamic Island\"", Toast.LENGTH_LONG).show()
        }
    }


    // ---------- Do Not Disturb (block calls) ----------
    private var dndSwitch: Switch? = null
    private var dndStatus: TextView? = null
    private var dndSetupBtn: TextView? = null
    private var dndListHead: TextView? = null
    private var dndList: LinearLayout? = null
    private var dndClear: TextView? = null
    private var dndListOpen = false
    private var dndUpdating = false

    private fun dndCard() {
        card("Do Not Disturb (Block Calls)") { c ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(ctx).apply { text = "Do Not Disturb"; textSize = 15f; setTextColor(INK) })
            texts.addView(TextView(ctx).apply { text = "No call rings or pops up. Calls only show in your call history."; textSize = 12.5f; setTextColor(MUTED) })
            row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val sw = Switch(ctx)
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            sw.thumbTintList = ColorStateList(states, intArrayOf(PINK, 0xFFF5F0F3.toInt()))
            sw.trackTintList = ColorStateList(states, intArrayOf(0xFFFF9CC8.toInt(), 0xFFD9C6D0.toInt()))
            sw.isChecked = Dnd.isOn(ctx)
            sw.setOnCheckedChangeListener { _, on ->
                if (dndUpdating) return@setOnCheckedChangeListener
                Dnd.setOn(ctx, on)
                if (on && !Dnd.ready(ctx)) (ctx as? MainActivity)?.requestDndSetup()
                updateDnd()
            }
            row.addView(sw)
            row.setOnClickListener { sw.toggle() }
            c.addView(row)
            dndSwitch = sw

            // Allow mobile data calls switch
            val drow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
            val dtexts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            dtexts.addView(TextView(ctx).apply { text = "Allow mobile data calls (WhatsApp, Telegram, etc.)"; textSize = 15f; setTextColor(INK) })
            dtexts.addView(TextView(ctx).apply { text = "When Do Not Disturb is on, internet calls can still come in and ring."; textSize = 12.5f; setTextColor(MUTED) })
            drow.addView(dtexts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val dsw = Switch(ctx)
            dsw.thumbTintList = ColorStateList(states, intArrayOf(PINK, 0xFFF5F0F3.toInt()))
            dsw.trackTintList = ColorStateList(states, intArrayOf(0xFFFF9CC8.toInt(), 0xFFD9C6D0.toInt()))
            dsw.isChecked = Dnd.allowDataCalls(ctx)
            dsw.setOnCheckedChangeListener { _, on -> Dnd.setAllowDataCalls(ctx, on) }
            drow.addView(dsw)
            drow.setOnClickListener { dsw.toggle() }
            c.addView(drow)

            dndStatus = TextView(ctx).apply { textSize = 13f; setPadding(0, dp(6), 0, dp(4)) }
            c.addView(dndStatus)
            dndSetupBtn = pillButton("Allow call blocking", outline = false) { (ctx as? MainActivity)?.requestDndSetup() }
            c.addView(dndSetupBtn)

            dndListHead = TextView(ctx).apply {
                textSize = 14f; setTextColor(PINK_DARK); typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(12), 0, dp(4))
                setOnClickListener { dndListOpen = !dndListOpen; updateDnd() }
            }
            c.addView(dndListHead)
            dndList = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            c.addView(dndList)
            dndClear = pillButton("Clear list", outline = true) { Dnd.clearBlocked(ctx); updateDnd() }
            c.addView(dndClear)

            c.addView(TextView(ctx).apply {
                text = "Blocks mobile (SIM) calls silently and leaves them in your call history. If you turn off mobile data calls, internet calls like WhatsApp are hidden and their ringing notification is dismissed, but Android doesn't let one app fully reject another app's internet call.\n\nQuick switch: swipe down from the top of your phone, tap the pencil to edit, and add the \"Call DND\" tile."
                textSize = 12.5f; setTextColor(MUTED); setPadding(0, dp(8), 0, 0)
            })
            updateDnd()
        }
    }

    private fun updateDnd() {
        val sw = dndSwitch ?: return
        val on = Dnd.isOn(ctx)
        if (sw.isChecked != on) { dndUpdating = true; sw.isChecked = on; dndUpdating = false }
        val ready = Dnd.ready(ctx)
        val st = dndStatus
        if (st != null) {
            when {
                !Dnd.supported() -> { st.text = "Call blocking needs Android 9 or newer."; st.setTextColor(MUTED) }
                !ready -> { st.text = "Tap to allow call blocking"; st.setTextColor(0xFFC62828.toInt()) }
                on -> { st.text = "\u2713 Call blocker ready. Do Not Disturb is ON: calls are blocked silently."; st.setTextColor(0xFF1B8A4B.toInt()) }
                else -> { st.text = "\u2713 Call blocker ready. Switch it on to block calls."; st.setTextColor(0xFF1B8A4B.toInt()) }
            }
        }
        dndSetupBtn?.visibility = if (Dnd.supported() && !ready) View.VISIBLE else View.GONE

        val list = Dnd.blocked(ctx)
        dndListHead?.text = "Calls blocked while DND was on (${list.size})  " + if (dndListOpen) "\u25b2" else "\u25bc"
        val box = dndList ?: return
        box.removeAllViews()
        if (dndListOpen) {
            if (list.isEmpty()) box.addView(TextView(ctx).apply { text = "No blocked calls yet."; textSize = 13f; setTextColor(MUTED) })
            val fmt = java.text.SimpleDateFormat("d MMM, h:mm a", java.util.Locale.getDefault())
            list.forEach { b ->
                box.addView(TextView(ctx).apply {
                    text = "${b.number}   •   ${fmt.format(java.util.Date(b.time))}"
                    textSize = 13.5f; setTextColor(INK); setPadding(0, dp(3), 0, dp(3))
                })
            }
        }
        dndClear?.visibility = if (dndListOpen && list.isNotEmpty()) View.VISIBLE else View.GONE
    }

    // ---------- UI helpers ----------
    private fun card(title: String, body: (LinearLayout) -> Unit) {
        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(22).toFloat(); setStroke(dp(1), 0xFFFFD6E8.toInt()) }
            elevation = dp(1).toFloat()
        }
        c.addView(TextView(ctx).apply { text = title; textSize = 17f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(10)) })
        body(c)
        root.addView(c, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) })
    }

    private fun step(c: LinearLayout, n: Int, title: String, desc: String, ok: () -> Boolean, action: () -> Unit) {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        row.background = ripple(Color.TRANSPARENT, dp(14).toFloat())
        val num = TextView(ctx).apply {
            text = "$n"; gravity = Gravity.CENTER; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; colors = intArrayOf(0xFFFF6FB1.toInt(), PINK); orientation = GradientDrawable.Orientation.TL_BR }
        }
        row.addView(num, LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(12) })
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(ctx).apply { text = title; textSize = 15f; setTextColor(INK); typeface = Typeface.DEFAULT_BOLD })
        texts.addView(TextView(ctx).apply { text = desc; textSize = 13f; setTextColor(MUTED) })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val chip = TextView(ctx).apply { textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setPadding(dp(12), dp(6), dp(12), dp(6)) }
        row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        row.setOnClickListener { action() }
        chip.setOnClickListener { action() }
        stepViews.add(chip to ok)
        styleChip(chip, ok())
        c.addView(row)
    }

    private fun styleChip(chip: TextView, on: Boolean) {
        chip.text = if (on) "✓ On" else "Turn on"
        chip.setTextColor(if (on) 0xFF1B8A4B.toInt() else Color.WHITE)
        chip.background = GradientDrawable().apply { cornerRadius = dp(20).toFloat(); setColor(if (on) 0xFFDDF7E8.toInt() else PINK) }
    }

    private fun switchRow(c: LinearLayout, title: String, desc: String, key: String, def: Boolean) {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, dp(6)) }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(ctx).apply { text = title; textSize = 15f; setTextColor(INK) })
        texts.addView(TextView(ctx).apply { text = desc; textSize = 12.5f; setTextColor(MUTED) })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(ctx)
        sw.isChecked = sp().getBoolean(key, def)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        sw.thumbTintList = ColorStateList(states, intArrayOf(PINK, 0xFFF5F0F3.toInt()))
        sw.trackTintList = ColorStateList(states, intArrayOf(0xFFFF9CC8.toInt(), 0xFFD9C6D0.toInt()))
        sw.setOnCheckedChangeListener { _, on -> sp().edit().putBoolean(key, on).apply(); preview.invalidate(); updateStatus() }
        row.addView(sw)
        row.setOnClickListener { sw.toggle() }
        c.addView(row)
    }

    private fun slider(c: LinearLayout, title: String, key: String, def: Int, min: Int, max: Int, unit: String) {
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(6), 0, 0) }
        head.addView(TextView(ctx).apply { text = title; textSize = 15f; setTextColor(INK) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(ctx).apply { textSize = 14f; setTextColor(PINK_DARK); typeface = Typeface.DEFAULT_BOLD }
        head.addView(value)
        c.addView(head)
        val sb = SeekBar(ctx)
        sb.max = max - min
        val cur = sp().getInt(key, def).coerceIn(min, max)
        sb.progress = cur - min
        value.text = "$cur $unit"
        sb.progressTintList = ColorStateList.valueOf(PINK)
        sb.thumbTintList = ColorStateList.valueOf(PINK)
        sb.progressBackgroundTintList = ColorStateList.valueOf(0xFFFFC2DC.toInt())
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                value.text = "${p + min} $unit"
                if (fromUser) { sp().edit().putInt(key, p + min).apply(); preview.invalidate() }
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
        c.addView(sb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2); bottomMargin = dp(4) })
    }

    private fun pillButton(label: String, outline: Boolean = false, onClick: () -> Unit): TextView = TextView(ctx).apply {
        text = label; gravity = Gravity.CENTER; textSize = 14f; typeface = Typeface.DEFAULT_BOLD
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(14), dp(11), dp(14), dp(11))
        setTextColor(if (outline) PINK_DARK else Color.WHITE)
        background = if (outline) ripple(PINK_SOFT, dp(24).toFloat()) else RippleDrawable(ColorStateList.valueOf(0x55FFFFFF),
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0xFFFF5FA8.toInt(), PINK)).apply { cornerRadius = dp(24).toFloat() }, null)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) }
    }

    private fun ripple(bg: Int, r: Float) = RippleDrawable(ColorStateList.valueOf(0x33FF2D8A),
        GradientDrawable().apply { setColor(bg); cornerRadius = r }, GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = r })
}

/** Little phone-top mock that shows the pill with the current settings. */
class PreviewView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()

    override fun onDraw(c: Canvas) {
        val s = Prefs.load(context)
        val w = width.toFloat(); val h = height.toFloat()
        // phone screen
        p.shader = LinearGradient(0f, 0f, w, h, 0xFFFFD1E6.toInt(), 0xFFFFF0F7.toInt(), Shader.TileMode.CLAMP)
        r.set(0f, 0f, w, h); c.drawRoundRect(r, 24 * d, 24 * d, p)
        p.shader = null
        // fake status bar text
        p.color = 0xFF6B3A55.toInt(); p.textSize = 12 * d; p.isFakeBoldText = true
        c.drawText("9:41", 18 * d, 22 * d, p)
        c.drawText("85%", w - 18 * d - p.measureText("85%"), 22 * d, p)
        p.isFakeBoldText = false
        // map real screen width to this mock
        val screenW = resources.displayMetrics.widthPixels.toFloat()
        val k = w / screenW
        val pw = s.width * d * k * 1.25f + s.height * d * k * 1.5f * (if (s.media) 1 else 0)
        val ph = s.height * d * k * 1.25f
        val cx = w * s.hpos / 100f
        val top = 6 * d + s.offsetY * d * k
        r.set(cx - pw / 2, top, cx + pw / 2, top + ph)
        if (!s.enabled) p.alpha = 70
        p.shader = if (s.gradient) LinearGradient(r.left, r.top, r.right, r.bottom, IslandView.lighten(s.color, 0.22f), IslandView.darken(s.color, 0.12f), Shader.TileMode.CLAMP) else null
        if (!s.gradient) p.color = s.color
        c.drawRoundRect(r, ph / 2, ph / 2, p)
        p.shader = null
        if (s.media && s.enabled) {
            p.color = 0xFFFFB3D9.toInt()
            c.drawCircle(r.left + ph * 0.55f, r.centerY(), ph * 0.34f, p)
            p.color = Color.WHITE
            val t = System.currentTimeMillis() / 1000f
            val bw = ph * 0.09f
            for (i in 0 until 4) {
                val amp = if (s.wave) 0.3f + 0.7f * Math.abs(Math.sin((t * (5 + i) + i).toDouble())).toFloat() else 0.25f
                val bh = ph * 0.5f * amp
                val x = r.right - ph * 0.9f + i * bw * 2
                c.drawRoundRect(x, r.centerY() - bh / 2, x + bw, r.centerY() + bh / 2, bw / 2, bw / 2, p)
            }
            if (s.wave) postInvalidateDelayed(50)
        }
        p.color = 0xFF8A5A73.toInt(); p.textSize = 13 * d; p.alpha = 255
        val label = "Live preview"
        c.drawText(label, w / 2 - p.measureText(label) / 2, h - 16 * d, p)
    }
}
