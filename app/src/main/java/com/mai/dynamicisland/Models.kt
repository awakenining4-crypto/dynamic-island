package com.mai.dynamicisland

import android.app.PendingIntent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable

class NotifItem(
    val key: String,
    val pkg: String,
    val title: String,
    val text: String,
    val icon: Bitmap?,
    val intent: PendingIntent?,
    val isCall: Boolean = false,
    val incoming: Boolean = false,
    val answer: PendingIntent? = null,
    val decline: PendingIntent? = null,
)

class MediaInfo(
    val title: String,
    val artist: String,
    val art: Bitmap?,
    val playing: Boolean,
    val pkg: String,
    val fake: Boolean = false,
)

fun Drawable.toBitmapSafe(size: Int = 96): Bitmap? = try {
    if (this is BitmapDrawable && bitmap != null) {
        Bitmap.createScaledBitmap(bitmap, size, size, true)
    } else {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        setBounds(0, 0, size, size)
        draw(c)
        b
    }
} catch (t: Throwable) { null }

fun Bitmap.scaledDown(max: Int = 160): Bitmap = try {
    if (width <= max && height <= max) this
    else {
        val s = max.toFloat() / maxOf(width, height)
        Bitmap.createScaledBitmap(this, maxOf(1, (width * s).toInt()), maxOf(1, (height * s).toInt()), true)
    }
} catch (t: Throwable) { this }
