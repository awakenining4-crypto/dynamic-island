package com.mai.dynamicisland

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.os.Parcelable
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

class IslandNotificationService : NotificationListenerService() {
    private var watcher: MediaWatcher? = null
    private val lastSig = HashMap<String, String>()

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        connected = true
        try {
            watcher = MediaWatcher(this, ComponentName(this, IslandNotificationService::class.java)).also { it.start() }
        } catch (t: Throwable) { Log.w(TAG, "media watcher", t) }
        // No accessibility host? Use "display over other apps" if allowed.
        Island.tryOverlayHost(this)
        Island.statusListener?.invoke()
    }

    override fun onListenerDisconnected() {
        connected = false
        watcher?.stop(); watcher = null
        Island.onMedia(null)
        Island.detach(this)
        if (instance === this) instance = null
        Island.statusListener?.invoke()
        super.onListenerDisconnected()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 40) Island.onLowMemory()
    }

    override fun onDestroy() {
        connected = false
        watcher?.stop(); watcher = null
        Island.detach(this)
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try { handle(sbn) } catch (t: Throwable) { Log.w(TAG, "posted", t) }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        try {
            lastSig.remove(sbn.key)
            Island.onNotificationRemoved(sbn.key)
        } catch (t: Throwable) { Log.w(TAG, "removed", t) }
    }

    private fun handle(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        val ex = n.extras ?: return
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = (ex.getCharSequence(Notification.EXTRA_TEXT) ?: ex.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString()?.trim() ?: ""

        if (n.category == Notification.CATEGORY_CALL) { handleCall(sbn, n, title, text); return }
        // Do Not Disturb: hide a missed-call notification from the dialer if one slips through.
        if (n.category == Notification.CATEGORY_MISSED_CALL && Dnd.suppressCall(this, sbn.packageName) && sbn.postTime >= Prefs.sp(this).getLong(Dnd.SINCE, 0L)) {
            try { cancelNotification(sbn.key) } catch (_: Throwable) {}
            return
        }

        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (sbn.isOngoing || n.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) return
        if (ex.containsKey(Notification.EXTRA_MEDIA_SESSION)) return
        if (n.category == Notification.CATEGORY_PROGRESS || n.category == Notification.CATEGORY_TRANSPORT) return
        if (title.isBlank() && text.isBlank()) return
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                val r = Ranking()
                if (currentRanking?.getRanking(sbn.key, r) == true && r.importance in 1 until NotificationManager.IMPORTANCE_DEFAULT) return
            } catch (_: Throwable) {}
        }
        val sig = "$title|$text"
        if (lastSig[sbn.key] == sig) return
        lastSig[sbn.key] = sig
        if (lastSig.size > 200) lastSig.clear()

        Island.onNotification(NotifItem(sbn.key, sbn.packageName, title, text, iconFor(sbn, n), n.contentIntent))
    }

    private fun handleCall(sbn: StatusBarNotification, n: Notification, title: String, text: String) {
        // Do Not Disturb: hide phone-call pop-ups; internet calls (WhatsApp, ...) stay unless "Allow mobile data calls" is off.
        if (Dnd.suppressCall(this, sbn.packageName)) {
            if (!Dnd.isPhoneApp(sbn.packageName)) {
                // Internet call: dismiss its incoming-call notification if it is still ringing (can't hang up the call itself).
                val ringing = sbn.notification?.fullScreenIntent != null ||
                    (sbn.notification?.actions?.any { it.title?.toString()?.contains(Regex("answer|accept|decline|reject", RegexOption.IGNORE_CASE)) == true } == true)
                if (ringing) try { cancelNotification(sbn.key) } catch (_: Throwable) {}
            }
            return
        }
        val ex = n.extras
        var answer: PendingIntent? = null
        var decline: PendingIntent? = null
        var callType = -1
        if (Build.VERSION.SDK_INT >= 31) {
            callType = ex.getInt("android.callType", -1)
            answer = parcel(ex.get("android.answerIntent"))
            decline = parcel(ex.get("android.declineIntent")) ?: parcel(ex.get("android.hangUpIntent"))
        }
        val acts = n.actions ?: emptyArray()
        if (answer == null) answer = acts.firstOrNull { it.title?.toString()?.contains(Regex("answer|accept|pick", RegexOption.IGNORE_CASE)) == true }?.actionIntent
        if (decline == null) decline = acts.firstOrNull { it.title?.toString()?.contains(Regex("decline|reject|dismiss|end|hang", RegexOption.IGNORE_CASE)) == true }?.actionIntent
        val chrono = ex.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        val incoming = when (callType) {
            1 -> true; 2 -> false
            else -> !chrono && (answer != null || n.fullScreenIntent != null)
        }
        if (incoming && answer == null && acts.size >= 2) { answer = acts[acts.size - 1].actionIntent; if (decline == null) decline = acts[0].actionIntent }
        Island.onNotification(NotifItem(sbn.key, sbn.packageName, title, text, iconFor(sbn, n), n.contentIntent ?: n.fullScreenIntent,
            isCall = true, incoming = incoming, answer = answer, decline = decline))
    }

    private fun parcel(o: Any?): PendingIntent? = o as? PendingIntent

    private fun iconFor(sbn: StatusBarNotification, n: Notification): Bitmap? {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                val large: Icon? = n.getLargeIcon()
                large?.loadDrawable(this)?.toBitmapSafe(112)?.let { return it }
            }
            @Suppress("DEPRECATION")
            (n.largeIcon)?.let { return it.scaledDown(112) }
        } catch (_: Throwable) {}
        return try { packageManager.getApplicationIcon(sbn.packageName).toBitmapSafe(112) } catch (_: Throwable) { null }
    }

    companion object {
        private const val TAG = "IslandNLS"
        @Volatile var instance: IslandNotificationService? = null
        @Volatile var connected = false
    }
}

