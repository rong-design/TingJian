package cn.anran.aiassistant.direct.cloud

/** Used under DirectSpeech's lock. A route change restores the budget but preserves the delay. */
internal class SpeechReconnectPolicy {
    private var failures = 0
    private var retryAt = 0L
    private var blocked = false
    val exhausted: Boolean get() = failures >= MAX_FAILURES

    fun reset() {
        failures = 0
        retryAt = 0
        blocked = false
    }

    fun canRetry(now: Long): Boolean = !blocked && !exhausted && now >= retryAt

    fun failed(now: Long, retryable: Boolean) {
        if (!retryable) {
            blocked = true
            return
        }
        failures = (failures + 1).coerceAtMost(MAX_FAILURES)
        retryAt = now + (1_000L shl (failures - 1))
    }

    fun networkValidated() {
        failures = 0
    }

    fun audioConfirmed(spanSamples: Long) {
        if (spanSamples >= 480_000) failures = 0
    }

    private companion object {
        const val MAX_FAILURES = 5
    }
}
