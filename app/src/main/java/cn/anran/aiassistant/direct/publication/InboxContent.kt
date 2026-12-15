package cn.anran.aiassistant.direct.publication

import cn.anran.aiassistant.direct.cloud.TosSigning
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.export.ConversationExportRepository.RecordingPeriod
import org.json.JSONArray
import org.json.JSONObject

/** Wire format used by the separate, append-only conversation inbox. */
internal object InboxContent {
    private const val FORMAT = 1
    private const val PAYLOAD_BYTES = 24_000
    private const val TEXT_UNITS = 6_000
    const val sourceLabel = "听见记录"
    const val FILE_RETAINED_ENGLISH_SOURCE = "FILE_ASR_RETAINED_ENGLISH"

    enum class Kind { ORIGINAL, CORRECTED, MINUTES, REVISION_HISTORY }
    enum class MinutesState {
        READY, WAITING, DISABLED, NO_SOURCES, PAUSED;

        val remoteState get() = when (this) {
            WAITING -> "TRANSCRIPT_READY"
            PAUSED -> "TRANSCRIPT_READY"
            else -> "PUBLISHED"
        }
    }
    enum class SourceTime { CAPTURE_STARTED, FILE_IMPORTED_AT, RECOVERY_ESTIMATE }

    data class VersionLink(val record: String, val status: String, val predecessor: String?)

    /** A provisional successor retires another provisional view only; a full successor retires both. */
    fun readingPredecessors(status: String, key: String, find: (String) -> VersionLink): List<String> {
        val first = find(key)
        if (status == "TRANSCRIPT_READY")
            return if (first.status == "TRANSCRIPT_READY") listOf(first.record) else emptyList()
        if (first.status == "PUBLISHED") return listOf(first.record)
        var cursor = first.predecessor
        val seen = hashSetOf(key)
        while (cursor != null) {
            if (!seen.add(cursor) || seen.size > 128) throw java.io.IOException("INBOX_READING_PREDECESSOR_CHAIN")
            val ancestor = find(cursor)
            if (ancestor.status == "PUBLISHED") return listOf(first.record, ancestor.record)
            cursor = ancestor.predecessor
        }
        return listOf(first.record)
    }

    data class Turn(
        val id: String, val recording: String, val startSample: Long, val endSample: Long,
        val speaker: String?, val role: String, val text: String, val revision: Int,
        val editedAt: Long? = null, val verifiedPerson: String? = null, val positionKind: String? = null,
        val identityState: String? = null, val textSource: String? = null,
    ) {
        fun header() = JSONObject().put("id", id).put("recording", recording)
            .put("start_sample", startSample).put("end_sample", endSample).put("sample_rate", 16_000)
            .put("speaker", speaker ?: JSONObject.NULL).put("role", role).put("revision", revision)
            .put("edited_at", editedAt ?: JSONObject.NULL).put("verified_person", verifiedPerson ?: JSONObject.NULL)
            .also {
                if (positionKind != null) it.put("position_kind", positionKind)
                if (identityState != null) it.put("identity_state", identityState)
                if (textSource != null) it.put("text_source", textSource)
            }

        fun corrected(text: String, textEditedAt: Long?, manualState: String?, identityEditedAt: Long?, person: String?): Turn {
            val identity = when {
                manualState == "UNKNOWN" -> "HUMAN_ANONYMOUS"
                manualState == "CONFIRMED" && person != null -> "HUMAN_CONFIRMED"
                manualState == "CONFIRMED" -> "HUMAN_IDENTITY_UNAVAILABLE"
                else -> null
            }
            return copy(text = text, verifiedPerson = person.takeIf { identity == "HUMAN_CONFIRMED" },
                speaker = speaker.takeUnless { identity in setOf("HUMAN_ANONYMOUS", "HUMAN_IDENTITY_UNAVAILABLE") },
                identityState = identity, editedAt = listOfNotNull(textEditedAt, identityEditedAt).maxOrNull())
        }
    }

