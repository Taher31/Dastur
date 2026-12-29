package com.shenava.offlineasr

import android.app.Application
import com.shenava.offlineasr.assistant.ai.LlmHost

class DasturApp : Application() {
    override fun onCreate() {
        super.onCreate()
        LlmHost.init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) LlmHost.unloadIfIdle()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        LlmHost.unloadIfIdle()
    }
}
