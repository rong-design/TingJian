package cn.anran.aiassistant.direct.domain

import android.content.Context
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.identity.*
import cn.anran.aiassistant.direct.maintenance.AudioRetention
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.util.concurrent.Callable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*

/** IO only. A view belongs to exactly one data generation. No analysis, voice review or upload
 * can be scheduled by browsing memories. Queries are limited to explicitly saved sources. */
internal class MemoryRepository(context: Context, val generation: Long) {
    private val app = context.applicationContext
    private val store get() = LocalStore.get(app)
    private fun valid() = check(app.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)

    private fun <T> transaction(action: MemoryIndex.() -> T): T = OperationGate.shared {
        valid()
        val db = store
        db.runInTransaction(Callable {
            valid()
            MemoryIndex(db.maintenance(), generation).action().also { valid() }
        })
    }

    private fun records(rows: Collection<Utterance>): Map<String, Recording> = buildMap {
        rows.map { it.recordingId }.distinct().chunked(350).forEach { ids ->
            val marks = ids.joinToString(",") { "?" }
            store.openHelper.readableDatabase.query(
                "SELECT id,startedAt,endedAt,path,samples,endReason,logicalId FROM recordings WHERE id IN ($marks)",
                ids.toTypedArray()
            ).use { c ->
                while (c.moveToNext()) {
                    val record = Recording(c.getString(0), c.getLong(1), if (c.isNull(2)) null else c.getLong(2),
                        c.getString(3), c.getLong(4), c.getString(5), c.getString(6))
                    put(record.id, record)
                }
            }
        }
    }

    private fun resolve(quotes: Collection<MemoryQuote>): Map<String, MemoryLine> {
        if (quotes.isEmpty()) return emptyMap()
        val anchors = quotes.associateBy { it.turn }
        val db = store
        val turns = anchors.keys.chunked(350).flatMap(db.speech()::contextRows)
        val records = records(turns)
        val rows = turns.filter { u -> records[u.recordingId]?.let { anchors.getValue(u.id).matches(u, it) } == true }
        if (rows.isEmpty()) return emptyMap()
        val assignments = rows.map { it.id }.chunked(350).flatMap(db.voices()::contextAssignments).associateBy { it.utteranceId }
        val speakers = VoiceIdentity.historySpeakers(app, db, rows, assignments, emptySet(), generation, scheduleReview = false)
        val people = db.voices().allPeople().filter { !it.deleted && it.mergedInto == null }
        val allowed = people.filter { it.revokedAt == null }.mapTo(hashSetOf()) { it.id }
        val reading = readingSpeakers(speakers, people)
        val cleared = records.keys.map { AudioRetention.key(generation, it) }.chunked(350)
            .flatMap(db.maintenance()::values).map { it.id.substringAfterLast(':') }
            .filterTo(hashSetOf()) { AudioRetention.isCleared(db, generation, it) }
        return rows.associate { u ->
            val q = anchors.getValue(u.id)
            val label = reading[u.id]
            val person = label?.identity?.takeIf { it in allowed && speakers[u.id].canDisplayTalkSource(it) }
            val name = if (label?.identity != null && person == null) "未确认发言人" else label?.filterName ?: "未标注发言人"
            q.key to MemoryLine(q, u, records.getValue(u.recordingId), person, name, u.recordingId in cleared)
        }
    }

    private fun newQuote(row: Utterance, record: Recording, identityRevision: Int) = MemoryQuote(
        record.logicalId.ifBlank { record.id }, record.id, row.id, row.epoch, row.startSample,
        row.endSample, row.revision, identityRevision, System.currentTimeMillis(),
    ).also { require(it.matches(row, record)) }

