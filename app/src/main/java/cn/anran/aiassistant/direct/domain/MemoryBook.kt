package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.*
import java.security.MessageDigest

/** The key never contains a name or the original text. A correction may change text but
 * cannot move a reference to another stream, range, physical file or logical meeting. */
internal data class MemoryQuote(
    val logical: String, val recording: String, val turn: String, val epoch: String,
    val start: Long, val end: Long, val revision: Int, val identityRevision: Int,
    val created: Long, val title: String = "", val active: Boolean = true,
) {
    val key = keyFor(turn)
    fun matches(row: Utterance, record: Recording) =
        row.id == turn && row.recordingId == recording && record.id == recording &&
        record.logicalId.ifBlank { record.id } == logical && !record.endReason.startsWith("VOICE_SAMPLE") &&
        row.epoch == epoch && row.startSample == start && row.endSample == end &&
        row.revision >= revision && stable(row)

    companion object {
        fun keyFor(turn: String): String = MessageDigest.getInstance("SHA-256").digest(turn.toByteArray())
            .joinToString("") { ((it.toInt() and 255) + 256).toString(16).takeLast(2) }
        fun stable(row: Utterance) = row.final && !row.hidden && row.displayText.isNotBlank() &&
            !TranscriptReducer.provisionalAggregate(row) && row.startSample >= 0 && row.endSample >= row.startSample
    }
}

internal data class MemoryCue(val person: String, val quote: String, val note: String, val active: Boolean = true)
internal data class MemoryStory(val id: String, val person: String, val quotes: List<String>,
    val title: String, val note: String, val art: Int, val updated: Long)
internal data class MemoryPrefs(val show: Boolean = true, val cues: Boolean = true, val privateCue: Boolean = true,
    val featured: String = "", val featuredPerson: String = "",
    val independentCues: Boolean = false) {
    // Before independent reminders existed, hiding memories silenced cues as well.
    val remindersEnabled get() = cues && (show || independentCues)
    fun reminders(enabled:Boolean) = copy(cues=enabled,independentCues=enabled)
}

/** Hydrated for this read only. The timestamp follows the recording after corrections to its date. */
internal data class MemoryLine(val quote: MemoryQuote, val row: Utterance, val record: Recording,
    val person: String?, val name: String, val cleared: Boolean) {
    val time = Math.addExact(record.startedAt, row.startSample / 16L)
    val key get() = quote.key
    val playable get() = !cleared && record.endedAt != null && TranscriptReducer.hasAudioAnchor(row) &&
        row.endSample <= record.samples
}

internal data class MemoryBook(
    val quotes: Map<String, MemoryQuote> = emptyMap(),
    val cues: Map<String, MemoryCue> = emptyMap(),
    val stories: Map<String, MemoryStory> = emptyMap(),
    val prefs: MemoryPrefs = MemoryPrefs(),
) {
    fun linked(key: String) = stories.values.any { key in it.quotes } || cues.values.any { it.quote == key }

    fun save(q: MemoryQuote): MemoryBook {
        val old = quotes[q.key]
        require(old == null || old.copy(active = true) == q)
        return copy(quotes = quotes + (q.key to q))
    }

    /** Keep the user's own notes for explicit recovery. Never re-enable reminders on re-save. */
    fun release(key: String): MemoryBook = copy(
        quotes = if (linked(key)) quotes + (key to quotes.getValue(key).copy(active = false)) else quotes - key,
        cues = cues.mapValues { (_, cue) -> if (cue.quote == key) cue.copy(active = false) else cue },
        prefs = if (prefs.featured == key) prefs.copy(featured = "", featuredPerson = "") else prefs,
    )

    fun forget(logical: String? = null, people: Set<String> = emptySet()): MemoryBook {
        val dropped = quotes.filterValues { it.logical == logical }.keys
        return copy(
            quotes = quotes - dropped,
            cues = cues.filterValues { it.person !in people && it.quote !in dropped },
            stories = stories.filterValues { it.person !in people && it.quotes.none(dropped::contains) },
            prefs = if (prefs.featured in dropped || prefs.featuredPerson in people)
                prefs.copy(featured = "", featuredPerson = "") else prefs,
        ).pruned()
    }

    fun pruned(): MemoryBook {
        val used = stories.values.flatMapTo(mutableSetOf()) { it.quotes }
        cues.values.mapTo(used) { it.quote }
        return copy(quotes = quotes.filter { (key, q) -> q.active || key in used })
    }

    fun link(story: MemoryStory, lines: List<MemoryLine>, retire: MemoryCue?): MemoryBook {
        require(ordered(story, lines))
        val prior = stories[story.id]
        require(prior == null || prior.person == story.person && story.quotes.take(prior.quotes.size) == prior.quotes)
        require(stories.values.none { other -> other.id != story.id &&
            other.quotes.zipWithNext().any { it in story.quotes.zipWithNext() } })
        if (retire != null) {
            require(retire == cues[story.person] && retire.active && retire.quote == story.quotes.first())
        }
        val saved = lines.fold(this) { book, line -> book.save(line.quote) }
        return saved.copy(stories = stories + (story.id to story), cues = if (retire == null) cues
            else cues + (retire.person to retire.copy(active = false)))
    }

    // Identity resolution is always repeated independently. A reassignment never moves an old note.
    companion object {
        fun ordered(story: MemoryStory, lines: List<MemoryLine>) =
            lines.size in 2..128 && story.quotes == lines.map { it.key } &&
            lines.all { it.person == story.person && it.quote.active && it.record.endedAt != null } &&
            lines.map { it.quote.logical }.distinct().size == lines.size &&
            lines.zipWithNext().all { (a, b) -> a.time > 0 && a.time < b.time }
    }
}

internal data class MemoryView(val generation: Long, val book: MemoryBook, val resolved: Map<String, MemoryLine>) {
    val lines = resolved.filterValues { it.quote.active }
    val turns = lines.values.associateBy { it.row.id }
    val sessions = lines.values.mapTo(hashSetOf()) { it.quote.logical }
    val stories = book.stories.values.filter { story ->
        MemoryBook.ordered(story, story.quotes.mapNotNull(lines::get))
    }.sortedByDescending { it.updated }
    val cues = book.cues.filterValues { it.active && lines[it.quote]?.person == it.person }
    val prefs get() = book.prefs
    val featured = lines[book.prefs.featured]?.takeIf { it.person.orEmpty() == book.prefs.featuredPerson }
    fun reminders(selected: Collection<String>) = if (prefs.remindersEnabled)
        selected.distinct().mapNotNull(cues::get) else emptyList()
}