    data class Part(val kind: Kind, val version: String, val index: Int, val payload: String) {
        val digest = hash(payload)
        fun key(conversation: String) = hash("$conversation|${kind.name}|$version|$index")
    }

    /** V1 derives every part key from the section version. V2 may reuse immutable rows at the same ordinal. */
    fun storageVersions(section: JSONObject): List<String> {
        val count = section.getInt("part_count")
        require(count in 1..100_000)
        val default = section.getString("version")
        require(validKey(default))
        val result = MutableList(count) { default }
        val runs = section.optJSONArray("part_runs") ?: return result
        var through = 0
        for (i in 0 until runs.length()) {
            val run = runs.getJSONArray(i)
            val start = run.getInt(0)
            val end = run.getInt(1)
            val version = run.getString(2)
            require(run.length() == 3 && start >= through && end in start + 1..count && validKey(version))
            for (n in start until end) result[n] = version
            through = end
        }
        return result
    }

    data class Section(
        val kind: Kind, val version: String, val parts: List<Part>, val digest: String,
    ) {
        fun descriptor() = JSONObject().put("kind", kind.name).put("version", version)
            .put("part_count", parts.size).put("sha256", digest).also { description ->
                val runs = JSONArray()
                var start = 0
                while (start < parts.size) {
                    val physical = parts[start].version
                    var end = start + 1
                    while (end < parts.size && parts[end].version == physical) end++
                    if (physical != version) runs.put(JSONArray(listOf(start, end, physical)))
                    start = end
                }
                if (runs.length() > 0) description.put("part_runs", runs)
            }

        fun verified(): Boolean =
            parts.isNotEmpty() && parts.indices.all { index ->
                val part = parts[index]
                part.kind == kind && validKey(part.version) && part.index == index &&
                    part.payload.toByteArray(Charsets.UTF_8).size <= PAYLOAD_BYTES
            } && digest == hash(parts.joinToString("\n") { it.digest }) && version == digest
    }

    data class RecordingSource(val id: String, val start: Long?, val end: Long?, val samples: Long) {
        fun encode() = JSONObject().put("recording_id", id).put("start_ms", start ?: JSONObject.NULL)
            .put("end_ms", end ?: JSONObject.NULL).put("samples", samples)
    }

