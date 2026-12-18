package com.mai.dynamicisland

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile "Call DND": swipe down and tap to turn call blocking on or off. */
class DndTileService : TileService() {
    override fun onStartListening() { super.onStartListening(); refresh() }

    override fun onClick() {
        super.onClick()
        val turnOn = !Dnd.isOn(this)
        if (turnOn && !Dnd.ready(this)) {
            // Needs the one-time "caller ID & spam app" permission: open the app, which asks for it.
            Dnd.setOn(this, true)
            val i = Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_DND_SETUP, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 7, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                } else {
                    @Suppress("DEPRECATION") startActivityAndCollapse(i)
                }
            } catch (_: Throwable) {}
        } else {
            Dnd.setOn(this, turnOn)
        }
        refresh()
    }

    private fun refresh() {
        val t = qsTile ?: return
        val on = Dnd.isOn(this)
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Call DND"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = if (on) (if (Dnd.ready(this)) "Blocking calls" else "Needs setup") else "Off"
        t.updateTile()
    }
}
