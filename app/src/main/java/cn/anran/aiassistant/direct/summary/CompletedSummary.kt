package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import org.json.JSONException
import org.json.JSONObject

/** Read complete cloud-authored batches in their original order without publishing a FINAL. */
internal fun savedMinutesBatches(
    job: LogicalSummaryJob, request: (String) -> LogicalSummaryRequest?,
    currentText: (SummaryCitation) -> String?,
): List<JSONObject> {
    val ids = JSONObject(job.plan).getJSONArray("maps")
    require(ids.length() in 1..512)
    val seen = mutableSetOf<String>()
    return List(ids.length()) { index ->
        val id = ids.getString(index)
        val row = checkNotNull(request(id))
        require(seen.add(id) && row.id == id && row.state == "COMPLETE" && row.kind == "MAP" &&
            row.logicalId == job.logicalId && row.generation == job.generation && row.model == job.model &&
            row.configRevision == job.configRevision && row.providerFingerprint == job.providerFingerprint)
        val input = JSONObject(row.input)
        val result = JSONObject(row.output)
        require(input.getString("stage") == "MAP" && SummaryPolicy.validate(result, input) &&
            SummaryOutput.originalIssue(result, currentText) == null)
        result
    }
}

internal fun completedSummaryResult(
    store: LocalStore, job: LogicalSummaryJob, logical: String, generation: Long, allowHistoricalEvidence: Boolean = false,
): JSONObject? {
    if (job.logicalId != logical || job.generation != generation) return null
    val request = job.finalRequestId?.let(store.summaries()::request) ?: return null
    if (request.logicalId != logical || request.generation != generation || request.kind != "FINAL" ||
        !summaryResultAvailable(job.state, request.state, allowHistoricalEvidence) || request.configRevision != job.configRevision ||
        request.model != job.model || request.providerFingerprint != job.providerFingerprint
    ) return null
    return try {
        val input = JSONObject(request.input)
        val output = JSONObject(request.output)
        output.takeIf { input.optString("stage") == "FINAL" && SummaryPolicy.validate(it, input) }
    } catch (_: JSONException) {
        null
    }
}

internal fun summaryResultAvailable(jobState: String, requestState: String, allowHistoricalEvidence: Boolean): Boolean {
    if (jobState in setOf("COMPLETE", "RESTORED_HISTORY")) return requestState == jobState
    return allowHistoricalEvidence && jobState in setOf("STALE", "RESTORED_UNCONFIRMED", "RESTORED_INVALID_HISTORY") &&
        requestState in setOf("COMPLETE", "RESTORED_HISTORY", "RESTORED_INVALID_HISTORY")
}

/** Recover the original source parts through the selected FINAL and its saved reduction inputs. */
internal fun completedSummaryMapSources(
    job: LogicalSummaryJob, request: (String) -> LogicalSummaryRequest?,
): Set<SummarySource> = runCatching {
    val finalId = checkNotNull(job.finalRequestId)
    val planned = JSONObject(job.plan).getJSONArray("maps")
    require(planned.length() in 1..512)
    val expectedLeaves = (0 until planned.length()).map(planned::getString).toSet()
    require(expectedLeaves.size == planned.length())
    val pending = ArrayDeque<Pair<String, JSONObject?>>()
    pending.add(finalId to null)
    val visited = mutableSetOf<String>()
    val leaves = mutableSetOf<String>()
    val sources = mutableSetOf<SummarySource>()
    // Restore may flag a finished node when one original changed. Readers still check each relevant source.
    val savedOutputStates = setOf("COMPLETE", "RESTORED_HISTORY", "RESTORED_INVALID_HISTORY")
    while (pending.isNotEmpty()) {
        val (id, embedded) = pending.removeFirst()
        require(visited.size < 1_024 && visited.add(id))
        val node = checkNotNull(request(id))
        require(node.id == id && node.logicalId == job.logicalId && node.generation == job.generation &&
            node.configRevision == job.configRevision && node.providerFingerprint == job.providerFingerprint &&
            node.model == job.model && node.state in savedOutputStates)
        require(if (embedded == null) node.kind == "FINAL" else node.kind == "REDUCE" || node.kind == "MAP")
        val input = JSONObject(node.input)
        val output = JSONObject(node.output)
        require(input.optString("stage") == node.kind && SummaryPolicy.validate(output, input))
        if (embedded != null) require(SummaryPolicy.encode(output) == SummaryPolicy.encode(embedded))
        if (node.kind == "MAP") {
            require(id in expectedLeaves)
            leaves.add(id)
            sources.addAll(SummaryPolicy.allowed(input))
        } else {
            val children = input.getJSONArray("nodes")
            require(children.length() <= 512 && visited.size + pending.size + children.length() <= 1_024)
            for (index in 0 until children.length()) {
                val child = children.getJSONObject(index)
                pending.addLast(child.getString("id") to child.getJSONObject("result"))
            }
        }
    }
    require(leaves == expectedLeaves)
    sources
}.getOrDefault(emptySet())

