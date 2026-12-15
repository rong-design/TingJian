package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalMetaData
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import org.json.JSONArray
import org.json.JSONObject

/** One indexed row per quote, person cue and story. All callers hold a Room transaction.
 * No raw transcript, user name, playback path, voice registration or permission is stored. */
internal class MemoryIndex(private val data: LocalMetaData, private val generation: Long) {
    fun read(): MemoryBook {
        val prefix = MemoryCodec.prefix(generation)
        val builder = MemoryCodec.Builder()
        var after = ""
        while (true) {
            val keys = data.operationalKeys(prefix, prefix.dropLast(1) + ";", after)
            if (keys.isEmpty()) return builder.book()
            for (entry in data.values(keys)) builder.add(entry.id, JSONObject(entry.value), generation)
            after = keys.last()
        }
    }

    fun write(before: MemoryBook, after: MemoryBook) {
        if (before == after) return
        val previous = MemoryCodec.entries(before, generation)
        val next = MemoryCodec.entries(after.pruned(), generation)
        for (id in previous.keys - next.keys) data.remove(id)
        for ((key, value) in next) if (previous[key] != value) data.put(LocalMeta(key, value))
    }

    fun forget(logical: String? = null, people: Set<String> = emptySet()) {
        val book = read()
        write(book, book.forget(logical, people))
    }
}

internal object MemoryCodec {
    const val ROOT = "memory-v1:"
    private val digest = Regex("[0-9a-f]{64}")
    fun prefix(g: Long) = "$ROOT$g:".also { require(g >= 0) }

    fun entries(book: MemoryBook, generation: Long): Map<String, String> = buildMap {
        val base = prefix(generation)
        fun add(key: String, data: JSONObject) {
            val id = base + key
            require(put(id, data.toString()) == null)
        }
        for ((key, q) in book.quotes) add("q:$key", JSONObject().put("logical", q.logical).put("recording", q.recording)
            .put("turn", q.turn).put("epoch", q.epoch).put("start", q.start).put("end", q.end)
            .put("revision", q.revision).put("identity", q.identityRevision).put("created", q.created)
            .put("title", q.title).put("active", q.active))
        for ((person, c) in book.cues) add("c:$person", JSONObject().put("quote", c.quote)
            .put("note", c.note).put("active", c.active))
        for ((id, s) in book.stories) add("s:$id", JSONObject().put("person", s.person)
            .put("quotes", JSONArray(s.quotes)).put("title", s.title).put("note", s.note)
            .put("art", s.art).put("updated", s.updated))
        with(book.prefs) {
            if (this != MemoryPrefs()) add("prefs", JSONObject().put("show", show).put("cues", cues)
                .put("private", privateCue).put("featured", featured).put("featuredPerson", featuredPerson)
                .apply { if (independentCues) put("independentCues", true) })
        }
    }

    class Builder {
        private val quotes = linkedMapOf<String, MemoryQuote>()
        private val cues = linkedMapOf<String, MemoryCue>()
        private val stories = linkedMapOf<String, MemoryStory>()
        private var prefs: MemoryPrefs? = null

        fun add(id: String, json: JSONObject, generation: Long) {
            val base = prefix(generation)
            require(id.startsWith(base))
            val suffix = id.removePrefix(base)
            fun exact(vararg keys: String) = require(BackupManifest.keys(json) == keys.toSet())
            fun text(k: String, limit: Int) = BackupManifest.text(json, k, limit).also { require('\u0000' !in it) }
            fun bool(k: String) = json.get(k) as Boolean
            fun time(k: String) = BackupManifest.integer(json, k, 1, 253402300799999L)
            fun ref(key: String) = key.also { require(digest.matches(it)) }
            fun uuid(key: String) = BackupManifest.uuid(text(key, 36))
            when {
                suffix.startsWith("q:") -> {
                    exact("logical", "recording", "turn", "epoch", "start", "end", "revision", "identity", "created", "title", "active")
                    val q = MemoryQuote(uuid("logical"), uuid("recording"), text("turn", 1024), text("epoch", 512),
                        BackupManifest.integer(json, "start"), BackupManifest.integer(json, "end"),
                        BackupManifest.integer(json, "revision", 1, Int.MAX_VALUE.toLong()).toInt(),
                        BackupManifest.integer(json, "identity", 0, Int.MAX_VALUE.toLong()).toInt(),
                        time("created"), text("title", 120), bool("active"))
                    require(q.start <= q.end && q.turn.isNotBlank() && q.epoch.isNotBlank() && suffix == "q:" + q.key)
                    require(quotes.put(q.key, q) == null)
                }
                suffix.startsWith("c:") -> {
                    exact("quote", "note", "active")
                    val person = BackupManifest.uuid(suffix.drop(2))
                    require(cues.put(person, MemoryCue(person, ref(text("quote", 64)), text("note", 2000), bool("active"))) == null)
                }
                suffix.startsWith("s:") -> {
                    exact("person", "quotes", "title", "note", "art", "updated")
                    val story = BackupManifest.uuid(suffix.drop(2))
                    val array = json.getJSONArray("quotes")
                    require(array.length() in 2..128)
                    val keys = List(array.length()) { ref(array.get(it) as String) }
                    require(keys.distinct().size == keys.size)
                    require(stories.put(story, MemoryStory(story, uuid("person"), keys, text("title", 120),
                        text("note", 2000), BackupManifest.integer(json, "art", 0, 3).toInt(), time("updated"))) == null)
                }
                suffix == "prefs" -> {
                    val independent = json.has("independentCues")
                    if(independent) exact("show", "cues", "private", "featured", "featuredPerson", "independentCues")
                    else exact("show", "cues", "private", "featured", "featuredPerson")
                    val home = text("featured", 64)
                    if (home.isNotEmpty()) ref(home)
                    require(prefs == null)
                    val owner = text("featuredPerson", 36)
                    if (owner.isNotEmpty()) {
                        BackupManifest.uuid(owner)
                        require(home.isNotEmpty())
                    }
                    prefs = MemoryPrefs(bool("show"), bool("cues"), bool("private"), home, owner, independent && bool("independentCues"))
                }
                else -> error("INVALID_MEMORY_ROW")
            }
        }

        fun book(): MemoryBook {
            val book = MemoryBook(quotes, cues, stories, prefs ?: MemoryPrefs())
            val home = book.prefs.featured
            require(home.isEmpty() || quotes[home]?.active == true)
            require(cues.values.all { it.quote in quotes && (!it.active || quotes.getValue(it.quote).active) })
            val edges = hashSetOf<Pair<String, String>>()
            for (story in stories.values) {
                require(story.quotes.map { quotes.getValue(it).logical }.distinct().size == story.quotes.size)
                require(story.quotes.zipWithNext().all(edges::add))
            }
            require(book.pruned() == book)
            return book
        }
    }
}
