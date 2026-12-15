package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource

import android.content.Context
import android.content.SharedPreferences
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.identity.HistorySpeakerDecision
import cn.anran.aiassistant.direct.identity.PersonMatchPreferences
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.CloudOnlyVoiceMode
import cn.anran.aiassistant.direct.security.ProviderVault
import java.util.concurrent.Callable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import cn.anran.aiassistant.direct.identity.ConversationSpeaker
import cn.anran.aiassistant.direct.identity.historySpeakerTables
import cn.anran.aiassistant.direct.domain.ConversationQuoteHit
import cn.anran.aiassistant.direct.domain.ConversationQuoteQuery
import cn.anran.aiassistant.direct.domain.ConversationQuoteSearch
import java.time.*

internal fun speakerReadScope(context: Context) = context.getSharedPreferences("settings", 0).let {
    Triple(it.getBoolean("cloud_voice", false), PersonMatchPreferences.read(it), ProviderVault(context).configurationStamp())
}

internal fun speakerScopeChanges(context: Context): Flow<Unit> = callbackFlow {
    val settings = context.getSharedPreferences("settings", 0)
    val credentials = context.getSharedPreferences("provider_private", 0)
    val handler = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (prefs == credentials || key == null || key in setOf("generation", "cloud_voice",
            "identity_person_ids", "identity_excluded_person_ids")) trySend(Unit)
    }
    settings.registerOnSharedPreferenceChangeListener(handler)
    credentials.registerOnSharedPreferenceChangeListener(handler)
    trySend(Unit)
    awaitClose {
        settings.unregisterOnSharedPreferenceChangeListener(handler)
        credentials.unregisterOnSharedPreferenceChangeListener(handler)
    }
}.conflate()

internal fun conversationSpeakerDecisions(
    context: Context, store: LocalStore, logical: String, generation: Long, scheduleReview: Boolean,
): Map<String,HistorySpeakerDecision> {
    fun read(): Map<String,HistorySpeakerDecision> {
        val rows = store.business().transcriptNow(logical)
        val assignments = store.business().historyAssignmentsNow(logical,generation).associateBy { it.utteranceId }
        val conflicts = if (CloudOnlyVoiceMode.enabled) emptySet() else store.speech().speakerConflictsNow(logical).toSet()
        return VoiceIdentity.historySpeakers(context,store,rows,assignments,conflicts,generation,scheduleReview=scheduleReview)
    }
    return if (store.inTransaction()) read() else store.runInTransaction(Callable(::read))
}

