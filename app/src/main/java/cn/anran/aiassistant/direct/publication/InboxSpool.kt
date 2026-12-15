package cn.anran.aiassistant.direct.publication

import android.content.Context
import android.util.AtomicFile
import cn.anran.aiassistant.direct.publication.InboxContent.Checkpoint
import cn.anran.aiassistant.direct.publication.InboxContent.Kind
import cn.anran.aiassistant.direct.publication.InboxContent.MinutesState
import cn.anran.aiassistant.direct.publication.InboxContent.Part
import cn.anran.aiassistant.direct.publication.InboxContent.Publication
import cn.anran.aiassistant.direct.publication.InboxContent.Section
import cn.anran.aiassistant.direct.publication.InboxContent.SourceTime
import org.json.JSONArray
import org.json.JSONObject
import java.io.FileNotFoundException

/** Keeps a pinned original and the last attempted version across retries and process restarts. */
internal data class InboxSpoolEntry(
    val publication: Publication,
    val readBackPublished: Boolean,
    val possiblyPublished: Boolean,
    val verifiedPrefix: Int = 0,
    val previousVerifiedKeys: Set<String> = emptySet(),
    val lastPublished: Publication? = null,
) {
    init {
        require(verifiedPrefix in 0..publication.parts.size)
        require(!possiblyPublished || publication.publishable)
        require(!readBackPublished || publication.publishable && !possiblyPublished)
        require(!(readBackPublished || possiblyPublished) || verifiedPrefix == publication.parts.size)
        require(lastPublished == null || lastPublished.publishable && lastPublished.conversation == publication.conversation)
        require(previousVerifiedKeys.all(InboxContent::validKey))
    }

    fun reusablePrefix(next: Publication): Int {
        require(publication.conversation == next.conversation)
        return publication.parts.take(verifiedPrefix).zip(next.parts)
            .takeWhile { (before, after) -> before == after }.size
    }

    val verifiedPartKeys: Set<String> get() =
        previousVerifiedKeys + publication.parts.take(verifiedPrefix).map { it.key(publication.conversation) }

    fun rememberVerifications(previous: InboxSpoolEntry?): InboxSpoolEntry {
        if (previous == null) return this
        require(previous.publication.conversation == publication.conversation)
        val currentPrefix = publication.parts.take(verifiedPrefix).map { it.key(publication.conversation) }.toSet()
        return copy(previousVerifiedKeys = (previousVerifiedKeys + previous.verifiedPartKeys) - currentPrefix,
            lastPublished = if (readBackPublished) null else
                previous.publication.takeIf { previous.readBackPublished } ?: previous.lastPublished)
    }

    fun encode(): JSONObject = JSONObject().put("version", 1)
        .put("read_back", readBackPublished).put("possible", possiblyPublished)
        .put("verified_prefix", verifiedPrefix)
        .put("previous_verified_keys", JSONArray(previousVerifiedKeys.sorted()))
        .put("manifest", publication.manifest)
        .also { value -> publication.transcriptHeader?.let { value.put("transcript_header", it) } }
        .also { value -> lastPublished?.let { value.put("last_published",InboxSpoolEntry(it,true,false,it.parts.size).encode()) } }
        .also { value -> publication.title?.let { value.put("reading_title", it) } }
        .also { value -> publication.reading?.let { value.put("reading_context", it.encode()) } }
        .put("parts", JSONObject().apply {
            listOfNotNull(publication.original, publication.corrected, publication.minutes, publication.history).forEach { section ->
                put(section.kind.name, JSONArray(section.parts.map(Part::payload)))
            }
        })

    companion object {
        fun decode(value: JSONObject): InboxSpoolEntry {
            require(value.getInt("version") == 1)
            val manifest = value.getString("manifest")
            val description = JSONObject(manifest)
            val bodies = value.getJSONObject("parts")
            val sections = description.getJSONArray("sections").let { array ->
                (0 until array.length()).map(array::getJSONObject)
            } + listOfNotNull(description.optJSONObject("revision_history"))
            val decoded = sections.map { section ->
                val kind = Kind.valueOf(section.getString("kind"))
                val version = section.getString("version")
                val payloads = bodies.getJSONArray(kind.name)
                require(payloads.length() == section.getInt("part_count"))
                val physical = InboxContent.storageVersions(section)
                Section(kind, version, List(payloads.length()) { Part(kind, physical[it], it, payloads.getString(it)) },
                    section.getString("sha256"))
            }
            require(decoded.size == bodies.length())
            val published = Publication(description.getString("conversation_key"), description.getLong("started_at_ms"),
                decoded.single { it.kind == Kind.ORIGINAL }, decoded.single { it.kind == Kind.CORRECTED },
                decoded.singleOrNull { it.kind == Kind.MINUTES }, MinutesState.valueOf(description.getString("minutes_state")),
                if (description.isNull("supersedes")) null else description.getString("supersedes"),
                description.optString("source_time_kind").takeIf(String::isNotBlank)?.let(SourceTime::valueOf),
                value.optString("reading_title").takeIf { value.has("reading_title") },
                value.optJSONObject("reading_context")?.let(InboxReading.Local::decode),
                if (description.has("recording_start_ms") && description.has("recording_end_ms"))
                    cn.anran.aiassistant.direct.export.ConversationExportRepository.RecordingPeriod(
                        if(description.isNull("recording_start_ms")) null else description.getLong("recording_start_ms"),
                        if(description.isNull("recording_end_ms")) null else description.getLong("recording_end_ms"))
                else null,
                description.optJSONArray("recordings")?.let { array -> List(array.length()) { i ->
                    val row = array.getJSONObject(i)
                    InboxContent.RecordingSource(row.getString("recording_id"),
                        if (row.isNull("start_ms")) null else row.getLong("start_ms"),
                        if (row.isNull("end_ms")) null else row.getLong("end_ms"), row.getLong("samples"))
                } }, description.optJSONArray("speaker_overrides")?.toString(), description.optBoolean("linked_transcript"),
                decoded.singleOrNull { it.kind == Kind.REVISION_HISTORY },
                if (description.has("header_sha256")) value.getString("transcript_header") else null)
            require(published.manifest == manifest)
            val known = if (value.has("previous_verified_keys")) value.getJSONArray("previous_verified_keys") else JSONArray()
            val keys = (0 until known.length()).map(known::getString).toSet()
            require(keys.size == known.length())
            return InboxSpoolEntry(published, value.getBoolean("read_back"), value.getBoolean("possible"),
                value.getInt("verified_prefix"), keys,
                value.optJSONObject("last_published")?.let { historical ->
                    require(!historical.has("last_published"))
                    decode(historical).also { require(it.readBackPublished) }.publication
                })
        }
    }
}

/** App-private, excluded from Android and business-data backups. Contains conversation text, not credentials. */
internal object InboxLease {
    fun acquire(directory: java.io.File, logical: String): java.io.Closeable? {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        // Bounded lock files stay in place; unlinking an actively locked inode would defeat exclusion.
        val bucket = InboxContent.hash(logical).take(2)
        val file = java.io.RandomAccessFile(directory.resolve(bucket), "rw")
        try {
            val lock = try { file.channel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
            if (lock == null) { file.close(); return null }
            return java.io.Closeable { try { lock.release() } finally { file.close() } }
        } catch (e: Exception) {
            file.close()
            throw e
        }
    }
}