internal data class SummaryAudioSource(val recording: Recording, val turn: Utterance)

internal data class DisplayedSummaryReference(
    val logicalId: String, val generation: Long, val epoch: Long,
    val jobId: String, val requestId: String, val itemId: String, val citation: SummaryCitation,
) {
    fun belongsTo(job: LogicalSummaryJob) = job.logicalId == logicalId && job.generation == generation &&
        jobId == job.id && requestId == job.finalRequestId
}

/** Resolve the displayed citation itself. A newer summary or an alternate citation must not replace it. */
internal fun LocalStore.checkedSummaryReference(reference: DisplayedSummaryReference): SummaryAudioSource? {
    val job = summaries().job(reference.jobId)?.takeIf(reference::belongsTo) ?: return null
    val result = completedSummaryResult(this, job, reference.logicalId, reference.generation, allowHistoricalEvidence = true)
        ?: return null
    if (reference.citation !in summaryItemCitations(result, reference.itemId)) return null
    return summaryAudioSource(reference.logicalId, reference.citation)
}

internal fun summaryItemCitations(result: JSONObject, itemId: String): List<SummaryCitation> {
    val field = itemId.substringBefore(':')
    if (field !in SummaryPolicy.fields) return emptyList()
    val index = itemId.substringAfter(':', "").toIntOrNull() ?: return emptyList()
    val items = result.getJSONArray(field)
    if (itemId != "$field:$index" || index !in 0 until items.length()) return emptyList()
    val citations = items.getJSONObject(index).getJSONArray("citations")
    return (0 until citations.length()).map { SummaryPolicy.citation(citations.getJSONObject(it)) }
}

internal fun LocalStore.summaryAudioSource(logical: String, cite: SummaryCitation): SummaryAudioSource? {
    val recording = recordings().find(cite.recording) ?: return null
    val row = speech().row(cite.source.substringBefore("#part:")) ?: return null
    return checkSummaryAudioSource(logical, cite, recording, row)
}

internal fun checkSummaryAudioSource(
    logical: String, cite: SummaryCitation, recording: Recording, row: Utterance,
): SummaryAudioSource? {
    if (recording.id != cite.recording || recording.logicalId.ifBlank { recording.id } != logical ||
        recording.endReason.startsWith("VOICE_SAMPLE") || recording.endedAt == null ||
        row.endSample > recording.samples || !matchesSummaryCitation(cite, row)
    ) return null
    return SummaryAudioSource(recording, row)
}

internal fun matchesSummaryCitation(cite: SummaryCitation, row: Utterance): Boolean {
    if (row.id != cite.source.substringBefore("#part:") || row.recordingId != cite.recording || !row.final ||
        row.hidden || !TranscriptReducer.hasAudioAnchor(row) || row.revision != cite.revision
    ) return false
    val text = if (cite.source.contains("#part:")) {
        val part = cite.source.substringAfter("#part:").toIntOrNull() ?: return false
        SummaryPolicy.parts(row.displayText).getOrNull(part) ?: return false
    } else row.displayText
    return text.contains(cite.quote)
}
