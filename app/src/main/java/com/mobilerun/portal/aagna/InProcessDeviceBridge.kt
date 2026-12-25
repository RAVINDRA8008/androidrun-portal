package com.mobilerun.portal.aagna

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.mobilerun.portal.core.PaymentAppShield
import com.mobilerun.portal.input.MobilerunKeyboardIME
import com.mobilerun.portal.service.GestureController
import com.mobilerun.portal.service.MobilerunAccessibilityService
import java.security.MessageDigest

data class UiItem(
    val index: Int,
    val text: String,
    val className: String,
    val resourceId: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2

    fun toPromptLine(): String {
        val clean = text.replace("\n", " ").trim().take(72)
        val flags = buildString {
            if (clickable) append('C')
            if (editable) append('E')
        }.ifEmpty { "-" }
        val idShort = resourceId.substringAfterLast('/').take(24)
        return "[$index]|$flags|$clean|#$idShort|$left,$top,$right,$bottom"
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val activityName: String,
    val keyboardVisible: Boolean,
    val items: List<UiItem>,
    val screenHash: String,
    val protectedAppBlocked: Boolean = false
) {
    fun toCompactPrompt(maxItems: Int = 45): String =
        items.take(maxItems).joinToString("\n") { it.toPromptLine() }
}

/**
 * Direct in-process bridge to Mobilerun's REAL AccessibilityService, GestureController,
 * and MobilerunKeyboardIME inside the same APK — zero localhost HTTP, zero WebSocket,
 * zero auth token pairing, zero second app.
 */
object InProcessDeviceBridge {

    private val AD_KEYWORDS = listOf("sponsored", "visit advertiser", "promoted")

    fun isAccessibilityConnected(): Boolean = MobilerunAccessibilityService.getInstance() != null

    fun isKeyboardAvailable(): Boolean = MobilerunKeyboardIME.isAvailable()

    fun isKeyboardSelected(context: Context): Boolean = MobilerunKeyboardIME.isSelected(context)

    fun captureScreen(): ScreenSnapshot? {
        val svc = MobilerunAccessibilityService.getInstance() ?: return null
        val state = try {
            svc.getPhoneState()
        } catch (_: Exception) {
            return null
        }
        val pkg = state.packageName.orEmpty()
        val act = state.activityName.orEmpty()

        // Hard block on Indian UPI / banking apps — zero UI data captured.
        if (PaymentAppShield.isProtectedApp(pkg, act)) {
            return ScreenSnapshot(
                packageName = pkg,
                activityName = act,
                keyboardVisible = state.keyboardVisible,
                items = emptyList(),
                screenHash = "PROTECTED",
                protectedAppBlocked = true
            )
        }

        val rawElements = try {
            svc.getVisibleElements()
        } catch (_: Exception) {
            emptyList()
        }

        val items = mutableListOf<UiItem>()
        var idx = 0
        for (el in rawElements) {
            if (items.size >= 45) break
            val rect = el.rect
            if (rect.width() <= 0 || rect.height() <= 0) continue
            val node = el.nodeInfo
            val resId = try { node.viewIdResourceName.orEmpty() } catch (_: Exception) { "" }
            val isPassword = try { node.isPassword } catch (_: Exception) { false }
            val clickable = try { node.isClickable } catch (_: Exception) { false }
            val editable = try { node.isEditable } catch (_: Exception) { false }
            val desc = try { node.contentDescription?.toString().orEmpty() } catch (_: Exception) { "" }
            val rawText = if (isPassword) "[PWD_REDACTED]" else el.text.ifBlank { desc }
            val cleanText = rawText.replace("\n", " ").trim()

            // Skip sponsored ad labels (keep Skip buttons)
            val lower = cleanText.lowercase()
            if (lower != "skip" && !lower.startsWith("skip ") && AD_KEYWORDS.any { lower == it || lower.startsWith("$it ") }) {
                continue
            }
            if (cleanText.isEmpty() && !editable && !clickable) continue
            if (cleanText.isEmpty() && (rect.width() < 28 || rect.height() < 28)) continue

            items.add(
                UiItem(
                    index = idx++,
                    text = cleanText.take(90),
                    className = el.className.substringAfterLast('.'),
                    resourceId = resId,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                    clickable = clickable,
                    editable = editable
                )
            )
        }

        val digestInput = buildString {
            append(pkg).append('|').append(act).append('|')
            items.filter { it.top > 80 }.forEach {
                append(it.left / 16).append(',').append(it.top / 16).append(',').append(it.text.take(24)).append(';')
            }
        }
        val hash = sha256Short(digestInput)

        return ScreenSnapshot(
            packageName = pkg,
            activityName = act,
            keyboardVisible = state.keyboardVisible,
            items = items,
            screenHash = hash,
            protectedAppBlocked = false
        )
    }

    fun tap(x: Int, y: Int): Boolean = GestureController.tap(x, y)

    fun swipe(direction: String, screenWidth: Int = 1080, screenHeight: Int = 2400): Boolean {
        val cx = screenWidth / 2
        return when (direction.lowercase()) {
            "down" -> GestureController.swipe(cx, (screenHeight * 0.72).toInt(), cx, (screenHeight * 0.28).toInt(), 320)
            "up" -> GestureController.swipe(cx, (screenHeight * 0.30).toInt(), cx, (screenHeight * 0.72).toInt(), 320)
            "left" -> GestureController.swipe((screenWidth * 0.80).toInt(), screenHeight / 2, (screenWidth * 0.20).toInt(), screenHeight / 2, 280)
            "right" -> GestureController.swipe((screenWidth * 0.20).toInt(), screenHeight / 2, (screenWidth * 0.80).toInt(), screenHeight / 2, 280)
            else -> GestureController.swipe(cx, (screenHeight * 0.72).toInt(), cx, (screenHeight * 0.28).toInt(), 320)
        }
    }

    fun pressBack(): Boolean = GestureController.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = GestureController.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)

    /**
     * Uses Mobilerun's REAL MobilerunKeyboardIME directly in-process first,
     * falling back to Accessibility ACTION_SET_TEXT, then Clipboard + ACTION_PASTE.
     */
    fun typeText(context: Context, text: String, clearFirst: Boolean = true, pressEnter: Boolean = false): Pair<Boolean, String> {
        val ime = MobilerunKeyboardIME.getInstance()
        if (ime != null && ime.hasInputConnection()) {
            val typed = ime.inputText(text, clearFirst)
            if (typed) {
                if (pressEnter) {
                    try {
                        ime.sendKeyEventDirect(KeyEvent.KEYCODE_ENTER)
                    } catch (_: Exception) {}
                }
                return true to "Typed via Mobilerun Keyboard"
            }
        }

        // Fallback to focused Accessibility node
        val svc = MobilerunAccessibilityService.getInstance() ?: return false to "Accessibility not enabled"
        val focused = try { svc.getPhoneState().focusedElement } catch (_: Exception) { null }
        if (focused != null) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            var ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!ok) {
                try {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("aagna", text))
                    ok = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                } catch (_: Exception) {}
            }
            if (ok && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            return ok to (if (ok) "Typed via Accessibility fallback" else "Text input failed — enable Mobilerun Keyboard")
        }
        return false to "No focused input field — tap input first or enable Mobilerun Keyboard"
    }

    fun openApp(context: Context, pkgOrName: String): Pair<Boolean, String> {
        val pm = context.packageManager
        val q = pkgOrName.trim()
        val aliases = linkedMapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "yt" to "com.google.android.youtube",
            "district" to "com.application.zomato.district",
            "zomato" to "com.application.zomato",
            "swiggy" to "in.swiggy.android",
            "blinkit" to "com.grofers.customerapp",
            "zepto" to "com.zeptoconsumerapp",
            "uber" to "com.ubercab",
            "ola" to "com.olacabs.customer",
            "rapido" to "com.rapido.passenger",
            "maps" to "com.google.android.apps.maps",
            "spotify" to "com.spotify.music",
            "instagram" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "settings" to "com.android.settings"
        )
        val ql = q.lowercase()
        val targetPkg = when {
            q.contains('.') -> q
            aliases.containsKey(ql) -> aliases[ql]
            else -> aliases.entries.firstOrNull { ql.contains(it.key) }?.value
                ?: findInstalledPackageByLabel(context, ql)
        } ?: return false to "App not found: $pkgOrName"

        val launch = pm.getLaunchIntentForPackage(targetPkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false to "Cannot launch $targetPkg"

        return try {
            context.startActivity(launch)
            true to "Opened $targetPkg"
        } catch (e: Exception) {
            false to "Launch failed: ${e.message}"
        }
    }

    private fun findInstalledPackageByLabel(context: Context, queryLower: String): String? {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        // Exact label match first
        for (ri in apps) {
            val label = ri.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()
            if (label == queryLower) return ri.activityInfo.packageName
        }
        for (ri in apps) {
            val label = ri.loadLabel(pm)?.toString()?.trim()?.lowercase().orEmpty()
            if (label.contains(queryLower)) return ri.activityInfo.packageName
        }
        return null
    }

    private fun sha256Short(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }
}
