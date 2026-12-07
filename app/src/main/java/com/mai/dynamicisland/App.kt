package com.mai.dynamicisland

import android.app.Application
import android.content.ComponentCallbacks2

class App : Application() {
    override fun onLowMemory() {
        super.onLowMemory()
        Island.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW || level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE) {
            Island.onLowMemory()
        }
    }
}
