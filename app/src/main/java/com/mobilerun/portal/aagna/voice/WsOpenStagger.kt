package com.mobilerun.portal.aagna.voice

object WsOpenStagger {

    const val MIN_GAP_MS = 300L

    private val lock = Any()

    @Volatile
    private var hasOpened = false

    @Volatile
    private var lastOpenAtMs: Long = 0L

    fun acquireSlot(
        minGapMs: Long = MIN_GAP_MS,
        nowMs: () -> Long = System::currentTimeMillis,
        sleeper: (Long) -> Unit = Thread::sleep
    ) {
        synchronized(lock) {
            val now = nowMs()
            val waitMs = if (hasOpened) {
                val elapsed = now - lastOpenAtMs
                if (elapsed < minGapMs) minGapMs - elapsed else 0L
            } else {
                0L
            }
            if (waitMs > 0L) {
                sleeper(waitMs)
            }
            hasOpened = true
            lastOpenAtMs = now + waitMs
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            hasOpened = false
            lastOpenAtMs = 0L
        }
    }
}