    data class Publication(
        val conversation: String, val startedAt: Long, val original: Section, val corrected: Section,
        val minutes: Section?, val minutesState: MinutesState, val predecessor: String?,
        val sourceTime: SourceTime? = null,
        val title: String? = null,
        val reading: InboxReading.Local? = null,
        val recordingPeriod: RecordingPeriod? = null,
        val recordingSources: List<RecordingSource>? = null,
        val speakerOverlay: String? = null, val linkedTranscript: Boolean = false,
        val history: Section? = null,
        val transcriptHeader: String? = null,
    ) {
        init {
            require(validKey(conversation) && startedAt > 0 && (predecessor == null || validKey(predecessor)))
            require(original.kind == Kind.ORIGINAL && corrected.kind == Kind.CORRECTED)
            require((minutesState == MinutesState.READY) == (minutes != null) && (minutes == null || minutes.kind == Kind.MINUTES))
            require(history == null || !recordingSources.isNullOrEmpty() && history.kind == Kind.REVISION_HISTORY && history.verified())
            require(original.verified() && corrected.verified() && (minutes == null || minutes.verified()))
        }
        val historyScope: InboxHistoryScope? get() = history?.let { section ->
            val first=JSONArray(section.parts.first().payload).getJSONObject(0)
            InboxHistoryScope(first.getString("history_scope"),first.getLong("generation"),
                first.getLong("after_sequence"))
        }
        fun canRepairHistory(scope:InboxHistoryScope?) = history==null || historyScope==scope
        val publishable get() = minutesState.remoteState != null
        val remoteState get() = checkNotNull(minutesState.remoteState)
        val parts by lazy { original.parts + corrected.parts + minutes?.parts.orEmpty() + history?.parts.orEmpty() }
        val readingSections by lazy {
            listOfNotNull(original, corrected, minutes, history).associate { it.kind to InboxReading.parts(it, reading) }
        }
        val manifest: String by lazy { JSONObject().put("format", if (history != null) 3 else if (recordingSources == null) FORMAT else 2).put("source", sourceLabel)
            .put("conversation_key", conversation).put("started_at_ms", startedAt)
            .also { json -> transcriptHeader?.let { json.put("header_sha256", hash(it)) } }
            .put("supersedes", predecessor ?: JSONObject.NULL).put("minutes_state", minutesState.name)
            .put("sections", JSONArray(listOfNotNull(original, corrected, minutes).map { it.descriptor() }))
            .also { body -> history?.let { body.put("revision_history",it.descriptor()) } }
            .also { body -> recordingSources?.let { sources ->
                body.put("recordings", JSONArray(sources.map(RecordingSource::encode)))
                body.put("title", title ?: JSONObject.NULL)
                if (linkedTranscript) body.put("linked_transcript", true)
                speakerOverlay?.let { body.put("speaker_overrides", JSONArray(it)) }
                body.put("component_versions", componentVersions())
            } }
            .also { if (sourceTime != null) it.put("source_time_kind", sourceTime.name) }
            .also { manifest -> recordingPeriod?.let { time ->
                manifest.put("recording_start_ms",time.start ?: JSONObject.NULL)
                manifest.put("recording_end_ms",time.end ?: JSONObject.NULL)
            } }.toString() }
        val key by lazy { hash(manifest) }

        private fun componentVersions(): JSONObject {
            // UTF-8 byte length + colon + bytes makes string boundaries and the empty string unambiguous.
            fun framed(values: Sequence<String>): String {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                for (value in values) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    md.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
                    md.update(58.toByte())
                    md.update(bytes)
                }
                return md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT,it) }
            }
            val overrides = speakerOverlay?.let(::JSONArray)
            val changes = overrides?.let { array -> (0 until array.length()).map(array::getJSONObject)
                .associateBy { it.getString("id") } }.orEmpty()
            fun correctedFields(people: Boolean) = sequence {
                val labels = InboxReading.Labels(corrected, reading)
                var lastId: String? = null
                val text = StringBuilder()
                for (part in corrected.parts) {
                    val rows = JSONArray(part.payload)
                    for (i in 0 until rows.length()) {
                        val row = rows.getJSONObject(i)
                        val id = row.getString("id")
                        if (people) {
                            val baseName = labels.at(row).name
                            if (id == lastId) continue
                            yield(id)
                            val patch = changes[id]?.getJSONObject("set")
                            for (field in listOf("speaker", "verified_person", "identity_state", "role")) {
                                val value = if (patch?.has(field) == true) patch.opt(field) else row.opt(field)
                                yield(if (value == null || value == JSONObject.NULL) "" else value.toString())
                            }
                            yield(changes[id]?.getString("after") ?: baseName)
                        } else {
                            if (id != lastId) {
                                if (lastId != null) yield(text.toString())
                                text.clear()
                                yield(id)
                            }
                            text.append(row.getString("text"))
                        }
                        lastId = id
                    }
                }
                if (!people && lastId != null) yield(text.toString())
            }
            return JSONObject().put("recording_metadata",framed(recordingSources.orEmpty().asSequence().map { it.encode().toString() }))
                .put("asr",original.version).put("corrected_text",framed(correctedFields(false)))
                .put("speakers",framed(correctedFields(true))).put("minutes",minutes?.version ?: JSONObject.NULL)
                .put("title",hash(title.orEmpty())).also { fields -> history?.let { fields.put("revision_history",it.version) } }
        }
    }

    /** A pin is recovered as one complete checkpoint, never by combining a detached section and an unrelated version key. */
    class Checkpoint(
        val publication: Publication,
        private val generation: Long,
        private val authorizedAt: Long,
        private val readBackPublished: Boolean,
        val lastPublished: Publication? = null,
    ) {
        init {
            // The receipt timestamp is not the admission time of imported or corrected recordings.
            // InboxSource validates current eligibility inside its read transaction on every dispatch.
            require(generation >= 0 && authorizedAt >= 0)
            require(!readBackPublished || publication.publishable)
        }
        val published get() = readBackPublished
        val original get() = publication.original
        fun sourceTimeAt(startedAt: Long) = publication.sourceTime.takeIf { publication.startedAt == startedAt }

        fun predecessorFor(
            corrected: Section, minutes: Section?, state: MinutesState, original: Section = publication.original,
            startedAt: Long = publication.startedAt, sourceTime: SourceTime? = publication.sourceTime,
            recordingPeriod: RecordingPeriod? = publication.recordingPeriod,
        ): String? {
            val unchanged = publication.original.version == original.version && publication.corrected.version == corrected.version &&
                publication.minutes?.version == minutes?.version && publication.minutesState == state &&
                publication.startedAt == startedAt && publication.sourceTime == sourceTime && publication.recordingPeriod == recordingPeriod
            return if (readBackPublished && !unchanged) publication.key else publication.predecessor
        }

        fun matches(conversation: String, generation: Long, authorizedAt: Long) =
            publication.conversation == conversation && this.generation == generation && this.authorizedAt == authorizedAt
    }

    private val personFields = listOf("speaker","verified_person","identity_state","edited_at","revision")

    /** Remaining turn headers contain scalar values. Object iteration order is not source text. */
    private fun sameFragmentFields(first:JSONObject,second:JSONObject):Boolean {
        val keys=first.keys().asSequence().toSet()
        return keys==second.keys().asSequence().toSet() && keys.all { key -> first.get(key)==second.get(key) }
    }

    /** Overlay only identity metadata. The base text, audio anchors, roles, order and fragment offsets must all match. */
    private fun speakerOverlay(previous:Publication,candidate:Publication): String? {
        val base=previous.corrected
        val current=candidate.corrected
        val beforeLabels=InboxReading.Labels(base,previous.reading)
        val afterLabels=InboxReading.Labels(current,candidate.reading)
        fun fragments(section: Section) = section.parts.asSequence().flatMap { part ->
            val rows = JSONArray(part.payload)
            (0 until rows.length()).asSequence().map(rows::getJSONObject)
        }.iterator()
        val before = fragments(base)
        val after = fragments(current)
        val changes = linkedMapOf<String,String>()
        while (before.hasNext() && after.hasNext()) {
            val a = before.next()
            val b = after.next()
            val id = a.getString("id")
            val oldLabel=beforeLabels.at(a)
            val newLabel=afterLabels.at(b)
            // Do not repeat a withdrawn identity in a new body or a before/after label.
            if (!a.isNull("verified_person") && b.isNull("verified_person")) return null
            val patch = JSONObject()
            for (field in personFields) {
                val old = a.remove(field)
                val value = b.remove(field)
                if (old?.toString() != value?.toString()) patch.put(field,value ?: JSONObject.NULL)
            }
            if (!sameFragmentFields(a,b)) return null
            if (oldLabel.name != newLabel.name || patch.has("speaker") || patch.has("verified_person") || patch.has("identity_state")) {
                val encoded = JSONObject().put("id",id).put("set",patch).put("position",oldLabel.position)
                    .put("before",oldLabel.name).put("after",newLabel.name).toString()
                val previous = changes.put(id,encoded)
                if (previous != null && previous != encoded) return null
            }
        }
        if (before.hasNext() || after.hasNext()) return null
        if (changes.isEmpty()) return "[]"
        val encoded = JSONArray(changes.values.map(::JSONObject)).toString()
        return encoded.takeIf { it.length <= 32_000 }
    }

    /** Reuse one physical row only when its canonical payload and readable projection still agree. */
    fun incremental(candidate: Publication, checkpoint: Checkpoint?): Publication {
        val staged = checkpoint?.publication
        val previous = if (checkpoint?.published == true) staged else checkpoint?.lastPublished
        // An upgrade alone must not share profiles for an already published conversation.
        // Old imports omitted wall clocks. Reconstruct just that old projection for equality.
        if (previous != null && previous.transcriptHeader == null && candidate.transcriptHeader != null) {
            val legacyImport = previous.sourceTime == SourceTime.FILE_IMPORTED_AT &&
                previous.recordingPeriod == RecordingPeriod(null, null) &&
                previous.recordingSources?.all { it.start == null && it.end == null } == true
            val legacy = if (legacyImport) candidate.copy(transcriptHeader = null,
                recordingPeriod = previous.recordingPeriod,
                recordingSources = candidate.recordingSources?.map { it.copy(start = null, end = null) })
            else candidate.copy(transcriptHeader = null)
            if (incremental(legacy, checkpoint) === previous) return previous
        }
        val sources = listOfNotNull(previous, staged?.takeUnless { it === previous })
        require(candidate.recordingSources != null && sources.all { it.conversation == candidate.conversation })
        // Staged parts may have a verified prefix. Reuse identical bytes and projections, but only
        // a read-back publication can supply old identities, a linked transcript or an overlay.
        fun physical(section: Section, select: (Publication) -> Section?): Section {
            val sharedVersion by lazy {
                val projections = section.parts.joinToString("\n") { part ->
                    InboxReading.digest(part.digest,InboxReading.part(candidate,part))
                }
                hash("inbox-content-v2|${section.version}|$projections")
            }
            val parts = section.parts.map { part ->
                val presentation = InboxReading.part(candidate, part)
                sources.firstNotNullOfOrNull { source ->
                    select(source)?.parts?.getOrNull(part.index)?.takeIf { prior ->
                        prior.payload == part.payload && InboxReading.part(source, prior) == presentation
                    }
                } ?: part.copy(version = sharedVersion)
            }
            return section.copy(parts = parts)
        }
        val overlay = previous?.takeIf { it.transcriptHeader == candidate.transcriptHeader && (it.corrected.version != candidate.corrected.version || it.reading != candidate.reading) &&
            it.reading?.offsets == candidate.reading?.offsets && it.reading?.unlocated == candidate.reading?.unlocated &&
            // An overlay reuses the previous reading context. Its rendering of the original must still agree.
            (it.reading == candidate.reading || InboxReading.parts(candidate.original,it.reading) ==
                candidate.readingSections.getValue(Kind.ORIGINAL)) }
            ?.let { speakerOverlay(it,candidate) }
        val freshOverlay = overlay?.takeUnless { it == "[]" }
        fun meaning(raw:String?) = raw?.let(::JSONArray)?.let { list ->
            (0 until list.length()).map(list::getJSONObject).map { record ->
                record.getJSONObject("set").apply { remove("edited_at");remove("revision") }
                record.toString()
            }
        }
        val effectiveOverlay = if (meaning(freshOverlay) == meaning(previous?.speakerOverlay)) previous?.speakerOverlay else freshOverlay
        val next = candidate.copy(original = physical(candidate.original) { it.original },
            corrected = if (overlay == null) physical(candidate.corrected) { it.corrected } else checkNotNull(previous).corrected,
            speakerOverlay = effectiveOverlay, reading = if (overlay != null) previous?.reading else candidate.reading,
            minutes = candidate.minutes?.let { section -> physical(section) { it.minutes } },
            history = candidate.history?.let { section -> physical(section) { it.history } },
            predecessor = previous?.predecessor ?: staged?.predecessor)
        if (previous == null) return next
        val same = next.original == previous.original && next.corrected == previous.corrected && next.minutes == previous.minutes &&
            next.history == previous.history && next.minutesState == previous.minutesState && next.startedAt == previous.startedAt &&
            next.speakerOverlay == previous.speakerOverlay && next.recordingPeriod == previous.recordingPeriod && next.sourceTime == previous.sourceTime && next.title == previous.title &&
            (previous.recordingSources == null || previous.recordingSources == next.recordingSources)
        if (same && previous.transcriptHeader == next.transcriptHeader) return previous
        val linked = next.copy(predecessor = previous.key,
            linkedTranscript = (next.corrected == previous.corrected && previous.transcriptHeader == next.transcriptHeader) || overlay != null)
        if (linked.manifest.length <= 100_000) return linked
        // Exceptionally fragmented reuse can overflow the manifest field. Compact before making any writes.
        return candidate.copy(original=physical(candidate.original){null},corrected=physical(candidate.corrected){null},
            minutes=candidate.minutes?.let { physical(it){null} },history=candidate.history?.let { physical(it){null} },predecessor=linked.predecessor)
    }

    fun conversationKey(namespace: String, logical: String) = hash("$namespace|$logical")
    fun hash(text: String) = TosSigning.hash(text.toByteArray(Charsets.UTF_8))
    fun validKey(value: String) = value.matches(Regex("[a-f0-9]{64}"))
    fun fileClipAggregate(id: String) = id.startsWith("backfill:") && id.endsWith(":aggregate")

    fun turns(kind: Kind, turns: List<Turn>): Section {
        require(kind in setOf(Kind.ORIGINAL,Kind.CORRECTED) && turns.isNotEmpty() && turns.map { it.id }.toSet().size == turns.size)
        return pack(kind, turns.asSequence().flatMap { turn -> pieces(turn.header(), turn.text) })
    }

    /** Keep every previously captured raw fragment intact and add only newly settled turns. */
    fun extendOriginal(original: Section, turns: List<Turn>, onReusedEnglish: () -> Unit = {}): Section {
        require(original.kind == Kind.ORIGINAL && original.verified())
        val existing = original.parts.flatMap { part ->
            val body = JSONArray(part.payload)
            List(body.length(), body::getJSONObject)
        }
        val known = existing.mapTo(hashSetOf()) { it.getString("id") }
        val candidates = turns.filter { known.add(it.id) }
        val retained = candidates.filter {
            it.textSource == FILE_RETAINED_ENGLISH_SOURCE && it.positionKind == null && it.role == "PARTICIPANT"
        }
        val retainedIds = retained.mapTo(hashSetOf()) { it.id }
        fun anchor(turn: Turn) = Triple(turn.recording, turn.startSample, turn.endSample)
        val anchors = retained.mapTo(hashSetOf(), ::anchor)
        val originalsAtAnchor = if (anchors.isEmpty()) emptyMap() else existing.asSequence().filter { fragment ->
            fragment.getString("role") == "PARTICIPANT" && !fragment.has("position_kind") &&
                !fileClipAggregate(fragment.getString("id")) &&
                Triple(fragment.getString("recording"),fragment.getLong("start_sample"),fragment.getLong("end_sample")) in anchors
        }.groupBy { it.getString("id") }.values.groupBy { fragments ->
            val first = fragments.first()
            Triple(first.getString("recording"),first.getLong("start_sample"),first.getLong("end_sample"))
        }
        val added = candidates.filterNot { turn ->
            turn.id in retainedIds && originalsAtAnchor[anchor(turn)].orEmpty().any { fragments ->
                val ordered = fragments.sortedBy { it.getInt("offset_utf16") }
                var length = 0
                ordered.all { fragment ->
                    val text = fragment.getString("text")
                    val same = fragment.getInt("offset_utf16") == length && turn.text.startsWith(text,length)
                    length += text.length
                    same
                } && length == turn.text.length
            }.also { reused ->
                if (reused) onReusedEnglish()
            }
        }
        val unlabelledClips = existing.filter { fileClipAggregate(it.getString("id")) && !it.has("position_kind") }
        for (part in unlabelledClips) {
            part.put("position_kind", "FILE_CLIP_RANGE")
            if (!part.has("text_source")) part.put("text_source", "FILE_ASR")
        }
        if (added.isEmpty() && unlabelledClips.isEmpty()) return original
        return pack(Kind.ORIGINAL, existing.asSequence() + added.asSequence().flatMap { pieces(it.header(), it.text) })
    }

    /** Audit events are a separate section and can never be interpreted as current conversation turns. */
    fun history(events: List<cn.anran.aiassistant.direct.data.ConversationEdit>, scope: InboxHistoryScope): Section? {
        if (events.isEmpty()) return null
        require(events.map { it.logicalId }.toSet().size==1)
        require(events.zipWithNext().all { (a,b) -> a.id < b.id } && events.all(scope::allows))
        return pack(Kind.REVISION_HISTORY, events.asSequence().flatMap { event ->
            val header=JSONObject().put("id",hash(scope.revision+"|"+event.id)).put("sequence",event.id)
                .put("history_scope",scope.revision).put("after_sequence",scope.afterSequence).put("generation",event.generation).put("actor","HUMAN")
                .put("edit_kind",event.kind).put("logical",event.logicalId).put("recording",event.recordingId?:JSONObject.NULL)
                .put("utterance_id",event.utteranceId?:JSONObject.NULL).put("source_revision",event.sourceRevision?:JSONObject.NULL)
                .put("created_at_ms",event.createdAt)
            val value=JSONObject().put("before",event.beforeValue).put("after",event.afterValue).toString()
            pieces(header,value)
        })
    }

    /** Keep the complete saved summary JSON, including its section and array order. */
    fun minutes(output: String, finalInput: JSONObject): Section {
        require(runCatching {
            val parsed = JSONObject(output)
            finalInput.optString("stage") == "FINAL" && output == SummaryPolicy.encode(parsed) &&
                SummaryPolicy.validate(parsed, finalInput)
        }.getOrDefault(false)) { "INBOX_MINUTES_INVALID" }
        return pack(Kind.MINUTES, pieces(JSONObject().put("role", "TINGJIAN_MINUTES"), output))
    }

    private fun pieces(header: JSONObject, text: String): Sequence<JSONObject> = sequence {
        var offset = 0
        do {
            var end = minOf(text.length, offset + TEXT_UNITS)
            if (end < text.length && end > offset && Character.isHighSurrogate(text[end - 1]) &&
                Character.isLowSurrogate(text[end])) end--
            var fragment: JSONObject
            while (true) {
                fragment = JSONObject(header.toString()).put("offset_utf16", offset)
                    .put("text", text.substring(offset, end))
                if (fragment.toString().toByteArray(Charsets.UTF_8).size + 2 <= PAYLOAD_BYTES) break
                require(end - offset > 2) { "INBOX_SOURCE_METADATA_TOO_LARGE" }
                end = offset + (end - offset) / 2
                if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
            }
            yield(fragment)
            offset = end
        } while (offset < text.length)
    }

    private fun pack(kind: Kind, fragments: Sequence<JSONObject>): Section {
        val payloads = mutableListOf<String>()
        val packed = mutableListOf<String>()
        var bytes = 2
        for (fragment in fragments) {
            val value = fragment.toString()
            val size = value.toByteArray(Charsets.UTF_8).size
            if (packed.isNotEmpty() && bytes + size + 1 > PAYLOAD_BYTES) {
                payloads += packed.joinToString(",", "[", "]")
                packed.clear()
                bytes = 2
            }
            bytes += size + if (packed.isEmpty()) 0 else 1
            packed += value
        }
        if (packed.isNotEmpty()) payloads += packed.joinToString(",", "[", "]")
        require(payloads.isNotEmpty())
        val version = hash(payloads.joinToString("\n", transform = ::hash))
        return Section(kind, version, payloads.mapIndexed { index, value -> Part(kind, version, index, value) }, version)
    }
}
