package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.AgentAction

enum class RecoveryStatus {
    OK,
    WARN,
    STOP
}

data class RecoveryDecision(
    val status: RecoveryStatus,
    val reason: String? = null,
    val guidance: String? = null
)

class StuckRecoveryPolicy {

    companion object {
        const val COORD_GRID_PX = 48
        const val SAME_ACTION_WARN = 3
        const val SAME_ACTION_STOP = 5
        const val UNCHANGED_SCREEN_WARN = 3
        const val UNCHANGED_SCREEN_STOP = 5
        const val REPEATED_FINGERPRINT_WARN = 3
        const val REPEATED_FINGERPRINT_STOP = 4
        const val MAX_CONSECUTIVE_WAITS = 5
    }

    private var lastActionKey: String? = null
    private var trailingSameActionCount = 0
    private var trailingUnchangedCount = 0
    private var consecutiveWaits = 0
    private val visitCounts = HashMap<String, Int>()

    fun recordStep(
        action: AgentAction,
        screenChanged: Boolean,
        fingerprintDigest: String
    ): RecoveryDecision {
        if (action is AgentAction.Wait) {
            consecutiveWaits++
            lastActionKey = "wait"
            trailingSameActionCount = consecutiveWaits
            if (consecutiveWaits >= MAX_CONSECUTIVE_WAITS) {
                return RecoveryDecision(
                    status = RecoveryStatus.STOP,
                    reason = "stuck",
                    guidance = "Waited $consecutiveWaits consecutive times with no progress. Stop and ask the user for help."
                )
            }
            if (consecutiveWaits >= SAME_ACTION_WARN) {
                return RecoveryDecision(
                    status = RecoveryStatus.WARN,
                    reason = "stuck",
                    guidance = "Waited $consecutiveWaits times. Try interacting with the screen or going back."
                )
            }
            return RecoveryDecision(status = RecoveryStatus.OK)
        }
        consecutiveWaits = 0
        val actionKey = canonicalActionKey(action)
        if (actionKey == lastActionKey) {
            trailingSameActionCount++
        } else {
            lastActionKey = actionKey
            trailingSameActionCount = 1
        }

        if (screenChanged) {
            trailingUnchangedCount = 0
        } else {
            trailingUnchangedCount++
        }

        val visits = (visitCounts[fingerprintDigest] ?: 0) + 1
        visitCounts[fingerprintDigest] = visits

        // Check STOP conditions first so hard stops always take priority over WARN.
        if (trailingSameActionCount >= SAME_ACTION_STOP) {
            return RecoveryDecision(
                status = RecoveryStatus.STOP,
                reason = "stuck",
                guidance = "Repeated the same action $trailingSameActionCount times with no progress. Stop and ask the user for help."
            )
        }
        if (trailingUnchangedCount >= UNCHANGED_SCREEN_STOP) {
            return RecoveryDecision(
                status = RecoveryStatus.STOP,
                reason = "stuck",
                guidance = "Screen remained unchanged for $trailingUnchangedCount consecutive steps. Stop and hand off to the user."
            )
        }
        if (visits >= REPEATED_FINGERPRINT_STOP) {
            return RecoveryDecision(
                status = RecoveryStatus.STOP,
                reason = "cycle",
                guidance = "Returned to the same screen $visits times, indicating a navigation loop. Stop and ask the user."
            )
        }

        // Then WARN conditions.
        if (trailingSameActionCount >= SAME_ACTION_WARN) {
            return RecoveryDecision(
                status = RecoveryStatus.WARN,
                reason = "stuck",
                guidance = "The same action was repeated $trailingSameActionCount times. Try a different element, scroll, or press back."
            )
        }
        if (trailingUnchangedCount >= UNCHANGED_SCREEN_WARN) {
            return RecoveryDecision(
                status = RecoveryStatus.WARN,
                reason = "stuck",
                guidance = "The screen has not changed for $trailingUnchangedCount steps. Try scrolling, tapping another target, or waiting."
            )
        }
        if (visits >= REPEATED_FINGERPRINT_WARN) {
            return RecoveryDecision(
                status = RecoveryStatus.WARN,
                reason = "cycle",
                guidance = "You have visited this screen $visits times. Choose a different navigation path to avoid looping."
            )
        }

        return RecoveryDecision(status = RecoveryStatus.OK)
    }

    fun reset() {
        lastActionKey = null
        trailingSameActionCount = 0
        trailingUnchangedCount = 0
        consecutiveWaits = 0
        visitCounts.clear()
    }

    private fun canonicalActionKey(action: AgentAction): String = when (action) {
        is AgentAction.TapElement -> "tap_element:${action.index}"
        is AgentAction.Tap -> "tap:${action.x / COORD_GRID_PX},${action.y / COORD_GRID_PX}"
        is AgentAction.Swipe -> {
            "swipe:${action.x1 / COORD_GRID_PX},${action.y1 / COORD_GRID_PX}" +
                "->${action.x2 / COORD_GRID_PX},${action.y2 / COORD_GRID_PX}"
        }
        is AgentAction.Type -> "type:${action.clear}:${action.text}"
        is AgentAction.Key -> "key:${action.nameOrCode}"
        is AgentAction.Wait -> "wait"
        is AgentAction.StartApp -> "start_app:${action.appId}"
        is AgentAction.StopApp -> "stop_app:${action.appId}"
        is AgentAction.ListApps -> "list_apps:${action.includeSystem}"
        is AgentAction.OpenDeepLink -> "deep_link:${action.deepLink}"
        is AgentAction.Complete -> "complete:${action.success}"
    }
}
