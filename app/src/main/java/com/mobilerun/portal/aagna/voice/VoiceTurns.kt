package com.mobilerun.portal.aagna.voice

object VoiceTurns {
    fun clean(text: String) = text.trim().lowercase().trimEnd('.', '?', '!').replace(Regex("\\s+"), " ")
    fun approval(text: String, code: Int): Boolean? = when (clean(text)) {
        "approve $code", "confirm $code" -> true
        "no", "deny", "cancel", "stop", "reject", "don't", "no thanks" -> false
        else -> null
    }
    fun isChat(text: String) = Regex("""^(hi|hello|hey|thanks|thank you|how are you|who are you|what is|what's|tell me a|explain|why|how do|who is|talk to me)\b""")
        .containsMatchIn(clean(text))
}