/** Follows the active media sessions (needs notification access). */
class MediaWatcher(private val ctx: Context, private val comp: ComponentName) {
    private val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val controllers = ArrayList<MediaController>()
    private var current: MediaController? = null
    private var lastArtSrc: Bitmap? = null
    private var lastArt: Bitmap? = null

    private val cb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onSessionDestroyed() = refresh(null)
    }
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { refresh(it) }

    fun start() {
        msm.addOnActiveSessionsChangedListener(sessionsListener, comp)
        refresh(null)
        Island.mediaControl = { cmd -> control(cmd) }
    }

    fun stop() {
        try { msm.removeOnActiveSessionsChangedListener(sessionsListener) } catch (_: Throwable) {}
        controllers.forEach { try { it.unregisterCallback(cb) } catch (_: Throwable) {} }
        controllers.clear(); current = null
        Island.mediaControl = null
    }

    private fun refresh(list: List<MediaController>?) {
        try {
            val l = list ?: msm.getActiveSessions(comp)
            controllers.forEach { try { it.unregisterCallback(cb) } catch (_: Throwable) {} }
            controllers.clear()
            l.forEach { try { it.registerCallback(cb); controllers.add(it) } catch (_: Throwable) {} }
            publish()
        } catch (t: Throwable) { Log.w("MediaWatcher", "refresh", t) }
    }

    private fun publish() {
        try {
            val c = controllers.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: controllers.firstOrNull()
            current = c
            val md = c?.metadata
            if (c == null || md == null) { Island.onMedia(null); return }
            val t = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
            if (t.isBlank()) { Island.onMedia(null); return }
            val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
            val src = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            if (src !== lastArtSrc) { lastArtSrc = src; lastArt = src?.scaledDown(160) }
            val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING || c.playbackState?.state == PlaybackState.STATE_BUFFERING
            Island.mediaOpen = c.sessionActivity ?: ctx.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(ctx, 7, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            Island.onMedia(MediaInfo(t, artist, lastArt, playing, c.packageName))
        } catch (t: Throwable) { Log.w("MediaWatcher", "publish", t) }
    }

    private fun control(cmd: String) {
        val c = current ?: return
        try {
            val tc = c.transportControls
            when (cmd) {
                "play" -> if (c.playbackState?.state == PlaybackState.STATE_PLAYING) tc.pause() else tc.play()
                "next" -> tc.skipToNext()
                "prev" -> tc.skipToPrevious()
            }
        } catch (t: Throwable) { Log.w("MediaWatcher", "control", t) }
    }
}
