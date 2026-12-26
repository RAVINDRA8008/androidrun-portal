package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.ActionResult
import com.mobilerun.portal.aagna.bridge.AgentAction
import com.mobilerun.portal.aagna.bridge.PortalBridge
import com.mobilerun.portal.aagna.bridge.ScreenObservation
import java.util.concurrent.atomic.AtomicBoolean

interface DeviceDriver {
    fun observeScreen(): ScreenObservation?
    fun execute(action: AgentAction): ActionResult
}

class PortalBridgeDriver(private val bridge: PortalBridge) : DeviceDriver {
    override fun observeScreen(): ScreenObservation? = bridge.observeScreen()
    override fun execute(action: AgentAction): ActionResult = bridge.execute(action)
}

data class LoopResult(
    val success: Boolean,
    val message: String,
    val stepsExecuted: Int,
    val stopReason: String
)

interface LoopCallbacks {
    fun onStep(step: Int, subgoal: String, action: AgentAction, result: ActionResult)
    fun onStatus(status: String)
    fun requestUserConfirmation(decision: SafetyDecision, actionSummary: String): Boolean
}

/**
 * Orchestrates the MobileRun Manager/Executor loop with fail-closed Prism safety gating,
 * fingerprint TOCTOU verification after confirmation, and stuck/cycle recovery.
 */
