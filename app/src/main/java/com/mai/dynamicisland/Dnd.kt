package com.mai.dynamicisland

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.TileService
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/** Do Not Disturb call blocker: while on, incoming mobile calls are rejected silently and stay in the phone's call history. */
object Dnd {
    const val ENABLED = "dnd_enabled"
    const val BLOCKED = "dnd_blocked"
    const val SINCE = "dnd_since"
    const val ALLOW_DATA = "dnd_allow_data_calls"
    const val CAP = 50
    private const val TAG = "Dnd"

    data class Blocked(val number: String, val time: Long)

    /** Only set by unit tests (the JVM android.jar has no working SharedPreferences). */
    @Volatile var testStore: SharedPreferences? = null
    private fun st(c: Context): SharedPreferences = testStore ?: Prefs.sp(c)

    fun isOn(c: Context) = st(c).getBoolean(ENABLED, false)

    /** "Allow mobile data calls" (WhatsApp, Telegram, ...). Default ON. */
    fun allowDataCalls(c: Context) = st(c).getBoolean(ALLOW_DATA, true)
    fun setAllowDataCalls(c: Context, on: Boolean) { st(c).edit().putBoolean(ALLOW_DATA, on).apply() }

    private val PHONE_PKGS = setOf(
        "com.samsung.android.incallui", "com.android.dialer", "com.google.android.dialer",
        "com.android.server.telecom", "com.samsung.android.dialer", "com.android.phone",
        "com.samsung.android.phone", "com.android.incallui", "com.samsung.android.app.telephonyui",
    )

    /** True for the phone's own dialer / carrier call apps; false for internet-call apps (WhatsApp, Telegram, ...). */
    fun isPhoneApp(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return true
        val p = pkg.lowercase()
        return p in PHONE_PKGS || p.contains("incallui") || p.contains("dialer") || p.endsWith(".telecom") || p.endsWith(".phone")
    }

    /**
     * Should an incoming call from [pkg] be hidden while DND is on?
     * Phone (SIM) calls: hidden whenever DND is on. Internet calls: hidden only if "Allow mobile data calls" is off.
     */
    fun suppressCall(dndOn: Boolean, allowData: Boolean, pkg: String?): Boolean {
        if (!dndOn) return false
        return isPhoneApp(pkg) || !allowData
    }

    fun suppressCall(c: Context, pkg: String?) = suppressCall(isOn(c), allowDataCalls(c), pkg)

    fun setOn(c: Context, on: Boolean) {
        val e = st(c).edit().putBoolean(ENABLED, on)
        if (on && !isOn(c)) e.putLong(SINCE, System.currentTimeMillis())
        e.apply()
        if (Build.VERSION.SDK_INT >= 24) {
            try { TileService.requestListeningState(c, ComponentName(c, DndTileService::class.java)) } catch (_: Throwable) {}
        }
        if (Build.VERSION.SDK_INT == 28) LegacyDnd.sync(c)
    }

    // ---------- blocked list (pure helpers are unit tested) ----------
    fun addToList(list: List<Blocked>, e: Blocked, cap: Int = CAP): List<Blocked> = (listOf(e) + list).take(cap)

