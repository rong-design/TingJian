package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.*
import org.json.JSONArray

/** Match each rejected name directly to an independent earlier turn. Never chain similarities. */
internal object StreamAnonymousEvidence {
    internal data class Reference(val row: String, val stamp: String, val end: Long,
                                 val probes: List<ShortVoiceReviewPolicy.Embedding>)
    private data class Scope(val recording: String, val source: String, val permit: Long, val epoch: Long, val generation: Long)
    internal class Roots {
        private val turns = linkedMapOf<String,Reference>()
        fun clear() = turns.clear()
        fun forget(row: String) { turns.remove(row) }

        fun matchOrRemember(reference: Reference, start: Long): Reference? {
            // A new revision replaces all acoustic evidence for the same utterance.
            turns.remove(reference.row)
            val eligible = turns.values.filter { it.end <= start && matches(it.probes,reference.probes) }
            if (eligible.isEmpty()) {
                if (turns.size == 12) turns.remove(turns.keys.first())
                turns[reference.row] = reference
            }
            return eligible.singleOrNull()
        }
    }
    private val references = Roots()
    private var current: Scope? = null
    private val expiryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var expiry: Job? = null
    private var ticket = 0L
    private const val MIN_ERES_SIMILARITY = .50
    private const val MIN_CAMP_SIMILARITY = .45

    internal fun matches(a: List<ShortVoiceReviewPolicy.Embedding>, b: List<ShortVoiceReviewPolicy.Embedding>): Boolean {
        return a.isNotEmpty() && b.isNotEmpty() && a.all { x -> b.all { y ->
            StreamVoiceReviewPolicy.cosine(x.eres,y.eres) >= MIN_ERES_SIMILARITY &&
                StreamVoiceReviewPolicy.cosine(x.camp,y.camp) >= MIN_CAMP_SIMILARITY
        } }
    }

    @Synchronized fun clear() {
        references.clear()
        current = null
        ticket++
        expiry?.cancel()
        expiry = null
    }

    private fun scopeOf(claim: StreamVoiceReview.Claim) =
        Scope(claim.row.recordingId,claim.targetStamp,claim.permit,claim.epoch,claim.assignment.generation)

    @Synchronized fun forget(claim: StreamVoiceReview.Claim) {
        if (current == scopeOf(claim)) references.forget(claim.row.id)
    }

    @Synchronized fun observe(claim: StreamVoiceReview.Claim, probes: List<ShortVoiceReviewPolicy.Embedding>, store: LocalStore) {
        val row = claim.row
        if (!FileVoiceScope.shared.allows(claim.permit) || OperationGate.busy || OperationGate.epoch.get() != claim.epoch) return
        val scope = scopeOf(claim)
        if (row.endSample-row.startSample < 32_000 || !matches(probes,probes)) {
            if (current == scope) references.forget(row.id)
            return
        }
        if (current != scope) { clear(); current = scope }
        val id = ++ticket
        expiry?.cancel()
        expiry = expiryScope.launch { delay(120_000); synchronized(this@StreamAnonymousEvidence) { if (ticket == id) clear() } }
        val root = references.matchOrRemember(Reference(row.id,claim.stamp,row.endSample,probes),row.startSample) ?: return
        val value = JSONArray().put(claim.stamp).put(root.row).put(root.stamp)
        store.maintenance().put(LocalMeta(linkKey(claim),value.toString()))
    }

    private fun linkKey(claim: StreamVoiceReview.Claim) =
        StreamVoiceReview.prefix(claim.recording.id,claim.assignment.generation) + "anonymous:" + claim.row.id

    fun project(store: LocalStore, rejected: List<StreamVoiceReview.Claim>, base: Map<String,HistorySpeakerDecision>,
                blocked: Set<String>, breaks: Map<String,List<SampleRange>>): Map<String,HistorySpeakerDecision> {
        val eligible = rejected.filter { claim ->
            val decision = base[claim.row.id]
            decision?.speaker is ConversationSpeaker.Isolated && !decision.containsOverlap && !decision.withheldByLocalReview &&
                claim.row.id !in blocked && claim.row.endSample-claim.row.startSample >= 32000
        }
        if (eligible.size < 2) return base
        val links = eligible.map(::linkKey).chunked(400).flatMap(store.maintenance()::values).associate { it.id to it.value }
        return projectLinks(eligible,base,breaks,links)
    }

    internal fun projectLinks(eligible: List<StreamVoiceReview.Claim>,base: Map<String,HistorySpeakerDecision>,
                              breaks: Map<String,List<SampleRange>>,links: Map<String,String>): Map<String,HistorySpeakerDecision> {
        val byId = eligible.associateBy { it.row.id }
        val groups = linkedMapOf<String,MutableList<String>>()
        for (claim in eligible.sortedBy { it.row.startSample }) {
            val raw = links[linkKey(claim)] ?: continue
            val link = runCatching { JSONArray(raw) }.getOrNull() ?: continue
            if (link.length() != 3 || link.optString(0) != claim.stamp) continue
            val root = byId[link.optString(1)] ?: continue
            if (root.stamp != link.optString(2) || root.row.recordingId != claim.row.recordingId ||
                root.targetStamp != claim.targetStamp || root.row.endSample > claim.row.startSample ||
                HistorySpeakerPolicy.continuityStart(breaks[claim.row.recordingId].orEmpty(),root.row.startSample,claim.row.endSample)==null) continue
            groups.getOrPut(root.row.id) { mutableListOf(root.row.id) }.add(claim.row.id)
        }
        if (groups.isEmpty()) return base
        val output = base.toMutableMap()
        var number = base.values.maxOfOrNull { it.anonymousNumber ?: 0 } ?: 0
        val children = groups.values.flatMapTo(mutableSetOf()) { it.drop(1) }
        for ((id, members) in groups) {
            if (id in children) continue
            val root = byId.getValue(id)
            if (!FileVoiceScope.shared.allows(root.permit) || OperationGate.epoch.get() != root.epoch) return base
            // Negative tags are reserved for local groups and never match a provider's numeric label.
            val group = ConversationSpeaker.Cluster(root.recording.id,root.row.epoch,-1,root.row.startSample)
            number++
            for (member in members) output[member] = HistorySpeakerDecision(group,number,supportedGroup=true)
        }
        return output
    }
}
