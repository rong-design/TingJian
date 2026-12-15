package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.data.AnalysisRun
import cn.anran.aiassistant.direct.data.RuleAlert
import cn.anran.aiassistant.direct.data.Utterance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

/** Screen-only. No database, task, audio, notification, timeline, export or future prompt receives this text. */
internal object LibraryCitations {
    const val PREFIX = "library-check:"
    data class Visible(val alert: RuleAlert, val visibility: Long, val runId: String, val personRevision: Long)
    private val current = MutableStateFlow<Visible?>(null)
    val display = current.asStateFlow()
    private val last = linkedMapOf<String, Long>()
    private var next = 0L

    @Synchronized fun clear() { current.value = null; last.clear(); next = 0L }
    @Synchronized fun dismiss(id: String) { if (current.value?.alert?.id == id) current.value = null }

    @Synchronized fun show(check: LibraryHints.Check, run: AnalysisRun, logicalId: String, visibility: Long,
                           personRevision: Long, now: Long, expires: Long, elapsed: Long, allowed: () -> Boolean): String? {
        if (now >= expires || elapsed < next || visibility != LibraryAccess.visibility.value || !allowed()) return null
        val key = MessageDigest.getInstance("SHA-256").digest((run.generation.toString() + "\t" + logicalId + "\t" + check.key).toByteArray())
            .joinToString("") { "%02x".format(it) }
        last.entries.removeAll { it.value <= elapsed }
        if (key in last) return null
        if (last.size >= 64) last.remove(last.keys.first())
        last[key] = elapsed + 15 * 60_000L
        next = elapsed + 90_000L
        val id = PREFIX + run.id
        val alert = RuleAlert(id, run.recordingId, logicalId, check.source.id.substringBefore("#part:"),
            check.source.revision, key, check.text, check.quote, "NORMAL", "TEXT", now, expires,
            "ACTIVE", "AI_PROPOSAL", 1, run.configRevision, run.generation)
        current.value = Visible(alert, visibility, run.id, personRevision)
        return id
    }

    fun read(value: Visible?, visibility: Long, generation: Long, logicalId: String?, revision: Long,
             personRevision: Long, runs: List<AnalysisRun>, rows: Map<String, Utterance>, now: Long): RuleAlert? {
        if (value == null || visibility != value.visibility || personRevision != value.personRevision) return null
        val item = value.alert
        if (item.generation != generation || item.logicalId != logicalId || item.configRevision != revision ||
            now >= item.expiresAt || runs.none { it.id == value.runId && it.state == "COMPLETE" }) return null
        val row = rows[item.sourceId] ?: return null
        return item.takeIf { row.final && !row.hidden && row.recordingId == item.recordingId &&
            row.revision == item.sourceRevision && row.displayText.contains(item.evidence) }
    }
}
