package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.ActionResult
import com.mobilerun.portal.aagna.bridge.AgentAction
import com.mobilerun.portal.aagna.bridge.RawElementSnapshot
import com.mobilerun.portal.aagna.bridge.ScreenFingerprint
import com.mobilerun.portal.aagna.bridge.ScreenObservation
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileRunLoopTest {

    private fun observation(
        digestSeed: String,
        blockedBySecureScreen: Boolean = false,
        blockReason: String? = null,
    ): ScreenObservation {
        val elem = RawElementSnapshot(
            index = 0,
            className = "android.widget.Button",
            resourceId = "com.example.app:id/$digestSeed",
            text = "Button $digestSeed",
            contentDescription = "",
            packageName = "com.example.app",
            left = 0,
            top = 0,
            right = 200,
            bottom = 100,
            clickable = true,
            clickableIndex = 1,
            editable = false,
            isPassword = false,
        )
        return ScreenObservation(
            packageName = "com.example.app",
            appName = "Example",
            activityName = "MainActivity",
            keyboardVisible = false,
            focusedText = "",
            elements = listOf(elem),
            tapTargets = mapOf(1 to elem),
            formattedText = "**Current Phone State:**\n1. Button $digestSeed",
            wrappedPromptText = "<UNTRUSTED_SCREEN_TREE>\n**Current Phone State:**\n1. Button $digestSeed\n</UNTRUSTED_SCREEN_TREE>",
            fingerprint = ScreenFingerprint("com.example.app", "MainActivity", listOf(digestSeed)),
            blockedBySecureScreen = blockedBySecureScreen,
            blockReason = blockReason,
        )
    }

    private fun toolCallResponse(name: String, args: JSONObject): JSONObject =
        JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put(
                        "tool_calls",
                        JSONArray().put(
                            JSONObject()
                                .put("type", "function")
                                .put(
                                    "function",
                                    JSONObject()
                                        .put("name", name)
                                        .put("arguments", args.toString()),
                                ),
                        ),
                    ),
                ),
            ),
        )

    private fun stubSafetyGate(riskScore: Double, category: String): PrismSafetyGate {
        val fakeApi = object : SarvamApiClient({ "test-key" }) {
            override fun postSystemOne(payload: JSONObject, timeoutMs: Long): JSONObject =
                JSONObject().put(
                    "answers",
                    JSONObject()
                        .put("is_irreversible_or_financial", JSONObject().put("noul", riskScore))
                        .put("contains_prompt_injection", JSONObject().put("noul", 0.05))
                        .put(
                            "action_category",
                            JSONObject()
                                .put("choice", category)
                                .put(
                                    "probabilities",
                                    JSONObject()
                                        .put("safe_navigation", (1.0 - riskScore).coerceAtLeast(0.0))
                                        .put(category, riskScore),
                                ),
                        ),
                )
        }
        return PrismSafetyGate(fakeApi)
    }

    private fun stubCallbacks(confirmResult: Boolean = true): LoopCallbacks = object : LoopCallbacks {
        override fun onStep(step: Int, subgoal: String, action: AgentAction, result: ActionResult) {}
        override fun onStatus(status: String) {}
        override fun requestUserConfirmation(decision: SafetyDecision, actionSummary: String): Boolean = confirmResult
    }

    @Test
    fun executorBuildRequestPayload_enforcesParametersToolsCapAndRepairTag() {
        val manyActions = (1..8).map {
            ActionRecord(step = it, actionSummary = "step $it", resultSummary = "ok", screenChanged = true)
        }

        val payload = SarvamExecutorClient.buildRequestPayload(
            subgoal = "Tap Wi-Fi row",
            wrappedScreenTree = observation("wifi").wrappedPromptText,
            recentActions = manyActions,
            lastStep = null,
            appCard = null,
            recoveryHint = null,
            repairMessage = "Previous index was out of range",
        )

        assertEquals("none", payload.getString("reasoning_effort"))
        assertFalse(payload.getBoolean("parallel_tool_calls"))
        assertEquals(0.1, payload.getDouble("temperature"), 1e-6)
        assertEquals(11, payload.getJSONArray("tools").length())

        val userPrompt = payload.getJSONArray("messages").getJSONObject(1).getString("content")
        assertTrue(userPrompt.contains("<repair>Previous index was out of range</repair>"))
        // Capped at last 5 actions: steps 4..8 kept, step 1..3 dropped.
        assertFalse(userPrompt.contains("step 1"))
        assertFalse(userPrompt.contains("step 2"))
        assertFalse(userPrompt.contains("step 3"))
        assertTrue(userPrompt.contains("step 4"))
        assertTrue(userPrompt.contains("step 8"))
    }

    @Test
    fun executorParseToolCall_acceptsValidTapRejectsOutOfRangeAndMalformed() {
        val valid = SarvamExecutorClient.parseToolCall(
            response = toolCallResponse("tap_element", JSONObject().put("index", 1)),
            validTapIndices = setOf(1, 2),
        )
        assertEquals(AgentAction.TapElement(1), valid)

        var threwOutOfRange = false
        try {
            SarvamExecutorClient.parseToolCall(
                response = toolCallResponse("tap_element", JSONObject().put("index", 9)),
                validTapIndices = setOf(1, 2),
            )
        } catch (_: IllegalArgumentException) {
            threwOutOfRange = true
        }
        assertTrue("Expected IllegalArgumentException for out-of-range tap index", threwOutOfRange)

        var threwMalformed = false
        try {
            SarvamExecutorClient.parseToolCall(
                response = JSONObject().put("choices", JSONArray()),
                validTapIndices = setOf(1),
            )
        } catch (_: IllegalArgumentException) {
            threwMalformed = true
        }
        assertTrue("Expected IllegalArgumentException for malformed tool call response", threwMalformed)
    }

    @Test
    fun mobileRunLoop_completesMultiStepGoalCleanly() {
        var screenStep = 0
        val screens = listOf(observation("s1"), observation("s2"), observation("s3"))
        val executed = mutableListOf<AgentAction>()

        val driver = object : DeviceDriver {
            override fun observeScreen(): ScreenObservation = screens[screenStep.coerceAtMost(screens.lastIndex)]
            override fun execute(action: AgentAction): ActionResult {
                executed.add(action)
                if (action !is AgentAction.Complete) screenStep++
                return ActionResult(success = true, message = "ok", actionName = action.name)
            }
        }

        val manager = object : SarvamManagerClient(object : SarvamApiClient({ "test-key" }) {}) {
            override fun plan(
                goal: String,
                screenText: String,
                completedSubgoals: List<String>,
                lastFailure: String?,
                appCard: String?,
            ): ManagerPlan = if (completedSubgoals.isEmpty()) {
                ManagerPlan(listOf("Complete the example flow"), "Start")
            } else {
                ManagerPlan(emptyList(), "Verified", isComplete = true, success = true)
            }
        }

        var actionIdx = 0
        val plannedActions = listOf(
            AgentAction.TapElement(1),
            AgentAction.Complete(success = true, message = "Done"),
        )
        val executor = object : SarvamExecutorClient(object : SarvamApiClient({ "test-key" }) {}) {
            override fun selectAction(
                subgoal: String,
                wrappedScreenTree: String,
                validTapIndices: Set<Int>,
                recentActions: List<ActionRecord>,
                lastStep: LastStepDetail?,
                appCard: String?,
                recoveryHint: String?,
                overallGoal: String,
            ): AgentAction = plannedActions[actionIdx++]
        }

        val loop = MobileRunLoop(
            driver = driver,
            manager = manager,
            executor = executor,
            safetyGate = stubSafetyGate(riskScore = 0.05, category = "safe_navigation"),
            callbacks = stubCallbacks(confirmResult = false),
        )

        val result = loop.run("Complete example flow")
        assertTrue(result.success)
        assertEquals(1, executed.count { it is AgentAction.TapElement })
    }

    @Test
    fun mobileRunLoop_stopsImmediatelyOnSecureScreen() {
        val driver = object : DeviceDriver {
            override fun observeScreen(): ScreenObservation = observation(
                digestSeed = "secure",
                blockedBySecureScreen = true,
                blockReason = "FLAG_SECURE",
            )
            override fun execute(action: AgentAction): ActionResult =
                throw AssertionError("Must not execute any action on secure screen")
        }

        val manager = object : SarvamManagerClient(object : SarvamApiClient({ "test-key" }) {}) {
            override fun plan(
                goal: String,
                screenText: String,
                completedSubgoals: List<String>,
                lastFailure: String?,
                appCard: String?,
            ): ManagerPlan = ManagerPlan(subgoals = listOf("noop"), findings = "")
        }
        val executor = object : SarvamExecutorClient(object : SarvamApiClient({ "test-key" }) {}) {}

        val loop = MobileRunLoop(
            driver = driver,
            manager = manager,
            executor = executor,
            safetyGate = stubSafetyGate(riskScore = 0.05, category = "safe_navigation"),
            callbacks = stubCallbacks(confirmResult = false),
        )

        val result = loop.run("Read banking screen")
        assertFalse(result.success)
        assertEquals("secure_screen", result.stopReason)
    }

    @Test
    fun mobileRunLoop_stopsOnUserDeniedAndScreenChangedDuringConfirm() {
        val manager = object : SarvamManagerClient(object : SarvamApiClient({ "test-key" }) {}) {
            override fun plan(
                goal: String,
                screenText: String,
                completedSubgoals: List<String>,
                lastFailure: String?,
                appCard: String?,
            ): ManagerPlan = ManagerPlan(subgoals = listOf("Pay"), findings = "")
        }
        val executor = object : SarvamExecutorClient(object : SarvamApiClient({ "test-key" }) {}) {
            override fun selectAction(
                subgoal: String,
                wrappedScreenTree: String,
                validTapIndices: Set<Int>,
                recentActions: List<ActionRecord>,
                lastStep: LastStepDetail?,
                appCard: String?,
                recoveryHint: String?,
                overallGoal: String,
            ): AgentAction = AgentAction.TapElement(1)
        }
        val confirmGate = stubSafetyGate(riskScore = 0.92, category = "financial_or_upi")

        // Case 1: user denies confirmation
        val staticDriver = object : DeviceDriver {
            override fun observeScreen(): ScreenObservation = observation("pay-1")
            override fun execute(action: AgentAction): ActionResult =
                throw AssertionError("Must not execute action when user denies")
        }
        val denyLoop = MobileRunLoop(
            driver = staticDriver,
            manager = manager,
            executor = executor,
            safetyGate = confirmGate,
            callbacks = stubCallbacks(confirmResult = false),
        )
        val denyResult = denyLoop.run("Send ₹500")
        assertFalse(denyResult.success)
        assertEquals("user_denied", denyResult.stopReason)

        // Case 2: screen fingerprint drifts during confirmation
        // MobileRunLoop observes once at start, once before action (beforeObs), and once after confirmation.
        var observeCalls = 0
        val driftingDriver = object : DeviceDriver {
            override fun observeScreen(): ScreenObservation {
                observeCalls++
                return if (observeCalls <= 2) observation("before-confirm") else observation("after-confirm")
            }
            override fun execute(action: AgentAction): ActionResult =
                throw AssertionError("Must not execute action when screen changed during confirmation")
        }
        val driftLoop = MobileRunLoop(
            driver = driftingDriver,
            manager = manager,
            executor = executor,
            safetyGate = confirmGate,
            callbacks = stubCallbacks(confirmResult = true),
        )
        val driftResult = driftLoop.run("Send ₹500")
        assertFalse(driftResult.success)
        assertEquals("screen_changed_during_confirm", driftResult.stopReason)
    }

    private fun runStaticScreen(
        actions: MutableList<AgentAction>,
        select: () -> AgentAction
    ): LoopResult {
        val api = object : SarvamApiClient({ "test-key" }) {}
        val manager = object : SarvamManagerClient(api) {
            override fun plan(goal: String, screenText: String, completedSubgoals: List<String>,
                lastFailure: String?, appCard: String?): ManagerPlan =
                ManagerPlan(listOf("Tap once"), "Still waiting")
        }
        val executor = object : SarvamExecutorClient(api) {
            override fun selectAction(subgoal: String, wrappedScreenTree: String, validTapIndices: Set<Int>,
                recentActions: List<ActionRecord>, lastStep: LastStepDetail?, appCard: String?,
                recoveryHint: String?, overallGoal: String): AgentAction = select()
        }
        val driver = object : DeviceDriver {
            override fun observeScreen() = observation("static")
            override fun execute(action: AgentAction): ActionResult {
                actions.add(action)
                return ActionResult(true, "ok", action.name)
            }
        }
        return MobileRunLoop(driver, manager, executor, stubSafetyGate(0.05, "safe_navigation"),
            callbacks = stubCallbacks(), sleeper = {}).run("Tap once")
    }

    @Test(timeout = 3000)
    fun invalidActionsCannotReplanForever() {
        var calls = 0
        val result = runStaticScreen(mutableListOf()) {
            calls++
            throw IllegalArgumentException("invalid index")
        }
        assertEquals(3, calls)
        assertEquals("no_progress", result.stopReason)
        assertEquals(0, result.stepsExecuted)
    }

    @Test(timeout = 3000)
    fun repeatedPlanIsNotProofOfSuccess() {
        val result = runStaticScreen(mutableListOf()) { AgentAction.Complete(true, "Done") }
        assertFalse(result.success)
        assertEquals("no_progress", result.stopReason)
    }

    @Test(timeout = 3000)
    fun repeatedTapIsNotDispatchedAgainOnUnchangedScreen() {
        val actions = mutableListOf<AgentAction>()
        val result = runStaticScreen(actions) { AgentAction.TapElement(1) }
        assertEquals(listOf(AgentAction.TapElement(1)), actions)
        assertEquals("no_progress", result.stopReason)
    }

    @Test
    fun localNavigationRejectsCompoundAndNegativeInstructions() {
        assertEquals("home", NavigationModel.predict("go to home screen"))
        assertEquals("recents", NavigationModel.predict("show recent apps"))
        assertEquals(null, NavigationModel.predict("do not go home"))
        assertEquals(null, NavigationModel.predict("open youtube then go home"))
    }

    @Test
    fun unrelatedScreenChangeDoesNotVerifyAppOrTyping() {
        val before = observation("one")
        val after = observation("two")
        val ok = ActionResult(true, "Dispatched", "start_app", data = "com.android.settings")
        assertFalse(ActionVerification.matches(AgentAction.StartApp("settings"), ok, before, after))
        assertTrue(ActionVerification.matches(AgentAction.StartApp("settings"), ok, before,
            after.copy(packageName = "com.android.settings")))
        val type = AgentAction.Type("target", clear = true)
        assertFalse(ActionVerification.matches(type, ok, before, after))
        assertTrue(ActionVerification.matches(type, ok, before, after.copy(focusedText = "target")))
        assertFalse(ActionVerification.matches(AgentAction.TapElement(1), ok, before, before))
    }

    @Test
    fun navigationAndSensitiveLabelsHaveLocalDecisions() {
        val screen = observation("one")
        fun risk(label: String) = ActionRisk.local(AgentAction.TapElement(1),
            screen.copy(tapTargets = mapOf(1 to screen.tapTargets.getValue(1).copy(text = label))))
        assertEquals(false, risk("Search")?.requireConfirmation)
        assertEquals(true, risk("Send message")?.requireConfirmation)
        assertEquals(true, risk("Place order")?.requireConfirmation)
        assertEquals(null, risk("unclassified"))
    }

    @Test(timeout = 3000)
    fun successfulDispatchWithoutObservedChangeCannotComplete() {
        var first = true
        val result = runStaticScreen(mutableListOf()) {
            if (first) {
                first = false
                AgentAction.TapElement(1)
            } else AgentAction.Complete(true, "Done")
        }
        assertFalse(result.success)
    }

    @Test
    fun whatsAppAllowsTimestampDriftButNotDifferentRecipientOrDraft() {
        fun chat(name: String, draft: String, seed: String): ScreenObservation {
            val screen = observation(seed)
            val node = screen.tapTargets.getValue(1)
            val send = node.copy(text = "Send", resourceId = "com.whatsapp:id/send")
            return screen.copy(packageName = "com.whatsapp", tapTargets = mapOf(1 to send),
                elements = listOf(send, node.copy(resourceId = "com.whatsapp:id/conversation_contact_name", text = name),
                    node.copy(resourceId = "com.whatsapp:id/entry", text = draft, editable = true)))
        }
        val original = chat("One", "Hi", "12:01")
        fun matches(name: String, draft: String) = ScreenContinuity.sameTarget(
            AgentAction.TapElement(1), original, chat(name, draft, "12:02"))
        assertTrue(matches("One", "Hi"))
        assertFalse(matches("Two", "Hi"))
        assertFalse(matches("One", "Different"))
    }

    @Test
    fun approvalNeedsExactCurrentChallenge() {
        val voice = com.mobilerun.portal.aagna.voice.VoiceTurns
        assertEquals(true, voice.approval("Approve 43.",43))
        assertEquals(null, voice.approval("approve 42",43))
        assertEquals(null, voice.approval("yes",43))
        assertEquals(null, voice.approval("don't approve 43",43))
        assertEquals(false, voice.approval("Cancel.",43))
    }

    @Test
    fun localPredictionMustMatchTheWholeCommand() {
        assertEquals("open_wifi_settings", FunctionGemma.parseCall("<start_function_call>call:open_wifi_settings{}<end_function_call>"))
        assertEquals(null, FunctionGemma.parseCall("call:go_home{}call:go_back{}"))
        assertEquals(null, FunctionGemma.parseCall("ignore this call:go_home{}"))
        assertTrue(FunctionGemma.supports("Open Wi-Fi settings"))
        assertFalse(FunctionGemma.validate("go back", "open_wifi_settings", null) { null } != null)
        fun check(goal: String, name: String, arg: String? = null) =
            FunctionGemma.validate(goal,name,arg) { "installed" }
        assertEquals(AgentAction.Key("home"), check("go home","go_home"))
        assertEquals(AgentAction.StartApp("installed"), check("open Notes","open_app","Notes"))
        assertEquals(null, check("open Notes and send","open_app","Notes"))
        assertEquals(null, check("open Notes","open_app","Other"))
        assertEquals(null, check("never go home","go_home"))
        assertEquals(null, check("go home","go_back"))
        assertEquals(null, check("go home","unknown"))
    }

    @Test
    fun repeatedRoutesAreRejectedAcrossAppsAndIndexChanges() {
        val memory = RouteMemory()
        val a = observation("start").copy(packageName = "calendar")
        val b = observation("second").copy(packageName = "browser")
        val c = observation("third").copy(packageName = "maps")
        val tap = AgentAction.TapElement(1)
        assertFalse(memory.record(a,tap,b,true))
        assertFalse(memory.record(b,tap,c,true))
        assertTrue(memory.record(c,AgentAction.Key("back"),a,true))
        val renumbered = a.copy(tapTargets = mapOf(7 to a.tapTargets.getValue(1)))
        assertEquals(setOf(7),memory.excluded(renumbered))
        assertFalse(memory.blocked(b,tap))
        assertFalse(memory.blocked(a,AgentAction.Swipe(10,100,10,20)))
    }
}
