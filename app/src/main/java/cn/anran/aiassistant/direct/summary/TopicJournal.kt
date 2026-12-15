package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalMetaData

/** Live recordings only. A seal and its intent commit together. The request receipt is separate. */
internal class TopicJournal(private val meta: LocalMetaData, generation: Long) {
    private val prefix = "topic-intent:$generation:"
    private val end = "topic-intent:$generation;"

    fun seal(logical: String, recording: String, eligible: Boolean) {
        if (eligible) meta.put(LocalMeta(prefix + logical, "pending:$recording"))
        else remove(logical)
    }

    fun pending(logical: String): String? =
        meta.value(prefix + logical)?.takeIf { it.startsWith("pending:") }

    // File workers also process gaps in live audio. A tokenless wakeup is valid only for imports.
    fun permits(logical: String, token: String?, reasons: () -> List<String?>): Boolean {
        if (token != null) return pending(logical) == token
        val parts = reasons()
        return parts.isNotEmpty() && parts.all { it == cn.anran.aiassistant.direct.capture.AudioImportRepository.IMPORTED }
    }

    fun page(after: String): List<String> =
        meta.pendingOperationalIntents(prefix, end, prefix + after).map { it.removePrefix(prefix) }

    fun remove(logical: String) = meta.remove(prefix + logical)

    /** Call inside a transaction. An earlier segment must never retire its successor. */
    fun complete(logical: String, token: String) {
        if (pending(logical) == token) remove(logical)
    }
}
