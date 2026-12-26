package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.*

class DeepTrace(private val base: DeviceDriver,
    private val write: (String) -> Unit) : DeviceDriver {
    private var previous = ""
    override fun observeScreen(): ScreenObservation? {
        val next = base.observeScreen()
        val state = next?.let { "${it.packageName} • ${it.tapTargets.size} targets • ${it.fingerprint.digest.take(8)}" } ?: "Accessibility unavailable"
        if (state != previous) write("SCREEN $state")
        previous = state
        return next
    }

    override fun execute(action: AgentAction): ActionResult {
        write("TRY ${action.name}" + if (action is AgentAction.TapElement) " #${action.index}" else "")
        val result = base.execute(action)
        if (!result.success) write("DISPATCH failed")
        return result
    }

}
