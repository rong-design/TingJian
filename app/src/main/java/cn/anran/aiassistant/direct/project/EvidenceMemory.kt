package cn.anran.aiassistant.direct.project

import cn.anran.aiassistant.direct.strategy.LiveEvidence
import cn.anran.aiassistant.direct.summary.SummaryCitation
import cn.anran.aiassistant.direct.summary.SummaryOutput
import java.math.BigDecimal
import java.time.ZoneId

internal enum class EvidenceState(val label: String) {
    PROPOSED("提议"), CONDITIONAL("附条件"), COMMITTED("承诺"), CONFIRMED("确认"),
    CHANGED("变更"), OPEN("待确认"), CANCELLED("取消"), SUPERSEDED("已替代"),
}

/**
 * Only the owner of verified, structured evidence may supply these dimensions.
 * Null means incomplete. An explicit "not applicable" is distinct from an unknown.
 * A shared participant, a topic or a model score cannot supply a subject or contract ID.
 */
internal data class EvidenceTerms(
    val subjectId: String, val metric: String, val counterpartyId: String,
    val specification: String, val quantity: String, val unit: String, val tax: String,
    val conditions: String, val period: String,
) {
    fun fixedDuration() = metric in setOf("免租期", "质保期", "保修期", "账期") &&
        unit in setOf("天", "个月", "月", "年") && subjectId.length >= 3 && counterpartyId.length >= 2 &&
        period.isNotBlank() && tax.isEmpty() && quantity.isEmpty()
    fun complete() = listOf(subjectId, metric, counterpartyId, specification, quantity, unit,
        tax, conditions, period).all { it.isNotBlank() }
}

/** One explicit assertion about a matter. Keep cancellation / invalidation heads in the input. */
internal data class EvidenceFact(
    val version: EvidenceVersion,
    val spokenAt: Long,
    val anchor: LiveEvidence,
    val state: EvidenceState,
    val terms: EvidenceTerms? = null,
    val amount: String? = null,
    val expiresAt: Long? = null,
    val fromSummary: Boolean = false,
    val literalTerm: String? = null,
) {
    companion object {
        fun fromCitation(version: EvidenceVersion, spokenAt: Long, citation: SummaryCitation,
                         state: EvidenceState): EvidenceFact? {
            if (version.recordingId != citation.recording || version.revision != citation.revision ||
                version.utteranceId != citation.source.substringBefore("#part:")) return null
            return EvidenceFact(version, spokenAt, LiveEvidence(citation.source, citation.revision, citation.quote),
                state, fromSummary = true)
        }

        private val decimal = Regex("[0-9]{1,18}(?:\\.[0-9]{1,8})?")
    }

    /** Never compare approximate transcriptions or infer an amount from unstructured model text. */
    fun measured(): BigDecimal? {
        val number = amount?.takeIf(decimal::matches) ?: return null
        val unit = terms?.takeIf { it.complete() || it.fixedDuration() &&
            listOf(it.subjectId, it.metric, it.counterpartyId, it.period).all { word -> word in anchor.quote } }?.unit ?: return null
        if (measureOffset(number, unit) < 0) return null
        return number.toBigDecimal()
    }

    /** Ignore digits inside a contract code. Two distinct matching positions remain ambiguous. */
    fun measureOffset(number: String, unit: String): Int {
        if (number.isBlank() || unit.isBlank()) return -1
        val quote = anchor.quote
        var offset = -1
        var start = quote.indexOf(number)
        while (start >= 0) {
            val end = start + number.length
            val suffix = quote.substring(end).trimStart()
            if (SummaryOutput.hasTokenBoundaries(quote, start, end) && suffix.startsWith(unit) &&
                suffix.substring(unit.length).trimStart().firstOrNull()?.let { it in "，。；、,;！!\n" } != false) {
                if (offset >= 0) return -1
                offset = start
            }
            start = quote.indexOf(number, start + 1)
        }
        return offset
    }
}

internal data class EvidenceEntry(val state: EvidenceState, val reference: EvidenceReference)

