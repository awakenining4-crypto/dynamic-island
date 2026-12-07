package com.mai.dynamicisland

import android.content.Context
import android.content.SharedPreferences

const val DEFAULT_COLOR = 0xFFFF2D8A.toInt()

/** Snapshot of the user's settings. All sizes are in dp. */
class IslandSettings(p: SharedPreferences) {
    val enabled = p.getBoolean(Prefs.ENABLED, true)
    val width = p.getInt(Prefs.WIDTH, 120)
    val height = p.getInt(Prefs.HEIGHT, 34)
    val offsetY = p.getInt(Prefs.OFFSET_Y, 6)
    val hpos = p.getInt(Prefs.HPOS, 50)
    val color = p.getInt(Prefs.COLOR, DEFAULT_COLOR)
    val gradient = p.getBoolean(Prefs.GRADIENT, true)
    val notif = p.getBoolean(Prefs.F_NOTIF, true)
    val media = p.getBoolean(Prefs.F_MEDIA, true)
    val charge = p.getBoolean(Prefs.F_CHARGE, true)
    val call = p.getBoolean(Prefs.F_CALL, true)
    val wave = p.getBoolean(Prefs.F_WAVE, true)
    val clips = p.getBoolean(Prefs.F_CLIPS, true)
    val duration = p.getInt(Prefs.DURATION, 4)
}

object Prefs {
    const val NAME = "island"
    const val ENABLED = "enabled"
    const val WIDTH = "width"
    const val HEIGHT = "height"
    const val OFFSET_Y = "offset_y"
    const val HPOS = "hpos"
    const val COLOR = "color"
    const val GRADIENT = "gradient"
    const val F_NOTIF = "f_notif"
    const val F_MEDIA = "f_media"
    const val F_CHARGE = "f_charge"
    const val F_CALL = "f_call"
    const val F_WAVE = "f_wave"
    const val F_CLIPS = "f_clips"
    const val DURATION = "duration"
    const val TIP_POPUPS = "tip_popups"
    const val DUO_GLASS = "duo_glass"
    const val DUO_TILT = "duo_tilt"

    fun sp(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    fun load(c: Context) = IslandSettings(sp(c))
}
