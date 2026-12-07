package com.mai.dynamicisland

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Configuration
import android.view.accessibility.AccessibilityEvent

class IslandAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        running = true
        Island.attach(this, Island.PRIO_A11Y)
        DuoEffect.onServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        DuoEffect.onEvent(event)
    }
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Island.relayout()
        DuoEffect.onConfigurationChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = false
        DuoEffect.onServiceGone(this)
        Island.detach(this)
        return super.onUnbind(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 40) { Island.onLowMemory(); DuoEffect.hide() }
    }

    override fun onDestroy() {
        running = false
        DuoEffect.onServiceGone(this)
        Island.detach(this)
        super.onDestroy()
    }

    companion object { @Volatile var running = false }
}