internal data class EvidenceReminderId(val current: EvidenceVersion, val previous: EvidenceVersion)
internal data class EvidenceReminder(val current: EvidenceEntry, val previous: EvidenceEntry,
                                     val reason: String = "条件有变化，建议核实", val validUntil: Long = Long.MAX_VALUE) {
    val id get() = EvidenceReminderId(current.reference.version, previous.reference.version)
    val crossProject get() = id.current.matter.projectId != id.previous.matter.projectId
    // Foreground reference only. No spoken output, task creation or inferred speaker assignment.
    val text get() = "本次${current.state.label}「${current.reference.quote}」。" +
        "此前${previous.state.label}「${previous.reference.quote}」。$reason。\n${previous.reference.sourceLabel}"
}

/** A fresh, local snapshot. Callers must re-check again before delivery or playback. */
internal data class EvidenceAccess(
    val generation: Long,
    val now: Long,
    val zone: ZoneId,
    val readableProjects: Set<String>,
    val reminderProjects: Set<String> = emptySet(),
    val crossProject: Boolean = false,
    val ignored: Set<EvidenceMatter> = emptySet(),
    val delivered: Map<EvidenceReminderId, Long> = emptyMap(),
    val cooldownMs: Long = 90_000,
    val visible: EvidenceReminderId? = null,
)

/**
 * Pure projection over an already scoped set of candidate matters. Only resolve their heads.
 * The local provider returns null if the source is missing, ambiguous, inaccessible, no longer
 * linked, incomplete, or not verifiable within the lookup budget. Never fetch network data here.
 */
