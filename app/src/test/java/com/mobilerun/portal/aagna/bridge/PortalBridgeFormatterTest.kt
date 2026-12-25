package com.mobilerun.portal.aagna.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalBridgeFormatterTest {

    private fun element(
        index: Int,
        className: String = "android.widget.TextView",
        resourceId: String = "",
        text: String = "",
        contentDescription: String = "",
        packageName: String = "com.example.app",
        left: Int = 0,
        top: Int = 0,
        right: Int = 200,
        bottom: Int = 80,
        clickable: Boolean = false,
        clickableIndex: Int = -1,
        editable: Boolean = false,
        isPassword: Boolean = false,
    ): RawElementSnapshot = RawElementSnapshot(
        index = index,
        className = className,
        resourceId = resourceId,
        text = text,
        contentDescription = contentDescription,
        packageName = packageName,
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        clickable = clickable,
        clickableIndex = clickableIndex,
        editable = editable,
        isPassword = isPassword,
    )

    @Test
    fun filterElements_excludesSelfPackageAndSelfResourceIdPrefix() {
        val raw = listOf(
            element(
                index = 0,
                packageName = "com.mobilerun.portal",
                resourceId = "com.example.app:id/overlay",
                text = "Overlay",
                clickable = true,
            ),
            element(
                index = 1,
                packageName = "com.example.app",
                resourceId = "com.mobilerun.portal:id/floating_button",
                text = "Portal Button",
                clickable = true,
            ),
            element(
                index = 2,
                packageName = "com.example.app",
                resourceId = "com.example.app:id/submit",
                text = "Submit",
                clickable = true,
            ),
        )

        val filtered = PortalBridgeFormatter.filterElements(raw, selfPackageName = "com.mobilerun.portal")

        assertEquals(1, filtered.size)
        assertEquals("Submit", filtered[0].text)
    }

    @Test
    fun filterElements_stripsGboardNodesByPrefixAndPackage() {
        val raw = listOf(
            element(
                index = 0,
                packageName = "com.google.android.inputmethod.latin",
                resourceId = "other:id/key_a",
                text = "a",
                clickable = true,
            ),
            element(
                index = 1,
                packageName = "com.example.app",
                resourceId = "${PortalBridgeFormatter.GBOARD_ID_PREFIX}key_pos_0_0",
                text = "q",
                clickable = true,
            ),
            element(
                index = 2,
                packageName = "com.example.app",
                resourceId = "com.example.app:id/search_input",
                text = "Search",
                clickable = true,
                editable = true,
            ),
        )

        val filtered = PortalBridgeFormatter.filterElements(raw, selfPackageName = "com.mobilerun.portal")

        assertEquals("com.google.android.inputmethod.latin:id/", PortalBridgeFormatter.GBOARD_ID_PREFIX)
        assertEquals(1, filtered.size)
        assertEquals("Search", filtered[0].text)
    }

    @Test
    fun buildTapTargets_assignsSequentialIndicesOnlyToTappableElements() {
        val elements = listOf(
            element(index = 0, text = "Header", clickable = false, clickableIndex = -1),
            element(index = 1, text = "Open", clickable = true, clickableIndex = 0),
            element(index = 2, text = "Divider", clickable = false, clickableIndex = -1),
            element(index = 3, text = "Input", clickable = true, clickableIndex = 1, editable = true),
            element(index = 4, text = "Unindexed", clickable = true, clickableIndex = -1),
            element(index = 5, text = "Footer", clickable = false, clickableIndex = -1),
        )

        val targets = PortalBridgeFormatter.buildTapTargets(elements)

        assertEquals(2, targets.size)
        assertEquals("Open", targets[1]?.text)
        assertEquals("Input", targets[2]?.text)
        assertNull(targets[3])
        assertTrue(targets.values.none { it.text == "Header" || it.text == "Divider" || it.text == "Unindexed" || it.text == "Footer" })
    }

    @Test
    fun formatPhoneState_rendersExactHeaderAndPrefixesMatchingTapTargets() {
        val elements = listOf(
            element(index = 0, text = "Settings", clickable = false, clickableIndex = -1),
            element(
                index = 1,
                className = "android.widget.Button",
                text = "Wi-Fi",
                clickable = true,
                clickableIndex = 0,
                left = 0,
                top = 100,
                right = 1080,
                bottom = 220,
            ),
            element(
                index = 2,
                className = "android.widget.Button",
                text = "Bluetooth",
                clickable = true,
                clickableIndex = 1,
                left = 0,
                top = 220,
                right = 1080,
                bottom = 340,
            ),
        )
        val targets = PortalBridgeFormatter.buildTapTargets(elements)

        val visibleState = PortalBridgeFormatter.formatPhoneState(
            appName = "Settings App",
            packageName = "com.android.settings",
            keyboardVisible = true,
            focusedText = "Search settings",
            elements = elements,
            tapTargets = targets,
            textSanitizer = { text, _ -> text },
        )

        assertTrue(visibleState.contains("**Current Phone State:**"))
        assertTrue(visibleState.contains("• **App:** Settings App (com.android.settings)"))
        assertTrue(visibleState.contains("• **Keyboard:** Visible"))
        assertTrue(visibleState.contains("• **Focused Element:** 'Search settings'"))
        assertTrue(visibleState.contains("Current Clickable UI elements:"))
        assertTrue(visibleState.lines().any { it.trimStart().startsWith("- ") && it.contains("Settings") })
        assertTrue(visibleState.lines().any { it.trimStart().startsWith("1.") && it.contains("Wi-Fi") })
        assertTrue(visibleState.lines().any { it.trimStart().startsWith("2.") && it.contains("Bluetooth") })

        val hiddenState = PortalBridgeFormatter.formatPhoneState(
            appName = "Settings App",
            packageName = "com.android.settings",
            keyboardVisible = false,
            focusedText = "",
            elements = elements,
            tapTargets = targets,
            textSanitizer = { text, _ -> text },
        )
        assertTrue(hiddenState.contains("• **Keyboard:** Hidden"))
    }

    @Test
    fun formatPhoneState_passesPasswordElementThroughTextSanitizerWithIsPasswordTrue() {
        val observedCalls = mutableListOf<Pair<String, Boolean>>()
        val elements = listOf(
            element(
                index = 0,
                className = "android.widget.EditText",
                text = "super-secret-value",
                clickable = true,
                editable = true,
                isPassword = true,
            ),
        )
        val targets = PortalBridgeFormatter.buildTapTargets(elements)

        val formatted = PortalBridgeFormatter.formatPhoneState(
            appName = "Bank",
            packageName = "com.example.bank",
            keyboardVisible = true,
            focusedText = "Password",
            elements = elements,
            tapTargets = targets,
            textSanitizer = { text, isPassword ->
                observedCalls.add(text to isPassword)
                if (isPassword) PrivacyFirewall.REDACTED_PWD else text
            },
        )

        assertTrue(observedCalls.any { (t, isPwd) -> t == "super-secret-value" && isPwd })
        assertFalse(formatted.contains("super-secret-value"))
        assertTrue(formatted.contains(PrivacyFirewall.REDACTED_PWD))
    }

    @Test
    fun computeFingerprint_isOrderIndependentAndSensitiveToChanges() {
        val a = element(index = 0, text = "Login", resourceId = "id/login", clickable = true)
        val b = element(index = 1, text = "Cancel", resourceId = "id/cancel", clickable = true)

        val fp1 = PortalBridgeFormatter.computeFingerprint(
            packageName = "com.example.app",
            activityName = "MainActivity",
            elements = listOf(a, b),
        )
        val fp2 = PortalBridgeFormatter.computeFingerprint(
            packageName = "com.example.app",
            activityName = "MainActivity",
            elements = listOf(b, a),
        )
        val fpDifferentText = PortalBridgeFormatter.computeFingerprint(
            packageName = "com.example.app",
            activityName = "MainActivity",
            elements = listOf(a.copy(text = "Sign In"), b),
        )
        val fpDifferentPackage = PortalBridgeFormatter.computeFingerprint(
            packageName = "com.other.app",
            activityName = "MainActivity",
            elements = listOf(a, b),
        )

        assertEquals(fp1.digest, fp2.digest)
        assertNotEquals(fp1.digest, fpDifferentText.digest)
        assertNotEquals(fp1.digest, fpDifferentPackage.digest)
    }

    @Test
    fun validateDeepLink_acceptsAllowedSchemesAndRejectsUnsafeInputs() {
        // Accepted
        assertTrue(PortalBridgeFormatter.validateDeepLink("https://example.com/path"))
        assertTrue(PortalBridgeFormatter.validateDeepLink("http://example.com"))
        assertTrue(PortalBridgeFormatter.validateDeepLink("geo:17.385,78.4867"))
        assertTrue(PortalBridgeFormatter.validateDeepLink("tel:+919876543210"))

        // Rejected
        assertFalse(PortalBridgeFormatter.validateDeepLink("https://user:pass@example.com"))
        assertFalse(PortalBridgeFormatter.validateDeepLink("javascript:alert(1)"))
        assertFalse(PortalBridgeFormatter.validateDeepLink("file:///etc/passwd"))
        assertFalse(PortalBridgeFormatter.validateDeepLink("content://settings"))
        assertFalse(PortalBridgeFormatter.validateDeepLink("intent://foo"))
        assertFalse(PortalBridgeFormatter.validateDeepLink(""))
        assertFalse(PortalBridgeFormatter.validateDeepLink("   "))
        assertFalse(PortalBridgeFormatter.validateDeepLink("https://example.com/path\nmalicious"))
        assertFalse(PortalBridgeFormatter.validateDeepLink("https://example.com/path\rmalicious"))
    }
}
