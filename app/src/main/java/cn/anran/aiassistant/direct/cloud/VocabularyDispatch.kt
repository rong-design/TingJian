package cn.anran.aiassistant.direct.cloud

import android.content.Context
import cn.anran.aiassistant.direct.strategy.*
import org.json.JSONArray
import org.json.JSONObject

/** Files freeze once at confirmation. Historical fileCorpus, profile text and old selections
 * are never a grant to submit vocabulary. Missing/corrupt snapshots take the ordinary ASR path. */
internal object FrozenVocabulary {
    private const val KEY = "approvedVocabulary"

    fun put(root: JSONObject, value: VocabularySnapshot) {
        val owner = value.owner
        if (owner.target != AsrTarget.FILE || !value.usableFor(owner) || value.words.isEmpty()) return
        val sources = JSONObject()
        owner.sources.forEach { (kind, ids) -> sources.put(kind.name, JSONArray(ids)) }
        val words = JSONArray()
        for (word in value.words) words.put(JSONArray().put(word.text).put(word.origin.name).put(word.sourceId))
        val data = JSONObject().put("version", 1).put("logical", owner.logicalId).put("generation", owner.generation)
            .put("revision", owner.revision).put("target", owner.target.name).put("sources", sources)
            .put("words", words).put("omitted", value.omitted)
        // Leave headroom for the existing per-file receipt and summary policy.
        if (data.toString().toByteArray().size <= 128 * 1024) root.put(KEY, data)
    }

    fun read(root: JSONObject?, logical: String, generation: Long): VocabularySnapshot? = runCatching {
        val data = root?.optJSONObject(KEY) ?: return@runCatching null
        require(data.getInt("version") == 1 && data.getString("logical") == logical &&
            data.getLong("generation") == generation && data.getString("target") == AsrTarget.FILE.name)
        val sources = data.getJSONObject("sources")
        val allowed = sources.keys().asSequence().associate { kind ->
            val ids = sources.getJSONArray(kind)
            WordOrigin.valueOf(kind) to (0 until ids.length()).mapTo(linkedSetOf()) { ids.get(it) as String }
        }
        val owner = VocabularyPermission(logical, generation, data.getLong("revision"), AsrTarget.FILE, true, allowed)
        val rows = data.getJSONArray("words")
        require(rows.length() in 1..60)
        val words = List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            VocabularyWord(row.get(0) as String, WordOrigin.valueOf(row.getString(1)), row.get(2) as String)
        }
        require(PersonalVocabulary.compile(owner, words).words == words)
        VocabularySnapshot(owner, words, "", data.getInt("omitted").also { require(it >= 0) })
    }.getOrNull()
}

/** Only the handoff to a transport is serialized with starting a source change.
 * Source reads, writes, preference notifications and network IO never own this monitor.
 * Unlike voice registration, changing a word must not cancel a submitted file. */
internal class HintEpoch {
    private var revision = 0L
    private var changing = 0
    @Synchronized fun permit() = revision.takeIf { changing == 0 }
    @Synchronized fun allows(permit: Long) = changing == 0 && permit == revision
    @Synchronized fun beginChange() { revision = Math.addExact(revision, 1L); changing++ }
    @Synchronized fun endChange() { check(changing > 0); changing-- }
}

/** Include the Room commit, not just the DAO write before it. */
internal fun cn.anran.aiassistant.direct.data.LocalStore.personVocabularyTransaction(write: () -> Unit) =
    VocabularyDispatch.change { runInTransaction { write() } }

internal fun <T> cn.anran.aiassistant.direct.data.LocalStore.personVocabularyCall(write: java.util.concurrent.Callable<T>) =
    VocabularyDispatch.change { runInTransaction(write) }

internal object VocabularyDispatch {
    val files = HintEpoch()
    fun <T> change(mutation: () -> T): T {
        files.beginChange()
        try { return mutation() } finally { files.endChange() }
    }

    fun freezeImport(app: Context, logical: String, generation: Long, strategy: String): String {
        val root = JSONObject(strategy)
        runCatching {
            val snapshot = VocabularySources.freeze(app, logical, AsrTarget.FILE,
                StrategySnapshotPolicy.ids(root, "participants"), StrategySnapshotPolicy.ids(root, "projectIds"))
            if (snapshot.owner.generation == generation && snapshot.owner.logicalId == logical)
                FrozenVocabulary.put(root, snapshot)
        }
        return root.toString()
    }

    fun realtime(app: Context, logical: String, generation: Long, participants: Set<String>): VocabularySnapshot? =
        runCatching {
            if (!VocabularySources.enabled(app, "enabled")) return@runCatching null
            VocabularySources.freeze(app, logical, AsrTarget.REALTIME_TWO_PASS, participants,
                VocabularySources.projects(app, logical)).takeIf {
                it.owner.generation == generation && it.owner.logicalId == logical &&
                    it.owner.target == AsrTarget.REALTIME_TWO_PASS
            }
        }.getOrNull()

    class Grant(val hints: AsrHints, val permit: Long?)
    val none = Grant(AsrHints.NONE, null)

    fun approve(app: Context, snapshot: VocabularySnapshot?): Grant {
        val permit = files.permit() ?: return none
        if (snapshot == null || snapshot.words.isEmpty() || !snapshot.usableFor(snapshot.owner)) return none
        if (!runCatching { VocabularySources.current(app, snapshot) }.getOrDefault(false)) return none
        if (!files.allows(permit)) return none
        return Grant(AsrHints(snapshot.words.map { it.text }), permit)
    }

    fun send(grant: Grant, enqueue: (AsrHints) -> Boolean): Boolean = synchronized(files) {
        enqueue(if (grant.permit != null && files.allows(grant.permit)) grant.hints else AsrHints.NONE)
    }
}

/** Last few process-local transitions. Only enums, counts and elapsed durations leave the process. */
internal object HintDiagnostics {
    enum class Route { NAMED, REALTIME, FILE }
    enum class Stage { PREPARED, SENT, ACCEPTED, REJECTED, WITHOUT_HINTS, UNKNOWN }
    private class Entry(val generation: Long, val data: JSONObject)
    private val entries = ArrayDeque<Entry>()

    @Synchronized fun record(generation: Long, route: Route, stage: Stage, frozen: VocabularySnapshot?,
                             hints: AsrHints, delayMs: Long = 0) {
        if (entries.size >= 32) entries.removeFirst()
        entries.addLast(Entry(generation, JSONObject().put("protocol", route.name).put("stage", stage.name)
            .put("selected", frozen?.words?.size ?: 0).put("omitted", frozen?.omitted ?: 0)
            .put("request_words", hints.count).put("elapsed_ms", delayMs.coerceAtLeast(0))))
    }

    @Synchronized fun snapshot(generation: Long) = JSONArray(entries.filter { it.generation == generation }.map { it.data })
}