internal fun personHistoryResults(
    context: Context, store: LocalStore, person: String, generation: Long, wanted: Int,
    candidates: (Int) -> Flow<List<HistoryGroup>>,
): Flow<List<HistoryGroup>> {
    // The SQL candidate flow already observes people, samples, assignments, recordings and transcripts.
    val evidence = store.invalidationTrackerFlow("local_meta","capture_gaps","capture_events",
        "meeting_assistant_turns","voice_suggestions","audio_recoveries")
    val settings = context.getSharedPreferences("settings",0)
    fun scope() = speakerReadScope(context)
    fun matches(logical:String) = settings.getLong("generation",0)==generation &&
        conversationSpeakerDecisions(context,store,logical,generation,scheduleReview=false)
            .values.any { it.canDisplayTalkSource(person) }
    return combine(candidates(wanted),evidence) { initial,_ -> initial }.conflate().map { initial ->
        val found = personHistoryWindow(wanted,initial,{ count -> candidates(count).first() }) { logical ->
            store.runInTransaction(Callable { matches(logical) })
        }
        // A long scan may straddle a revocation even before Room dispatches its invalidation.
        // Keep progress through candidate pages, then publish only currently qualifying hits.
        store.runInTransaction(Callable {
            val before = scope()
            val current = found.filter { matches(it.logicalId) }
            if (before==scope() && settings.getLong("generation",0)==generation) current else emptyList()
        })
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
}

internal data class HistoryCriteria(
    val needle: String, val people: Set<String>, val together: Boolean, val source: String,
    val favorites: Boolean, val generation: Long, val quote: ConversationQuoteQuery?,
) {
    fun hits(context: Context, start: Long, end: Long, count: Int, newer: Boolean = false, days: ZoneId? = null): Flow<List<ConversationQuoteHit>> =
        quote?.let { ConversationQuoteSearch.results(context, it, generation, count, start, end,
            favorites = favorites, source = source, persons = people, together = together, newer = newer, distinctDays = days) }
            ?: flowOf(emptyList())

    // A date jump reads two adjacent windows, never the entire prefix back to the target.
    fun groups(context: Context, store: LocalStore, start: Long, end: Long, count: Int,
               newer: Boolean = false, pin: Boolean = false, days: ZoneId? = null): Flow<List<HistoryGroup>> {
        val dao = store.business()
        val person = people.firstOrNull()
        val batch = if (days == null && people.isEmpty()) count else (64 / people.size.coerceAtLeast(1)).coerceAtLeast(2)
        fun page(offset: Int, id: String? = person) = when {
            people.isNotEmpty() || needle != "%%" ->
                dao.history(needle, start, end, source, id, generation, favorites, batch, offset, newer, pin)
            source.isEmpty() -> dao.historyHome(start, end, favorites, batch, offset, newer, pin)
            else -> dao.browseHistory(start, end, source, favorites, batch, offset, newer, pin)
        }
        if (people.isEmpty() && days == null) return page(0)
        val updates = if (people.isEmpty()) page(0) else combine(page(0),
            store.invalidationTrackerFlow("capture_gaps", "capture_events", "meeting_assistant_turns",
                "voice_suggestions", "audio_recoveries")) { rows, _ -> rows }
        val settings = context.getSharedPreferences("settings", 0)
        fun matches(id: String): Boolean {
            if (people.isEmpty()) return true
            val decisions = conversationSpeakerDecisions(context, store, id, generation, scheduleReview = false)
            fun spoke(person: String) = decisions.values.any { it.canDisplayTalkSource(person) }
            return if (together) people.all(::spoke) else people.any(::spoke)
        }
        return updates.conflate().map { initial ->
            val found = linkedMapOf<String, HistoryGroup>()
            val scope = if (people.isNotEmpty()) speakerReadScope(context) else null
            // Merge the indexed per-person cursors. A sparse "any" result must not read unrelated transcripts.
            val byDate = if (newer) compareBy<HistoryGroup> { it.sortAt }.thenBy { it.logicalId }
                else compareByDescending<HistoryGroup> { it.sortAt }.thenByDescending { it.logicalId }
            val order = if (pin) compareByDescending<HistoryGroup> { it.pinnedAt }.then(byDate) else byDate
            class Cursor(val id: String?, var rows: List<HistoryGroup>) {
                var offset = 0
                var index = 0
                val current get() = rows[index]
            }
            val queue = java.util.PriorityQueue<Cursor> { a, b -> order.compare(a.current, b.current) }
            if (initial.isNotEmpty()) queue.add(Cursor(person, initial))
            for (id in people.drop(1)) {
                val rows = page(0, id).first()
                if (rows.isNotEmpty()) queue.add(Cursor(id, rows))
            }
            while (queue.isNotEmpty() && (!together || people.isEmpty() || queue.size == people.size)) {
                currentCoroutineContext().ensureActive()
                val row = queue.element().current
                val contributors = mutableListOf<Cursor>()
                while (queue.peek()?.current?.logicalId == row.logicalId) contributors.add(queue.remove())
                val key = days?.let { Instant.ofEpochMilli(row.sortAt).atZone(it).toLocalDate().toString() } ?: row.logicalId
                if ((!together || people.isEmpty() || contributors.size == people.size) && key !in found && matches(row.logicalId)) {
                    found[key] = row
                    if (found.size == count) break
                }
                for (cursor in contributors) {
                    cursor.index++
                    if (cursor.index == batch) {
                        cursor.offset += batch
                        cursor.rows = page(cursor.offset, cursor.id).first()
                        cursor.index = 0
                    }
                    if (cursor.index < cursor.rows.size) queue.add(cursor)
                }
            }
            if (people.isEmpty()) found.values.toList() else store.runInTransaction(Callable {
                val current = found.values.filter { matches(it.logicalId) }
                if (scope == speakerReadScope(context) && settings.getLong("generation", 0) == generation) current else emptyList()
            })
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    fun calendar(context: Context, store: LocalStore, month: YearMonth, zone: ZoneId): Flow<Set<LocalDate>> {
        val start = month.atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val end = month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant().toEpochMilli()
        return combine(groups(context, store, start, end, month.lengthOfMonth(), days = zone),
            hits(context, start, end, month.lengthOfMonth(), days = zone)) { groups, hits ->
            (groups.map { it.sortAt } + hits.map { it.sortAt }).mapTo(mutableSetOf()) {
                Instant.ofEpochMilli(it).atZone(zone).toLocalDate()
            }
        }
    }
}

// Project the same speaker decisions as the transcript, including named file and live results.
internal fun historyParticipantIds(decisions: Collection<HistorySpeakerDecision>): List<String> =
    decisions.mapNotNull { decision ->
        val id = (decision.speaker as? ConversationSpeaker.Person)?.id
        id?.takeIf { decision.canDisplayTalkSource(it) }
    }.distinct()

internal fun confirmedHistoryPeople(context: Context, store: LocalStore, logical: String, generation: Long) =
    confirmedHistoryPeople(context, store, listOf(logical), generation).map { it[logical].orEmpty() }

internal fun confirmedHistoryPeople(context: Context, store: LocalStore, owners: List<String>, generation: Long) =
    store.invalidationTrackerFlow(*historySpeakerTables, "audio_recoveries").conflate().map {
        store.runInTransaction(Callable {
            val settings = context.getSharedPreferences("settings", 0)
            val scope = speakerReadScope(context)
            if (settings.getLong("generation", 0) != generation) return@Callable emptyMap<String,List<String>>()
            val result = if (CloudOnlyVoiceMode.enabled) {
                val access = VoiceIdentity.checks(context, store)
                store.business().historyNames(owners, generation).groupBy { it.owner }.mapValues { (_, anchors) ->
                    anchors.mapNotNull { anchor ->
                        anchor.person?.let(access::canonical) ?: anchor.sample?.let { VoiceIdentity.cloudHistoryPerson(access, it) }
                    }.distinct()
                }
            } else owners.associateWith { logical ->
                historyParticipantIds(conversationSpeakerDecisions(context, store, logical, generation, scheduleReview = false).values)
            }
            if (settings.getLong("generation", 0) == generation && scope == speakerReadScope(context)) result else emptyMap()
        })
    }.distinctUntilChanged().flowOn(Dispatchers.IO)
