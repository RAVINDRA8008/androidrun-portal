package com.mobilerun.portal.aagna.mobilerun

import com.mobilerun.portal.aagna.bridge.*

/** Per-run history. Never persist UI content, drafts or credentials. */
class RouteMemory {
    private data class Edge(val from: String, val choice: String, val to: String)
    private val path = mutableListOf<Edge>()
    private val avoid = mutableMapOf<String,MutableSet<String>>()
    private fun key(node: RawElementSnapshot) = listOf(node.resourceId, node.className,
        node.displayLabel.trim().lowercase().replace(Regex("""\b\d{1,2}:\d{2}\b"""), "#"),
        node.centerX / 96, node.centerY / 96).joinToString("|")
    private fun page(s: ScreenObservation): String {
        val anchors = s.tapTargets.values.map(::key).sorted()
        return listOf(s.packageName,s.activityName,s.keyboardVisible,s.focusedText,
            if (anchors.size < 3) s.fingerprint.digest else anchors.joinToString()).joinToString("|")
    }
    private fun choice(s: ScreenObservation, action: AgentAction) =
        ActionRisk.target(action,s)?.let(::key) ?: action.toString()

    fun blocked(s: ScreenObservation, action: AgentAction) =
        avoid[page(s)]?.contains(choice(s,action)) == true

    fun excluded(s: ScreenObservation): Set<Int> {
        val blocked = avoid[page(s)] ?: return emptySet()
        return s.tapTargets.filterValues { key(it) in blocked }.keys
    }

    fun record(before: ScreenObservation, action: AgentAction, after: ScreenObservation, success: Boolean): Boolean {
        if (action is AgentAction.ListApps || action is AgentAction.Wait) return false
        val edge = Edge(page(before),choice(before,action),page(after))
        if (!success) avoid.getOrPut(edge.from) { mutableSetOf() }.add(edge.choice)
        val loop = path.indexOfLast { it.from == edge.to && it.from != edge.from }
        if (loop >= 0) {
            val exit = path[loop]
            avoid.getOrPut(exit.from) { mutableSetOf() }.add(exit.choice)
            path.subList(loop,path.size).clear()
            return true
        }
        path.add(edge)
        return false
    }
}
