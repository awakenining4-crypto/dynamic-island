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
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Island.relayout()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        running = false
        Island.detach(this)
        return super.onUnbind(intent)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= 40) Island.onLowMemory()
    }

    override fun onDestroy() {
        running = false
        Island.detach(this)
        super.onDestroy()
    }

    companion object { @Volatile var running = false }
}
