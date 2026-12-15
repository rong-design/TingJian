package cn.anran.aiassistant.direct.identity

/** A signal marks a recording dirty. The database, not this queue, owns individual revisions. */
internal class StreamReviewQueue<K : Any> {
    enum class Action { START, QUEUED, OVERFLOW }
    private val pending = linkedSetOf<K>()
    private val cursors = LinkedHashMap<K,Long>(16,.75f,true)
    private var running = false

    @Synchronized fun signal(key: K): Action {
        if (pending.size >= 8 && key !in pending) return Action.OVERFLOW
        pending.add(key)
        if (running) return Action.QUEUED
        running = true
        return Action.START
    }

    @Synchronized fun take(): Pair<K,Long>? {
        val key = pending.firstOrNull() ?: run { running = false; return null }
        pending.remove(key)
        return key to (cursors[key] ?: 0L)
    }

    @Synchronized fun advance(key: K, sequence: Long, complete: Boolean) {
        cursors[key] = sequence
        while (cursors.size > 12) cursors.remove(cursors.keys.first())
        if (!complete) pending.add(key)
    }
}
