package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.FileJobTurn
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Scheduling metadata is local only. It never grants permission or changes a submission receipt. */
internal object FileQueuePolicy {
    enum class Outcome { ADVANCED, POLL, RETRY, FOREGROUND }
    const val MAX_DELAY_MS = 300_000L
    private const val FOREGROUND_CHECK_MS = 30_000L
    private const val PREVIOUS_TURN = "file-queue-last-turn"
    private val serial = Mutex()

    // Both new wakes and any remaining old WorkManager chain use the same critical section.
    // Acquire before entering the synchronous maintenance gate. Never suspend while holding it.
    suspend fun <T> serialized(block: () -> T): T = serial.withLock { block() }

    fun preferRetry(store: LocalStore) = store.maintenance().value(PREVIOUS_TURN) == "FIRST"

    private fun key(job: CloudJob) = "file-retry:" + job.id
    private fun scope(job: CloudJob) = "/${job.generation}/${job.state}"

    fun retryAt(store: LocalStore, job: CloudJob, now: Long): Long? =
        retryAt(store.maintenance().value(key(job)), job, now)

    internal fun retryAt(value: String?, job: CloudJob, now: Long): Long? =
        value?.takeIf { it.endsWith(scope(job)) }?.substringBefore(':')?.toLongOrNull()
            ?.takeIf { it > now && it <= now + MAX_DELAY_MS }

    // The prefix also sorts numerically in SpeechData.nextJob. Bound clock rollback in both readers.
    internal fun nextReceipt(job: CloudJob, previous: String?, outcome: Outcome, now: Long): String? {
        val limit = when (outcome) {
            Outcome.POLL -> 60_000L
            Outcome.RETRY -> MAX_DELAY_MS
            Outcome.ADVANCED, Outcome.FOREGROUND -> return null
        }
        val priorDelay = previous?.takeIf { it.endsWith(scope(job)) }
            ?.substringBefore('/')?.substringAfter(':')?.toLongOrNull()?.coerceIn(0, MAX_DELAY_MS) ?: 0L
        val delay = (priorDelay * 2).coerceIn(10_000L, limit)
        return "${now + delay}:$delay${scope(job)}"
    }

    fun finish(store: LocalStore, turn: FileJobTurn, outcome: Outcome, now: Long) {
        store.runInTransaction {
            val meta = store.maintenance()
            val key = key(turn.job)
            val current = store.speech().job(turn.job.id)
            val value = current?.takeIf { it.generation == turn.job.generation }
                ?.let { nextReceipt(it, meta.value(key), outcome, now) }
            if (value == null) meta.remove(key) else meta.put(LocalMeta(key, value))
            meta.put(LocalMeta(PREVIOUS_TURN, if (turn.retryAt == 0L) "FIRST" else "RETRY"))
        }
    }

    /** Recheck a conversation that is still occupying the microphone without delaying due queries. */
    fun wakeDelay(now: Long, permitted: FileJobTurn?, foregroundBlocked: Boolean): Long? {
        val delay = permitted?.let { (it.retryAt - now).coerceAtLeast(0L) }
        return if (foregroundBlocked) minOf(delay ?: FOREGROUND_CHECK_MS, FOREGROUND_CHECK_MS) else delay
    }
}