internal class EvidenceMemory(
    private val access: EvidenceAccess,
    private val source: (EvidenceVersion) -> EvidenceSource?,
) {
    fun overview(projectId: String, facts: List<EvidenceFact>): List<EvidenceEntry> {
        if (projectId !in access.readableProjects) return emptyList()
        return heads(facts.filter { it.version.matter.projectId == projectId })
            .mapNotNull { entry(it, live = false) }
    }

    /** Fresh is a verified, current assertion. History excludes the active logical conversation. */
    fun compare(fresh: EvidenceFact, history: List<EvidenceFact>): EvidenceReminder? {
        val v = fresh.version
        val terms = fresh.terms ?: return null
        if (!enabled(v.matter) || fresh.state !in firm || access.cooldownMs < 0) return null
        val current = entry(fresh, live = true) ?: return null
        val end = fresh.spokenAt + (current.reference.endSample - current.reference.startSample) / 16
        if (access.now - end !in 0L until 90_000L) return null
        val value = fresh.measured()
        if (value == null && !fresh.anchoredTerm()) return null
        if (access.delivered.any { (id, time) -> (id != access.visible || id.current != v) && id.current.generation == v.generation &&
                id.current.matter == v.matter && (time > access.now ||
                time >= 0 && access.now - time < access.cooldownMs) }) return null

        val candidates = heads(history.filter {
            val m = it.version.matter
            it.version.logicalId != v.logicalId && enabled(m) &&
                (m == v.matter || (access.crossProject && m.projectId != v.matter.projectId))
        }).sortedBy { it.version.matter != v.matter }
        for (old in candidates) {
            // Match all explicit dimensions before looking up any other project's original words.
            if (old.spokenAt >= fresh.spokenAt || old.terms != terms) continue
            val reason = if (value != null) {
                if (old.state !in firm && old.state != EvidenceState.PROPOSED) continue
                val previousValue = old.measured() ?: continue
                if (value.compareTo(previousValue) == 0) return null
                "数值有变化，建议核实"
            } else {
                if (!old.anchoredTerm() || old.state !in firm && old.state != EvidenceState.OPEN) continue
                when {
                    old.state == EvidenceState.OPEN -> "此前仍待确认，建议核对是否已落实"
                    old.literalTerm == fresh.literalTerm && fresh.state != EvidenceState.CHANGED &&
                        fresh.terms.metric in setOf("安排", "预约", "排期", "交付安排", "会议安排", "付款安排") ->
                        "可能重复安排，请核对"
                    old.literalTerm == fresh.literalTerm -> return null
                    old.state == EvidenceState.COMMITTED -> "此前承诺的内容不同，建议核实"
                    else -> "条款有变化，建议核实"
                }
            }
            val previous = entry(old, live = false) ?: return null
            val reminder = EvidenceReminder(current, previous, reason, end + 90_000L)
            // Repeated turns and segmented audio cannot cause the same reference to interrupt twice.
            if (access.delivered.keys.any {
                    (it != access.visible || it != reminder.id) && it.previous.sameSource(old.version) && (it.current.sameSource(v) ||
                        it.current.generation == v.generation && it.current.logicalId == v.logicalId &&
                        it.current.matter == v.matter)
                }) return null
            return reminder
        }
        return null
    }

    private fun EvidenceFact.anchoredTerm(): Boolean {
        val scope = terms ?: return false
        val term = literalTerm ?: return false
        // No partial numeric quotes, relative dates or generic scope for non-price comparisons.
        if (amount != null || scope.unit.isNotEmpty() || scope.tax.isNotEmpty() ||
            scope.metric !in nonPrice || scope.subjectId.length < 3 || scope.counterpartyId.length < 2 ||
            scope.period.isBlank() || term.length < 2 || term !in anchor.quote ||
            relative.containsMatchIn(anchor.quote)) return false
        return listOf(scope.subjectId, scope.metric, scope.counterpartyId, scope.period).all { it in anchor.quote }
    }

    private fun EvidenceVersion.sameSource(other: EvidenceVersion) =
        generation == other.generation && logicalId == other.logicalId && recordingId == other.recordingId &&
        utteranceId == other.utteranceId && revision == other.revision

    private fun enabled(matter: EvidenceMatter) = matter.projectId in access.readableProjects &&
        matter.projectId in access.reminderProjects && matter !in access.ignored

    private fun entry(fact: EvidenceFact, live: Boolean): EvidenceEntry? {
        val v = fact.version
        if (v.generation != access.generation || v.generation < 0 || v.basisRevision < 0 || v.revision <= 0 ||
            v.matter.projectId.isBlank() || v.matter.matterId.isBlank() || v.logicalId.isBlank() ||
            v.recordingId.isBlank() || v.utteranceId.isBlank() || v.matter.projectId !in access.readableProjects ||
            fact.state == EvidenceState.SUPERSEDED || fact.spokenAt !in 1..access.now ||
            fact.expiresAt?.let { it <= access.now } == true) return null
        val valid = source(v)?.resolve(fact, access.zone, live) ?: return null
        return EvidenceEntry(fact.state, valid)
    }

    // Decide the head before validating it. A stale or expired update must never revive a prior decision.
    fun latest(facts: List<EvidenceFact>) = heads(facts)
    private fun heads(facts: List<EvidenceFact>): List<EvidenceFact> =
        facts.filter { it.version.generation == access.generation }.groupBy { it.version.matter }
            .values.mapNotNull { group ->
                val newest = group.maxOf { it.spokenAt }
                val tied = group.filter { it.spokenAt == newest }
                if (tied.distinctBy { it.version.recordingId to it.version.utteranceId }.size != 1)
                    return@mapNotNull null
                val revision = tied.maxOf { it.version.revision }
                val revised = tied.filter { it.version.revision == revision }
                val basis = revised.maxOf { it.version.basisRevision }
                revised.filter { it.version.basisRevision == basis }.distinct().singleOrNull()
            }.sortedByDescending { it.spokenAt }

    private companion object {
        val nonPrice = setOf("安排", "预约", "排期", "交付安排", "会议安排", "付款安排", "交货方式", "交付方式",
            "付款方式", "支付方式", "交付地点", "交货地点", "验收方式", "验收地点", "运输方式", "结算方式")
        val relative = Regex("昨天|今天|明天|后天|上周|下周|这周|本周|下月|本月|下次|近日|稍后|元|块钱|[%％]")
        val firm = setOf(EvidenceState.CONFIRMED, EvidenceState.COMMITTED, EvidenceState.CHANGED)
    }
}