    private fun <T> observe(scope: Flow<Unit>, read: () -> T) = flow {
        emitAll(combine(store.invalidationTrackerFlow(*historySpeakerTables).conflate(), scope) { _, _ -> Unit }
            .conflate().map { read() })
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun changes(scope: Flow<Unit>) = observe(scope) {
        transaction {
            val book = read()
            MemoryView(generation, book, resolve(book.quotes.values))
        }
    }

    // A source still being considered by the user is absent from the saved quote index.
    // Its lifetime, edits and identity authorizations need their own foreground subscription.
    fun watchPage(scope: Flow<Unit>, logical: String, offset: Int) = observe(scope) {
        runCatching { candidates(logical, offset) }
    }

    fun watchTarget(scope: Flow<Unit>, line: MemoryLine) = observe(scope) {
        runCatching {
            transaction {
                val saved = read().quotes[line.key]
                (saved == null || saved.copy(active = true) == line.quote) &&
                    resolve(listOf(line.quote))[line.key] == line
            }
        }.getOrDefault(false)
    }

    fun oldest(): Long? = transaction {
        store.openHelper.readableDatabase.query(
            "SELECT MIN(startedAt) FROM recordings WHERE endReason NOT LIKE 'VOICE_SAMPLE%' AND startedAt > 0"
        ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
    }

    /** One explicit page of this conversation. A live provisional row is never a permanent anchor. */
    fun candidates(logical: String, offset: Int): Pair<List<MemoryLine>, Boolean> = transaction {
        require(offset >= 0)
        val ids = buildList {
            store.openHelper.readableDatabase.query("""SELECT u.id FROM utterances u JOIN recordings r ON r.id=u.recordingId
                WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND r.endedAt IS NOT NULL
                AND r.endReason NOT LIKE 'VOICE_SAMPLE%' AND u.hidden=0 AND u.final=1
                ORDER BY r.startedAt,u.startSample,u.id LIMIT 31 OFFSET ?""", arrayOf(logical, offset)).use {
                while (it.moveToNext()) add(it.getString(0))
            }
        }
        if (ids.isEmpty()) return@transaction emptyList<MemoryLine>() to false
        val book = read()
        val rows = store.speech().contextRows(ids.take(30)).filter(MemoryQuote::stable)
        val records = records(rows)
        val assignments = store.voices().contextAssignments(ids).associateBy { it.utteranceId }
        val keys = rows.map { row ->
            book.quotes[MemoryQuote.keyFor(row.id)]?.copy(active = true)
                ?: newQuote(row, records.getValue(row.recordingId), assignments[row.id]?.revision ?: 0)
        }
        resolve(keys).values.sortedBy { it.time } to (ids.size > 30)
    }

    fun save(row: Utterance): MemoryQuote = transaction {
        val db = store
        require(db.speech().row(row.id) == row)
        val before = read()
        val record = checkNotNull(db.recordings().find(row.recordingId))
        val q = before.quotes[MemoryQuote.keyFor(row.id)]?.copy(active = true)
            ?: newQuote(row, record, db.voices().assignment(row.id)?.revision ?: 0)
        require(q.matches(row, record))
        write(before, before.save(q))
        q
    }

    fun release(expected: MemoryQuote, confirmed: Boolean) = transaction {
        val before = read()
        val current = before.quotes[expected.key] ?: return@transaction
        check(current == expected && (confirmed || !before.linked(expected.key) && before.prefs.featured != expected.key))
        write(before, before.release(expected.key))
    }

    /** Compare the exact book shown by the confirmation UI, plus every displayed source, before
     * replacing a cue, creating a link, editing a note, or playing a saved excerpt. */
    fun change(expected: MemoryBook, lines: List<MemoryLine>, after: MemoryBook) = transaction {
        val before = read()
        if (before == after) return@transaction
        check(before == expected)
        val current = resolve(lines.map { it.quote })
        check(lines.all { current[it.key] == it })
        write(before, after)
    }

    fun verify(line: MemoryLine, story: MemoryStory? = null) = transaction {
        val book = read()
        check(book.quotes[line.key] == line.quote && line.quote.active)
        val keys = if (story == null) listOf(line.key) else {
            check(book.stories[story.id] == story && line.key in story.quotes)
            story.quotes
        }
        val current = resolve(keys.map(book.quotes::getValue))
        check(current[line.key] == line)
        if (story != null) check(MemoryBook.ordered(story, keys.mapNotNull(current::get)))
    }
}
