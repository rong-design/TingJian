package cn.anran.aiassistant.direct.project

import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.TranscriptReducer
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.strategy.LiveEvidence
import cn.anran.aiassistant.direct.summary.SummaryOutput
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import java.time.Instant
import java.time.ZoneId

/** Stable local identifiers only. Never use the model's topic, person or project name as a key. */
internal data class EvidenceMatter(val projectId: String, val matterId: String)

internal data class EvidenceVersion(
    val generation: Long,
    val matter: EvidenceMatter,
    val logicalId: String,
    val recordingId: String,
    val utteranceId: String,
    val revision: Int,
    // Bump when the project's link, verified identity, related context or permission changes.
    val basisRevision: Long,
)

/** Sources are resolved locally by the owner on each read. No audio path or full transcript escapes. */
internal data class EvidenceSource(
    val projectId: String,
    val projectName: String,
    val title: String,
    val generation: Long,
    val basisRevision: Long,
    val recording: Recording,
    val row: Utterance,
    val verifiedSpeaker: String? = null,
) {
    fun resolve(fact: EvidenceFact, zone: ZoneId, live: Boolean): EvidenceReference? {
        val version = fact.version
        if (version.generation != generation || version.basisRevision != basisRevision ||
            version.matter.projectId != projectId || projectName.isBlank() || title.isBlank() && !live ||
            recording.id != version.recordingId || recording.logicalId.ifBlank { recording.id } != version.logicalId ||
            recording.endReason.startsWith("VOICE_SAMPLE") || row.recordingId != recording.id ||
            row.id != version.utteranceId || row.revision != version.revision || row.hidden ||
            !row.final || !TranscriptReducer.hasAudioAnchor(row)
        ) return null
        if (recording.endedAt == null) {
            // A growing WAV is only a text source for the current turn, never a history playback target.
            if (!live) return null
        } else if (row.endSample > recording.samples) return null
        if (recording.startedAt <= 0 || recording.startedAt + row.startSample / 16 != fact.spokenAt) return null

        val evidence = fact.anchor
        if (evidence.quote.isBlank() || evidence.quote.length > 4000 || evidence.revision != version.revision ||
            evidence.utteranceId != row.id || !matches(evidence, fact.fromSummary, fact)
        ) return null
        val date = Instant.ofEpochMilli(fact.spokenAt).atZone(zone).toLocalDate()
        return EvidenceReference(
            version, row.startSample, row.endSample, evidence, verifiedSpeaker?.takeIf { it.isNotBlank() },
            "来源项目 $projectName · $date · ${title.ifBlank { "当前对话" }}",
        )
    }

    // StrategyAnalysis splits UTF-16 by 4000. SummaryPolicy additionally protects surrogate pairs.
    // Text offsets identify a part, never an audio interval.
    private fun matches(anchor: LiveEvidence, fromSummary: Boolean, fact: EvidenceFact): Boolean {
        val full = row.displayText
        val start = if (full.length <= 4000) {
            if (anchor.sourceId != row.id) return false
            0
        } else {
            val i = anchor.sourceId.substringAfter("#part:", "").toIntOrNull() ?: return false
            if (i < 0 || anchor.sourceId != "${row.id}#part:$i") return false
            if (fromSummary) {
                val parts = SummaryPolicy.parts(full)
                if (i !in parts.indices) return false
                parts.subList(0, i).sumOf { it.length }
            } else {
                if (i > full.lastIndex / 4000) return false
                i * 4000
            }
        }
        var end = minOf(start + 4000, full.length)
        if (fromSummary && end < full.length && Character.isSurrogatePair(full[end - 1], full[end])) end--
        val part = full.substring(start, end)
        var at = part.indexOf(anchor.quote)
        while (at >= 0) {
            val begin = start + at
            val after = begin + anchor.quote.length
            if (SummaryOutput.hasTokenBoundaries(full, begin, after)) {
                if (fact.amount == null || fact.terms == null) return true
                val offset = fact.measureOffset(fact.amount, fact.terms.unit)
                if (offset < 0) return false
                val number = begin + offset
                val endNumber = number + fact.amount.length
                val suffix = full.substring(endNumber).trimStart()
                if (SummaryOutput.hasTokenBoundaries(full, number, endNumber) &&
                    suffix.startsWith(fact.terms.unit) &&
                    suffix.substring(fact.terms.unit.length).trimStart().firstOrNull()?.let {
                        it in "，。；、,;！!\n"
                    } != false) return true
            }
            at = part.indexOf(anchor.quote, at + 1)
        }
        return false
    }
}

internal data class EvidenceReference(
    val version: EvidenceVersion,
    val startSample: Long,
    val endSample: Long,
    val anchor: LiveEvidence,
    val speaker: String?,
    val sourceLabel: String,
) {
    val quote get() = anchor.quote
}