class MobileRunLoop(
    private val driver: DeviceDriver,
    private val manager: SarvamManagerClient,
    private val executor: SarvamExecutorClient,
    private val safetyGate: PrismSafetyGate,
    private val appCards: AppCardRepository? = null,
    private val stuckPolicy: StuckRecoveryPolicy = StuckRecoveryPolicy(),
    private val callbacks: LoopCallbacks? = null,
    private val cancelled: AtomicBoolean = AtomicBoolean(false),
    private val sleeper: (Long) -> Unit = Thread::sleep
) {

    fun run(goal: String): LoopResult {
        stuckPolicy.reset()
        var stepsExecuted = 0
        val ordered = goal.split(Regex("""(?i)\s+(?:and then|then)\s+"""))
        var verifiedChanges = 0
        fun missingEvidence() = ordered.size > 1 && verifiedChanges < ordered.size
        fun evidenceHint() = "Only $verifiedChanges verified actions for ${ordered.size} ordered steps. Plan remaining actions. The command screen is not proof of completion."
        var lastPlanStep = -1
        var idlePlans = 0
        var unverified: String? = null
        val dispatched = mutableSetOf<Pair<String, AgentAction>>()
        val routes = RouteMemory()
        val completedSubgoals = ArrayList<String>()
        var lastFailure: String? = null
        var lastCompleteMessage = ""
        val recentActions = ArrayList<ActionRecord>()
        var lastStep: LastStepDetail? = null
        var pendingPlan: ManagerPlan? = null

        var obs = driver.observeScreen()
            ?: return LoopResult(false, "Accessibility service unavailable", 0, "no_screen")
        if (obs.blockedBySecureScreen) {
            return LoopResult(
                success = false,
                message = obs.blockReason ?: "Protected screen blocked",
                stepsExecuted = 0,
                stopReason = "secure_screen"
            )
        }

        while (stepsExecuted < PLANNING_MAX_STEPS) {
            if (cancelled.get()) {
                return LoopResult(false, "Cancelled by user", stepsExecuted, "cancelled")
            }

            // Executor errors and complete(false) do not consume device steps.
            idlePlans = if (lastPlanStep == stepsExecuted) idlePlans + 1 else 0
            lastPlanStep = stepsExecuted
            if (idlePlans >= 3) {
                return LoopResult(false, lastFailure ?: "No progress after three plans", stepsExecuted, "no_progress")
            }
            val plan = pendingPlan ?: run {
                callbacks?.onStatus("Planning next steps...")
                val appCard = appCards?.getGuideForPackage(obs.packageName)
                manager.plan(
                    goal = goal,
                    screenText = obs.wrappedPromptText,
                    completedSubgoals = completedSubgoals,
                    lastFailure = lastFailure,
                    appCard = appCard
                )
            }
            pendingPlan = null
            lastFailure = null

            if (cancelled.get()) return LoopResult(false, "Stopped", stepsExecuted, "cancelled")
            if (plan.isComplete) {
                if (plan.success && missingEvidence()) {
                    lastFailure = evidenceHint()
                    callbacks?.onStatus(lastFailure)
                    if (stepsExecuted == 0) pendingPlan = ManagerPlan(ordered, lastFailure)
                    continue
                }
                if (plan.success && unverified != null) return LoopResult(false, unverified, stepsExecuted, "unverified")
                return LoopResult(
                    success = plan.success,
                    message = plan.completeMessage,
                    stepsExecuted = stepsExecuted,
                    stopReason = "manager_complete"
                )
            }

            val subgoals = plan.subgoals.ifEmpty { listOf(goal) }
                .map { it.trim() }.distinctBy { it.lowercase() }
                .filterNot { next -> completedSubgoals.any { it.equals(next, ignoreCase = true) } }
            if (subgoals.isEmpty()) {
                lastFailure = "Only completed steps were proposed. Verify the goal or give remaining steps."
                continue
            }
            var needsReplan = false

            for (subgoal in subgoals) {
                if (stepsExecuted >= PLANNING_MAX_STEPS) {
                    return LoopResult(false, "Reached max steps ($PLANNING_MAX_STEPS)", stepsExecuted, "max_steps")
                }

                callbacks?.onStatus("Subgoal: $subgoal")
                // Keep the last 2 actions and lastStep across subgoals so the Executor retains immediate context.
                if (recentActions.size > 2) {
                    val tail = recentActions.takeLast(2)
                    recentActions.clear()
                    recentActions.addAll(tail)
                }
                var recoveryHint: String? = null
                var subgoalSucceeded = false

                for (subStep in 1..SUBGOAL_STEPS) {
                    if (cancelled.get()) {
                        return LoopResult(false, "Cancelled by user", stepsExecuted, "cancelled")
                    }
                    if (stepsExecuted >= PLANNING_MAX_STEPS) {
                        return LoopResult(false, "Reached max steps ($PLANNING_MAX_STEPS)", stepsExecuted, "max_steps")
                    }

                    val beforeObs = driver.observeScreen()
                        ?: return LoopResult(false, "Accessibility service unavailable", stepsExecuted, "no_screen")
                    if (beforeObs.blockedBySecureScreen) {
                        return LoopResult(
                            success = false,
                            message = beforeObs.blockReason ?: "Protected screen blocked",
                            stepsExecuted = stepsExecuted,
                            stopReason = "secure_screen"
                        )
                    }
                    obs = beforeObs

                    val excluded = routes.excluded(beforeObs)
                    if (excluded.isNotEmpty()) {
                        recoveryHint = "These controls returned to an earlier screen or failed: $excluded. Do not select them by index or coordinates. Inspect current results, scroll for new content or choose a different route."
                    }
                    val subAppCard = appCards?.getGuideForPackage(beforeObs.packageName)
                    val action = try {
                        executor.selectAction(
                            subgoal = subgoal,
                            wrappedScreenTree = beforeObs.wrappedPromptText,
                            validTapIndices = beforeObs.tapTargets.keys - excluded,
                            recentActions = recentActions,
                            lastStep = lastStep,
                            appCard = subAppCard,
                            recoveryHint = recoveryHint,
                            overallGoal = goal
                        )
                    } catch (e: IllegalArgumentException) {
                        lastFailure = "Executor failed: ${e.message}"
                        needsReplan = true
                        break
                    }

                    if (action is AgentAction.Complete) {
                        if (action.success && ordered.size > 1 && verifiedChanges == 0) {
                            lastFailure = evidenceHint()
                            needsReplan = true
                            break
                        }
                        if (action.success && unverified != null) {
                            lastFailure = unverified
                            needsReplan = true
                        } else if (action.success) {
                            completedSubgoals.add(subgoal)
                            if (action.message.isNotBlank()) {
                                lastCompleteMessage = action.message
                            }
                            subgoalSucceeded = true
                        } else {
                            lastFailure = action.message
                            needsReplan = true
                        }
                        break
                    }

                    val target = ActionRisk.target(action, beforeObs)
                    val label = target?.displayLabel?.take(60).orEmpty()
                    val review = if (target?.resourceId?.endsWith("/send") == true) {
                        beforeObs.elements.filter { !it.isPassword && it.resourceId.substringAfterLast('/') in
                            setOf("conversation_contact_name", "conversation_title", "entry") }
                            .joinToString(" • ") { it.displayLabel }.take(200)
                    } else ""
                    val actionSummary = summarizeAction(action) + if (label.isBlank()) "" else " • $label"

                    val dispatchKey = beforeObs.fingerprint.digest to action
                    if (dispatchKey in dispatched || routes.blocked(beforeObs, action)) {
                        val hint = "Already performed $actionSummary here. Check the result or choose another action."
                        if (recoveryHint == hint) {
                            lastFailure = hint
                            needsReplan = true
                            break
                        }
                        recoveryHint = hint
                        callbacks?.onStatus(hint)
                        sleeper(INTERACTION_SETTLE_MS)
                        continue
                    }

                    var approved = false
                    if (requiresSafetyCheck(action)) {
                        val decision = ActionRisk.local(action, beforeObs) ?: safetyGate.check(
                            state = beforeObs.formattedText,
                            actionSummary = actionSummary,
                            context = "goal=$goal; subgoal=$subgoal"
                        )
                        if (decision.requireConfirmation) {
                            approved = callbacks?.requestUserConfirmation(decision, "${beforeObs.appName} • $subgoal\n$actionSummary $review") ?: false
                            if (!approved) {
                                return LoopResult(
                                    success = false,
                                    message = "Action cancelled by user safety gate",
                                    stepsExecuted = stepsExecuted,
                                    stopReason = "user_denied"
                                )
                            }
                        }
                    }

                    // Model calls can outlive the screen and the index-to-target mapping.
                    if (action !is AgentAction.Wait && action !is AgentAction.ListApps) {
                        if (approved) {
                            // Allow the user to close the notification shade. Never act on System UI.
                            for (poll in 1..20) {
                                if (cancelled.get()) return LoopResult(false, "Stopped", stepsExecuted, "cancelled")
                                sleeper(200)
                                if (driver.observeScreen()?.packageName != "com.android.systemui") break
                            }
                        }
                        val current = driver.observeScreen()
                            ?: return LoopResult(false, "Screen unavailable", stepsExecuted, "no_screen")
                        if (current.blockedBySecureScreen) {
                            return LoopResult(false, "Protected screen blocked", stepsExecuted, "secure_screen")
                        }
                        if (!ScreenContinuity.sameTarget(action, beforeObs, current)) {
                            callbacks?.onStatus("Target changed • ${beforeObs.packageName} → ${current.packageName}")
                            if (approved) {
                                return LoopResult(false, "Screen changed during confirmation",
                                    stepsExecuted, "screen_changed_during_confirm")
                            }
                            obs = current
                            recoveryHint = "Screen changed before execution. Choose again from the current screen."
                            continue
                        }
                    }

                    if (cancelled.get()) {
                        return LoopResult(false, "Cancelled by user", stepsExecuted, "cancelled")
                    }

                    val alreadyOpen = action is AgentAction.StartApp && (
                        beforeObs.packageName.equals(action.appId, ignoreCase = true) ||
                            beforeObs.appName.equals(action.appId, ignoreCase = true)
                        )
                    val dispatch = if (alreadyOpen) {
                        ActionResult(
                            success = false,
                            message = "${beforeObs.appName.ifBlank { beforeObs.packageName }} is ALREADY open in foreground. Do NOT call start_app again; tap/type on the screen elements now.",
                            actionName = action.name
                        )
                    } else {
                        driver.execute(action)
                    }
                    stepsExecuted++
                    if (dispatch.requiresUserHandoff) return LoopResult(false, dispatch.message, stepsExecuted, "handoff")
                    if (dispatch.success && action !is AgentAction.Wait && action !is AgentAction.ListApps &&
                        action !is AgentAction.Swipe) dispatched.add(dispatchKey)
                    val afterObs = ActionVerification.observe(driver, action, dispatch, beforeObs, cancelled, sleeper)
                        ?: return LoopResult(false, "Screen unavailable or cancelled", stepsExecuted, "no_screen")
                    if (afterObs.blockedBySecureScreen) return LoopResult(false, "Protected screen", stepsExecuted, "secure_screen")
                    val verified = ActionVerification.matches(action, dispatch, beforeObs, afterObs)
                    val result = if (dispatch.success && !verified) dispatch.copy(success = false,
                        message = "No evidence of success for $actionSummary. Inspect the screen before continuing.") else dispatch
                    if (action !is AgentAction.Wait && action !is AgentAction.ListApps) {
                        if (verified) verifiedChanges++
                        unverified = if (verified || alreadyOpen) null else result.message
                    }
                    callbacks?.onStep(stepsExecuted, subgoal, action, result)
                    if (approved && !verified) return LoopResult(false, result.message, stepsExecuted, "unverified")
                    val screenChanged = ActionVerification.changed(beforeObs, afterObs)
                    val resultSummary = if (result.success) result.message else "FAILED: ${result.message}"

                    recentActions.add(
                        ActionRecord(
                            step = stepsExecuted,
                            actionSummary = actionSummary,
                            resultSummary = resultSummary,
                            screenChanged = screenChanged
                        )
                    )
                    lastStep = LastStepDetail(
                        beforeApp = beforeObs.packageName,
                        afterApp = afterObs.packageName,
                        beforeFocus = beforeObs.focusedText,
                        afterFocus = afterObs.focusedText,
                        beforeKeyboard = beforeObs.keyboardVisible,
                        afterKeyboard = afterObs.keyboardVisible,
                        screenChanged = screenChanged,
                        actionSummary = actionSummary,
                        resultMessage = resultSummary
                    )

                    obs = afterObs

                    val returned = routes.record(beforeObs, action, afterObs, verified)
                    if (returned) callbacks?.onStatus("Returned to earlier screen. Excluding the previous route.")
                    val recovery = stuckPolicy.recordStep(
                        action = action,
                        screenChanged = screenChanged,
                        fingerprintDigest = obs.fingerprint.digest
                    )
                    when (recovery.status) {
                        RecoveryStatus.OK -> recoveryHint = unverified
                        RecoveryStatus.WARN -> recoveryHint = recovery.guidance
                        RecoveryStatus.STOP -> {
                            return LoopResult(
                                success = false,
                                message = recovery.guidance ?: "Stopped due to repeated no-progress steps",
                                stepsExecuted = stepsExecuted,
                                stopReason = recovery.reason ?: "stuck"
                            )
                        }
                    }
                }

                if (needsReplan) break
                if (!subgoalSucceeded) {
                    lastFailure = "Subgoal '$subgoal' did not complete within $SUBGOAL_STEPS steps"
                    needsReplan = true
                    break
                }
            }

            if (!needsReplan) {
                callbacks?.onStatus("Verifying goal completion...")
                val verifyAppCard = appCards?.getGuideForPackage(obs.packageName)
                val verifyPlan = manager.plan(
                    goal = goal,
                    screenText = obs.wrappedPromptText,
                    completedSubgoals = completedSubgoals,
                    lastFailure = null,
                    appCard = verifyAppCard
                )
                if (verifyPlan.isComplete) {
                    if (verifyPlan.success && missingEvidence()) {
                        lastFailure = evidenceHint()
                        continue
                    }
                    return LoopResult(
                        success = verifyPlan.success,
                        message = verifyPlan.completeMessage.ifBlank {
                            lastCompleteMessage.ifBlank { "Completed all subgoals" }
                        },
                        stepsExecuted = stepsExecuted,
                        stopReason = "completed"
                    )
                }
                pendingPlan = verifyPlan
            }
        }

        return LoopResult(
            success = false,
            message = "Reached max steps ($PLANNING_MAX_STEPS)",
            stepsExecuted = stepsExecuted,
            stopReason = "max_steps"
        )
    }

    private fun requiresSafetyCheck(action: AgentAction): Boolean = when (action) {
        is AgentAction.TapElement,
        is AgentAction.Tap,
        is AgentAction.Type,
        is AgentAction.OpenDeepLink,
        is AgentAction.StopApp -> true
        is AgentAction.Key -> action.nameOrCode.trim().lowercase() !in setOf("home", "back", "recents")
        is AgentAction.Swipe,
        is AgentAction.StartApp,
        is AgentAction.Wait,
        is AgentAction.ListApps,
        is AgentAction.Complete -> false
    }

    private fun summarizeAction(action: AgentAction): String = when (action) {
        is AgentAction.TapElement -> "tap_element(${action.index})"
        is AgentAction.Tap -> "tap(${action.x},${action.y})"
        is AgentAction.Swipe -> "swipe(${action.x1},${action.y1}->${action.x2},${action.y2})"
        is AgentAction.Type -> "type(clear=${action.clear}, len=${action.text.length})"
        is AgentAction.Key -> "key(${action.nameOrCode})"
        is AgentAction.Wait -> "wait"
        is AgentAction.StartApp -> "start_app(${action.appId})"
        is AgentAction.StopApp -> "stop_app(${action.appId})"
        is AgentAction.ListApps -> "list_apps(includeSystem=${action.includeSystem})"
        is AgentAction.OpenDeepLink -> "open_deep_link(${action.deepLink})"
        is AgentAction.Complete -> "complete(${action.success})"
    }

    companion object {
        const val PLANNING_MAX_STEPS = 40
        const val SUBGOAL_STEPS = 10
        private const val INTERACTION_SETTLE_MS = 500L
    }
}