    fun encode(list: List<Blocked>): String {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("n", it.number).put("t", it.time)) }
        return a.toString()
    }

    fun decode(s: String?): List<Blocked> {
        if (s.isNullOrBlank()) return emptyList()
        return try {
            val a = JSONArray(s)
            (0 until a.length()).map { i -> a.getJSONObject(i).let { Blocked(it.optString("n", "Unknown number"), it.optLong("t")) } }
        } catch (_: Exception) { emptyList() }
    }

    @Synchronized fun blocked(c: Context) = decode(st(c).getString(BLOCKED, null))

    @Synchronized fun logBlocked(c: Context, number: String?, time: Long = System.currentTimeMillis()) {
        val n = number?.trim().takeUnless { it.isNullOrEmpty() } ?: "Unknown number"
        st(c).edit().putString(BLOCKED, encode(addToList(blocked(c), Blocked(n, time)))).apply()
    }

    @Synchronized fun clearBlocked(c: Context) { st(c).edit().remove(BLOCKED).apply() }

    // ---------- decision (pure, unit tested) ----------
    /** True when this screened call is an incoming one that DND should reject. */
    fun shouldBlock(dndOn: Boolean, sdk: Int, direction: Int, state: Int): Boolean {
        if (!dndOn) return false
        return if (sdk >= 29) direction == Call.Details.DIRECTION_INCOMING
        else direction == Call.Details.DIRECTION_INCOMING || (direction == Call.Details.DIRECTION_UNKNOWN && state == Call.STATE_RINGING)
    }

    data class Flags(val disallowCall: Boolean, val rejectCall: Boolean, val skipCallLog: Boolean, val skipNotification: Boolean)
    /** Block silently but keep the call in the phone's call history. */
    val BLOCK_FLAGS = Flags(disallowCall = true, rejectCall = true, skipCallLog = false, skipNotification = true)
    val ALLOW_FLAGS = Flags(disallowCall = false, rejectCall = false, skipCallLog = false, skipNotification = false)

    fun blockResponse(): CallScreeningService.CallResponse {
        val f = BLOCK_FLAGS
        val b = CallScreeningService.CallResponse.Builder().setDisallowCall(f.disallowCall).setRejectCall(f.rejectCall)
        if (Build.VERSION.SDK_INT >= 29) b.setSkipCallLog(f.skipCallLog).setSkipNotification(f.skipNotification)
        return b.build()
    }

    fun allowResponse(): CallScreeningService.CallResponse = CallScreeningService.CallResponse.Builder().build()

    // ---------- readiness ----------
    /** Whether the app is allowed to block calls on this phone. */
    fun ready(c: Context): Boolean {
        val sdk = Build.VERSION.SDK_INT
        return when {
            sdk >= 29 -> try {
                c.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
            } catch (_: Throwable) { false }
            sdk == 28 -> granted(c, "android.permission.ANSWER_PHONE_CALLS") && granted(c, "android.permission.READ_PHONE_STATE")
            else -> false
        }
    }

    fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    fun supported() = Build.VERSION.SDK_INT >= 28
}

/** Android 10+: the system asks this service about every incoming call before ringing. */
class DndCallScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        try {
            val dir = try { details.callDirection } catch (_: Throwable) { Call.Details.DIRECTION_UNKNOWN }
            val st = try { details.state } catch (_: Throwable) { -1 }
            val acctPkg = try { details.accountHandle?.componentName?.packageName } catch (_: Throwable) { null }
            val selfManaged = try { Build.VERSION.SDK_INT >= 26 && details.accountHandle != null &&
                (details.callProperties and Call.Details.PROPERTY_SELF_MANAGED) != 0 } catch (_: Throwable) { false }
            val internet = selfManaged || (acctPkg != null && !Dnd.isPhoneApp(acctPkg))
            if (Dnd.shouldBlock(Dnd.isOn(this), Build.VERSION.SDK_INT, dir, st) && !(internet && Dnd.allowDataCalls(this))) {
                respondToCall(details, Dnd.blockResponse())
                val num = try { details.handle?.schemeSpecificPart } catch (_: Throwable) { null }
                Dnd.logBlocked(this, num)
                return
            }
            respondToCall(details, Dnd.allowResponse())
        } catch (t: Throwable) {
            Log.w("Dnd", "screen", t)
            try { respondToCall(details, Dnd.allowResponse()) } catch (_: Throwable) {}
        }
    }
}

/** Kept so callers can refresh state; the Android 9 fallback uses DndPhoneReceiver. */
object LegacyDnd {
    fun sync(c: Context) {}

    @Suppress("DEPRECATION")
    fun reject(c: Context, number: String?) {
        try {
            val tc = c.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return
            if (tc.endCall()) Dnd.logBlocked(c, number)
        } catch (t: Throwable) { Log.w("Dnd", "endCall", t) }
    }
}
