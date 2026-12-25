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
    private val cancelled: AtomicBoolean = AtomicBoolean(false)
) {

    fun run(goal: String): LoopResult {
        stuckPolicy.reset()
        var stepsExecuted = 0
        val completedSubgoals = ArrayList<String>()
        var lastFailure: String? = null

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

            callbacks?.onStatus("Planning next steps...")
            val appCard = appCards?.getGuideForPackage(obs.packageName)
            val plan = manager.plan(
                goal = goal,
                screenText = obs.wrappedPromptText,
                completedSubgoals = completedSubgoals,
                lastFailure = lastFailure,
                appCard = appCard
            )
            lastFailure = null

            if (plan.isComplete) {
                return LoopResult(
                    success = plan.success,
                    message = plan.completeMessage,
                    stepsExecuted = stepsExecuted,
                    stopReason = "manager_complete"
                )
            }

            val subgoals = if (plan.subgoals.isEmpty()) listOf(goal) else plan.subgoals
            var needsReplan = false

            for (subgoal in subgoals) {
                if (stepsExecuted >= PLANNING_MAX_STEPS) {
                    return LoopResult(false, "Reached max steps ($PLANNING_MAX_STEPS)", stepsExecuted, "max_steps")
                }

                callbacks?.onStatus("Subgoal: $subgoal")
                val recentActions = ArrayList<ActionRecord>()
                var lastStep: LastStepDetail? = null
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

                    val subAppCard = appCards?.getGuideForPackage(beforeObs.packageName)
                    val action = executor.selectAction(
                        subgoal = subgoal,
                        wrappedScreenTree = beforeObs.wrappedPromptText,
                        validTapIndices = beforeObs.tapTargets.keys,
                        recentActions = recentActions,
                        lastStep = lastStep,
                        appCard = subAppCard,
                        recoveryHint = recoveryHint
                    )

                    if (action is AgentAction.Complete) {
                        if (action.success) {
                            completedSubgoals.add(subgoal)
                            subgoalSucceeded = true
                        } else {
                            lastFailure = action.message
                            needsReplan = true
                        }
                        break
                    }

                    val actionSummary = summarizeAction(action)

                    if (requiresSafetyCheck(action)) {
                        val decision = safetyGate.check(
                            state = beforeObs.formattedText,
                            actionSummary = actionSummary,
                            context = "goal=$goal; subgoal=$subgoal"
                        )
                        if (decision.requireConfirmation) {
                            val approved = callbacks?.requestUserConfirmation(decision, actionSummary) ?: false
                            if (!approved) {
                                return LoopResult(
                                    success = false,
                                    message = "Action cancelled by user safety gate",
                                    stepsExecuted = stepsExecuted,
                                    stopReason = "user_denied"
                                )
                            }
                            // Re-observe screen after confirmation to prevent TOCTOU drift.
                            val afterConfirmObs = driver.observeScreen()
                                ?: return LoopResult(
                                    success = false,
                                    message = "Screen unavailable after user confirmation",
                                    stepsExecuted = stepsExecuted,
                                    stopReason = "no_screen"
                                )
                            if (afterConfirmObs.blockedBySecureScreen) {
                                return LoopResult(
                                    success = false,
                                    message = afterConfirmObs.blockReason ?: "Protected screen blocked",
                                    stepsExecuted = stepsExecuted,
                                    stopReason = "secure_screen"
                                )
                            }
                            if (!PrismSafetyGate.verifyFingerprintUnchanged(
                                    beforeObs.fingerprint.digest,
                                    afterConfirmObs.fingerprint.digest
                                )
                            ) {
                                return LoopResult(
                                    success = false,
                                    message = "Screen changed while waiting for confirmation; aborting action",
                                    stepsExecuted = stepsExecuted,
                                    stopReason = "screen_changed_during_confirm"
                                )
                            }
                        }
                    }

                    val result = driver.execute(action)
                    stepsExecuted++
                    callbacks?.onStep(stepsExecuted, subgoal, action, result)

                    val afterObs = driver.observeScreen()
                    if (afterObs?.blockedBySecureScreen == true) {
                        return LoopResult(
                            success = false,
                            message = afterObs.blockReason ?: "Protected screen blocked",
                            stepsExecuted = stepsExecuted,
                            stopReason = "secure_screen"
                        )
                    }

                    val screenChanged = afterObs != null &&
                        afterObs.fingerprint.digest != beforeObs.fingerprint.digest

                    recentActions.add(
                        ActionRecord(
                            step = stepsExecuted,
                            actionSummary = actionSummary,
                            resultSummary = result.message,
                            screenChanged = screenChanged
                        )
                    )
                    lastStep = LastStepDetail(
                        beforeApp = beforeObs.packageName,
                        afterApp = afterObs?.packageName ?: beforeObs.packageName,
                        beforeFocus = beforeObs.focusedText,
                        afterFocus = afterObs?.focusedText ?: beforeObs.focusedText,
                        beforeKeyboard = beforeObs.keyboardVisible,
                        afterKeyboard = afterObs?.keyboardVisible ?: beforeObs.keyboardVisible,
                        screenChanged = screenChanged,
                        actionSummary = actionSummary,
                        resultMessage = result.message
                    )

                    if (afterObs != null) {
                        obs = afterObs
                    }

                    val recovery = stuckPolicy.recordStep(
                        action = action,
                        screenChanged = screenChanged,
                        fingerprintDigest = obs.fingerprint.digest
                    )
                    when (recovery.status) {
                        RecoveryStatus.OK -> recoveryHint = null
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
                return LoopResult(
                    success = true,
                    message = plan.findings.ifBlank { "Completed all subgoals" },
                    stepsExecuted = stepsExecuted,
                    stopReason = "completed"
                )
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
        is AgentAction.Wait,
        is AgentAction.ListApps,
        is AgentAction.Complete -> false
        else -> true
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
    }
}
