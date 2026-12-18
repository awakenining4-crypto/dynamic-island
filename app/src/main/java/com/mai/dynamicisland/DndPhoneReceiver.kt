package com.mai.dynamicisland

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.telephony.TelephonyManager

/** Android 9 fallback: rejects ringing calls while DND is on (works even if the app isn't open). */
class DndPhoneReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT != 28) return
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        if (intent.getStringExtra(TelephonyManager.EXTRA_STATE) != TelephonyManager.EXTRA_STATE_RINGING) return
        if (!Dnd.isOn(context) || !Dnd.ready(context)) return
        LegacyDnd.reject(context, intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER))
    }
}
