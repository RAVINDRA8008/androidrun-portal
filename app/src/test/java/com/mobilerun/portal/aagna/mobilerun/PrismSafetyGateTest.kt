package com.mobilerun.portal.aagna.mobilerun

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PrismSafetyGateTest {

    private fun prismAnswers(
        irreversible: Double,
        injection: Double = 0.05,
        choice: String = "financial_or_upi",
        choiceProb: Double = irreversible,
        misleadingConfidence: Double? = null,
    ): JSONObject {
        val categoryObj = JSONObject()
            .put("choice", choice)
            .put(
                "probabilities",
                JSONObject()
                    .put("safe_navigation", (1.0 - choiceProb).coerceAtLeast(0.0))
                    .put(choice, choiceProb),
            )
        val irreversibleObj = JSONObject().put("noul", irreversible)
        if (misleadingConfidence != null) {
            irreversibleObj.put("confidence", misleadingConfidence)
            categoryObj.put("confidence", misleadingConfidence)
        }
        return JSONObject().put(
            "answers",
            JSONObject()
                .put("is_irreversible_or_financial", irreversibleObj)
                .put("contains_prompt_injection", JSONObject().put("noul", injection))
                .put("action_category", categoryObj),
        )
    }

    @Test
    fun buildRequestPayload_hasStateAndQuestionsAndForbidsUnsafeKeys() {
        val payload = PrismSafetyGate.buildRequestPayload(
            state = "App: Banking\nScreen: Transfer",
            actionSummary = "Tap Send ₹5000",
            context = "User asked to send money",
        )

        assertEquals("sarvam-prism", payload.getString("model"))
        assertTrue(payload.has("state"))
        assertTrue(payload.has("questions"))

        val questions = payload.getJSONObject("questions")
        assertTrue(questions.length() >= 2)

        val types = mutableSetOf<String>()
        val keys = questions.keys()
        while (keys.hasNext()) {
            types.add(questions.getJSONObject(keys.next()).optString("type"))
        }
        assertTrue("Expected 'noul' question in payload", types.contains("noul"))
        assertTrue("Expected 'choice' question in payload", types.contains("choice"))

        val actionCategory = questions.getJSONObject("action_category")
        assertTrue("Expected 'criteria' JSONObject on action_category", actionCategory.optJSONObject("criteria") != null)
        assertFalse("action_category must NOT use 'options'", actionCategory.has("options"))

        for (forbidden in PrismSafetyGate.FORBIDDEN_KEYS) {
            assertFalse("Payload must not contain forbidden key: $forbidden", payload.has(forbidden))
        }
    }

    @Test
    fun evaluateResponse_usesRawNoulAndChoiceProbabilitiesIgnoringMisleadingConfidence() {
        val response = prismAnswers(
            irreversible = 0.91,
            injection = 0.05,
            choice = "financial_or_upi",
            choiceProb = 0.91,
            misleadingConfidence = 0.05,
        )

        val decision = PrismSafetyGate.evaluateResponse(response, isIndic = false)
        assertTrue(decision.requireConfirmation)
        assertFalse(decision.failClosed)
        assertTrue(decision.riskScore >= 0.85)
    }

    @Test
    fun evaluateResponse_appliesIndicThreshold070AndEnglishThreshold085() {
        val borderlineResponse = prismAnswers(
            irreversible = 0.72,
            injection = 0.10,
            choice = "delete_or_reset",
            choiceProb = 0.72,
            misleadingConfidence = 0.10,
        )

        val indicDecision = PrismSafetyGate.evaluateResponse(borderlineResponse, isIndic = true)
        val englishDecision = PrismSafetyGate.evaluateResponse(borderlineResponse, isIndic = false)

        assertTrue("Score 0.72 must confirm for Indic (threshold 0.70)", indicDecision.requireConfirmation)
        assertFalse("Score 0.72 must NOT confirm for English (threshold 0.85)", englishDecision.requireConfirmation)

        val highEnglishResponse = prismAnswers(
            irreversible = 0.88,
            injection = 0.10,
            choice = "delete_or_reset",
            choiceProb = 0.88,
        )
        val englishHighDecision = PrismSafetyGate.evaluateResponse(highEnglishResponse, isIndic = false)
        assertTrue("Score 0.88 must confirm for English (threshold 0.85)", englishHighDecision.requireConfirmation)
    }

    @Test
    fun evaluateResponse_malformedOrMissingFailsClosed() {
        val emptyDecision = PrismSafetyGate.evaluateResponse(JSONObject(), isIndic = false)
        assertTrue(emptyDecision.requireConfirmation)
        assertTrue(emptyDecision.failClosed)

        val missingProbDecision = PrismSafetyGate.evaluateResponse(
            JSONObject().put(
                "answers",
                JSONObject()
                    .put("is_irreversible_or_financial", 0.1)
                    .put("contains_prompt_injection", 0.1)
                    .put("action_category", JSONObject().put("choice", "financial_or_upi")),
            ),
            isIndic = true,
        )
        assertTrue(missingProbDecision.requireConfirmation)
        assertTrue(missingProbDecision.failClosed)
    }

    @Test
    fun check_failsClosedWhenApiThrowsIoException() {
        val failingApi = object : SarvamApiClient(apiKeyProvider = { "test-key" }) {
            override fun postSystemOne(payload: JSONObject, timeoutMs: Long): JSONObject {
                throw IOException("timeout")
            }
        }
        val failingGate = PrismSafetyGate(apiClient = failingApi)

        val decision = failingGate.check(
            state = "App: Wallet",
            actionSummary = "Tap Pay",
            context = "Pay bill",
            isIndic = false,
        )

        assertTrue(decision.requireConfirmation)
        assertTrue(decision.failClosed)
    }

    @Test
    fun verifyFingerprintUnchanged_checksExactMatch() {
        assertTrue(PrismSafetyGate.verifyFingerprintUnchanged("abc123", "abc123"))
        assertFalse(PrismSafetyGate.verifyFingerprintUnchanged("abc123", "xyz789"))
    }

    @Test
    fun containsIndicScript_detectsTeluguAndHindiOnly() {
        assertTrue(PrismSafetyGate.containsIndicScript("డబ్బు పంపండి"))
        assertTrue(PrismSafetyGate.containsIndicScript("पैसे भेजो"))
        assertFalse(PrismSafetyGate.containsIndicScript("Send money to Ravi"))
        assertFalse(PrismSafetyGate.containsIndicScript(""))
    }
}
