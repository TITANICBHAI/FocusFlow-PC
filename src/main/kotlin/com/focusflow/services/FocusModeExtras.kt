package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.enforcement.NuclearMode
import com.focusflow.enforcement.ProcessMonitor

internal interface NuclearSwitch {
    fun isOn(): Boolean
    fun enable()
    fun disable()
}

/**
 * Always-On and Nuclear Mode that a focus session switched on for itself.
 *
 * What was switched on is stored in the database, so it is switched off again however the session
 * ends (timer, Dashboard, shutdown, or a crash followed by a restart), and whichever screen is open.
 * Anything the user had already switched on is left alone.
 */
object FocusModeExtras {
    private const val ALWAYS_ON = "always_on_enforcement"
    private const val OWNS_ALWAYS_ON = "session_turned_on_always_on"
    private const val OWNS_NUCLEAR = "session_turned_on_nuclear"

    private val realNuclear = object : NuclearSwitch {
        override fun isOn() = NuclearMode.manualActive
        override fun enable() = NuclearMode.enable()
        override fun disable() = NuclearMode.disable()
    }

    internal var nuclear: NuclearSwitch? = null
    private fun nuclearSwitch() = nuclear ?: realNuclear

    /** [intensity] is null when Focus Mode is off for the session. */
    @Synchronized
    fun apply(intensity: String?) {
        if (intensity == null || intensity == "standard") return
        if (Database.getSetting(ALWAYS_ON) != "true") {
            Database.setSetting(OWNS_ALWAYS_ON, "true")
            Database.setSetting(ALWAYS_ON, "true")
            ProcessMonitor.alwaysOnEnabled = true
        }
        if (intensity == "nuclear" && !nuclearSwitch().isOn()) {
            Database.setSetting(OWNS_NUCLEAR, "true")
            nuclearSwitch().enable()
        }
    }

    @Synchronized
    fun release() {
        if (Database.getSetting(OWNS_ALWAYS_ON) == "true") {
            ProcessMonitor.alwaysOnEnabled = false
            Database.setSetting(ALWAYS_ON, "false")
            Database.setSetting(OWNS_ALWAYS_ON, "false")
        }
        if (Database.getSetting(OWNS_NUCLEAR) == "true") {
            if (nuclearSwitch().isOn()) nuclearSwitch().disable()
            Database.setSetting(OWNS_NUCLEAR, "false")
        }
    }
}
