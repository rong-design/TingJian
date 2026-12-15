package cn.anran.aiassistant.direct.domain

import android.content.Context
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.capture.conversationSampleOffsets
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource
import cn.anran.aiassistant.direct.ui.conversationSpeakerDecisions
import cn.anran.aiassistant.direct.identity.historySpeakerTables
import cn.anran.aiassistant.direct.identity.readingSpeakers
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import cn.anran.aiassistant.direct.ui.speakerReadScope
import cn.anran.aiassistant.direct.ui.speakerScopeChanges
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*

internal data class ConversationQuoteHit(val logicalId: String, val title: String, val speaker: String,
    val turn: Utterance, val spokenAt: Long, val position: Long, val generation: Long, val sortAt: Long = spokenAt)

internal object ConversationQuoteSearch {
    private data class Group(val title: String, val offsets: Map<String, Long>,
        val names: Map<String, ReadingSpeaker>, val decisions: Map<String, HistorySpeakerDecision>)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun results(context: Context, query: ConversationQuoteQuery, generation: Long, limit: Int,
                from: Long = 0, until: Long = Long.MAX_VALUE, person: String? = null,
                favorites: Boolean = false, source: String = "", persons: Set<String> = setOfNotNull(person),
                together: Boolean = false, newer: Boolean = false, distinctDays: java.time.ZoneId? = null): Flow<List<ConversationQuoteHit>> {
        val store = LocalStore.get(context)
        val prefs = context.getSharedPreferences("settings", 0)
        val changes = store.invalidationTrackerFlow(*historySpeakerTables, "session_metadata", "logical_history_state",
            "logical_summary_jobs", "logical_summary_requests")
        return combine(changes, speakerScopeChanges(context)) { _, _ -> Unit }.conflate().mapLatest {
            val scope = speakerReadScope(context)
            val people = store.voices().allPeople().filterNot { it.deleted || it.mergedInto != null }
            val accepted = people.filter { entry ->
                (persons.isEmpty() || entry.id in persons) && (query.name == null ||
                    entry.name.equals(query.name, true) || entry.aliases.lineSequence().any { it.trim().equals(query.name, true) })
            }.mapTo(mutableSetOf()) { it.id }
            val hasSpeaker = persons.isNotEmpty() || query.name != null
            if (hasSpeaker && accepted.isEmpty()) return@mapLatest emptyList()
            var offset = 0
            val found = arrayListOf<ConversationQuoteHit>()
            val seen = hashSetOf<String>()
            val keyword = SearchPolicy.like(query.keyword)
            val groups = object : LinkedHashMap<String, Group>(4, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Group>?) = size > 4
            }
            while (found.size < limit && prefs.getLong("generation", 0) == generation) {
                currentCoroutineContext().ensureActive()
                val page = store.business().quoteCandidates(keyword, query.from, query.until,
                    favorites, 96, offset, source, from, until, newer)
                val matches = page.filter { TranscriptReducer.hasAudioAnchor(it.turn) && query.matches(it.turn.displayText) }
                for (row in matches) {
                    currentCoroutineContext().ensureActive()
                    val key = distinctDays?.let { java.time.Instant.ofEpochMilli(row.sortAt).atZone(it).toLocalDate().toString() } ?: row.turn.id
                    if (key in seen) continue
                    val group = groups.getOrPut(row.logicalId) {
                        val decisions = conversationSpeakerDecisions(context, store, row.logicalId, generation, scheduleReview = false)
                        val records = store.business().conversationSegmentsNow(row.logicalId)
                        Group(HistoryTitlePolicy.display(store.business().displayTitleNow(row.logicalId), records.firstOrNull()?.startedAt ?: 0),
                            conversationSampleOffsets(records.map { it.id to it.samples }), readingSpeakers(decisions, people), decisions)
                    }
                    val speaker = group.names[row.turn.id]
                    if (hasSpeaker && (speaker?.identity !in accepted ||
                        !group.decisions[row.turn.id].canDisplayTalkSource(speaker?.identity.orEmpty()))) continue
                    if (together && persons.size > 1 && !persons.all { id ->
                            group.decisions.values.any { it.canDisplayTalkSource(id) }
                        }) continue
                    val start = group.offsets[row.turn.recordingId] ?: continue
                    if (seen.add(key)) found.add(ConversationQuoteHit(row.logicalId, group.title,
                        speaker?.filterName.orEmpty(), row.turn, row.spokenAt, start + row.turn.startSample, generation, row.sortAt))
                    if (found.size == limit) break
                }
                if (page.size < 96) break
                offset += page.size
            }
            if (prefs.getLong("generation", 0) == generation && scope == speakerReadScope(context)) found else emptyList()
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }
}
