package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.enforcement.ProcessMonitor

internal interface NuclearSwitch {
    fun isOn(): Boolean
    fun enable()
    fun disable()
}

object FocusModeExtras {
    internal var nuclear: NuclearSwitch? = null

    fun apply(intensity: String?) {
        if (intensity == null || intensity == "standard") return
        ProcessMonitor.alwaysOnEnabled = true
        Database.setSetting("always_on_enforcement", "true")
        if (intensity == "nuclear") nuclear?.enable()
    }

    fun release() {}
}
