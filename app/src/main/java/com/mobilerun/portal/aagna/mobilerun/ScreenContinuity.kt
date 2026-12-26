package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.*

object ScreenContinuity {
    private val headerIds = setOf("conversation_contact_name", "conversation_contact", "contact_name", "conversation_title")
    private val draftIds = setOf("entry", "message_entry", "input")
    private fun RawElementSnapshot.id() = resourceId.substringAfterLast('/')
    private fun ScreenObservation.labels(ids: Set<String>) = elements.filter { it.id() in ids }
        .map { it.displayLabel.trim() }.filter(String::isNotBlank).distinct()

    fun sameTarget(action: AgentAction, before: ScreenObservation, now: ScreenObservation): Boolean {
        if (now.blockedBySecureScreen || before.packageName != now.packageName ||
            before.activityName != now.activityName) return false
        val old = ActionRisk.target(action, before)
        val new = ActionRisk.target(action, now)
        if (action is AgentAction.TapElement && (old == null || new == null)) return false
        if (!ActionVerification.changed(before, now) && old == new) return true
        if (before.packageName.isBlank() || before.elements.any { it.isPassword } ||
            now.elements.any { it.isPassword }) return false
        if (action !is AgentAction.TapElement && action !is AgentAction.Type) return false
        val header = before.labels(headerIds)
        if (header.size != 1 || header != now.labels(headerIds)) return false
        if (before.labels(draftIds) != now.labels(draftIds) || before.focusedText != now.focusedText) return false
        if (action is AgentAction.Type) {
            return before.keyboardVisible == now.keyboardVisible &&
                now.elements.count { it.editable && it.id() in draftIds && !it.isPassword } == 1
        }
        if (old == null || new == null || new.id() !in draftIds + "send") return false
        if (new.id() == "send" && now.labels(draftIds).size != 1) return false
        return old.resourceId == new.resourceId && old.displayLabel == new.displayLabel &&
            old.className == new.className && old.packageName == new.packageName &&
            now.tapTargets.values.count { it.resourceId == new.resourceId } == 1
    }
}
