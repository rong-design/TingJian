package cn.anran.aiassistant.direct.identity

import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.IdentityAssignment
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.data.Recording

/** Verify the named cloud candidate against its reviewed reference. Never choose a different person. */
internal object StreamVoiceReviewPolicy {
    private const val SECOND = 16_000L
    private const val WINDOW = 2 * SECOND
    const val COPY_RECEIPT = "X|signal1|"
    const val SUPPORTED_RECEIPT = "1|signal1|"

    // Old copy rejections included shared silence. Keep withholding the name until an
    // eligible review actually checks it again, without invalidating other verdicts.
    fun currentReceipt(raw:String?,stamp:String):Boolean =
        raw == SUPPORTED_RECEIPT+stamp || raw == "0|$stamp" || raw == "U|$stamp" || raw == COPY_RECEIPT+stamp

    fun requiresLocalReview(source: String?): Boolean = source == "CLOUD_STREAM" || source == "CLOUD_FILE"

    fun verifiedName(source: String?, row: String, supported: Set<String>): Boolean =
        !requiresLocalReview(source) || row in supported

    fun directNameMayProvideBackground(decision: HistorySpeakerDecision): Boolean =
        decision.speaker is ConversationSpeaker.Person && decision.inheritedFrom.isEmpty() &&
            !decision.withheldByLocalReview && !decision.overlapsAssistantPlayback && !decision.containsOverlap && !decision.legacyCloudName

    /** Missing evidence is not an acoustic veto. Old same-assignment vetoes remain effective without a WAV. */
    fun storedVeto(raw:String?,row:Utterance,a:IdentityAssignment,sample:VoiceSample?):Boolean {
        if(raw==null||sample==null||!(raw.startsWith("0|")||raw.startsWith("X|")))return false
        val modern=raw.startsWith("0|v3|")||raw.startsWith("X|v3|")||raw.startsWith(COPY_RECEIPT+"v3|")
        val old=raw.startsWith("0|v2|")||raw.startsWith("X|v2|")
        if(!modern&&!old)return false
        return sameAssignment(raw,row,a,sample,modern)
    }

    fun detachedDisplayReceipt(raw:String,row:Utterance,a:IdentityAssignment,sample:VoiceSample,targetStamp:String):Boolean {
        if(sample.recordingId.isNotEmpty() || !row.final || row.hidden || a.sampleId!=sample.id ||
            a.personId!=sample.personId || a.generation!=sample.generation) return false
        if(!raw.startsWith("1|v3|$targetStamp|") && !raw.startsWith(SUPPORTED_RECEIPT+"v3|$targetStamp|"))return false
        return sameAssignment(raw,row,a,sample,true)
    }

    private fun sameAssignment(raw:String,row:Utterance,a:IdentityAssignment,sample:VoiceSample,modern:Boolean):Boolean {
        if(a.audioStart!=row.startSample||a.audioEnd!=row.endSample)return false
        val fields=raw.split('|').takeLast(if(modern)14 else 8)
        val reviewedRevision=fields.firstOrNull()?.toIntOrNull()?:return false
        // A text-only correction increments the transcript revision, but preserves this assignment and PCM range.
        if(reviewedRevision !in a.sourceRevision..row.revision)return false
        val retainedHash=if(sample.pcmHash.isEmpty()&&sample.recordingId.isEmpty()&&sample.startSample==0L&&sample.endSample==0L)
            raw.substringAfterLast('|').takeIf{it.matches(Regex("[a-f0-9]{64}"))} ?: return false else sample.pcmHash
        val suffix=if(modern)
            listOf(reviewedRevision,row.startSample,row.endSample,a.source,a.revision,a.generation,sample.id,sample.personId,
                sample.consentVersion,sample.consentAt,sample.reviewedAt,sample.providerId,sample.voiceConfigId,retainedHash)
        else
            listOf(reviewedRevision,row.startSample,row.endSample,a.revision,sample.id,sample.personId,sample.consentVersion,retainedHash)
        return raw.endsWith("|"+suffix.joinToString("|"))
    }

    fun compatible(named:Set<String>,enforced:Set<String>,supported:Set<String>,vetoed:Set<String>):Set<String> =
        named-enforced-supported-vetoed

    fun rejectedAssignments(vetoed:Set<String>,receipts:Map<String,String?>,assignments:Map<String,IdentityAssignment>) =
        vetoed.filter{receipts[it]?.startsWith("0|")==true}.associateWith(assignments::getValue)

    fun vetoes(rows:List<Utterance>,assignments:Map<String,IdentityAssignment>,receipts:Map<String,String?>,
               loadSample:(String)->VoiceSample?):Set<String>{
        val samples=mutableMapOf<String,VoiceSample?>()
        return rows.mapNotNullTo(mutableSetOf()){row->
            val raw=receipts[row.id]?:return@mapNotNullTo null
            if(!raw.startsWith("0|")&&!raw.startsWith("X|"))return@mapNotNullTo null
            val a=assignments[row.id]?:return@mapNotNullTo null
            val id=a.sampleId?:return@mapNotNullTo null
            if(!samples.containsKey(id))samples[id]=loadSample(id)
            row.id.takeIf{storedVeto(raw,row,a,samples[id])}
        }
    }

    fun currentCloudTurn(row: Utterance, assignment: IdentityAssignment?, recording: String,
                          generation: Long, conflicting: Boolean): Boolean =
        row.recordingId == recording && requiresLocalReview(assignment?.source) &&
            IdentityPolicy.currentCloudCandidate(row, assignment, generation, conflicting)

    /** A file response is a second proposal, not an independent local verification receipt. */
    fun unverified(named: Set<String>, assignments: Map<String, IdentityAssignment>, supported: Set<String>): Set<String> =
        named.filterTo(mutableSetOf()) { !verifiedName(assignments[it]?.source,it,supported) }

    fun registration(length: Long): List<SampleRange> {
        if (length !in 5 * SECOND..30 * SECOND) return emptyList()
        return listOf(length / 4, length * 3 / 4).map { SampleRange(it - SECOND, it + SECOND) }
    }

    fun utterance(start: Long, end: Long): List<SampleRange> {
        if (start < 0 || end <= start || end - start < SECOND) return emptyList()
        val length = end - start
        if (length <= WINDOW) return listOf(SampleRange(start, end))
        return listOf(start, start + (length - WINDOW) / 2, end - WINDOW).distinct()
            .map { SampleRange(it, it + WINDOW) }
    }

    fun separateSource(sampleRecording: String, sample: SampleRange, turnRecording: String, turn: SampleRange): Boolean =
        sampleRecording != turnRecording || sample.end <= turn.start || turn.end <= sample.start

    fun referenceAvailable(source:Recording,sample:VoiceSample,hasConfirmedClip:()->Boolean):Boolean {
        if (source.id != sample.recordingId || sample.startSample < 0 || registration(sample.endSample - sample.startSample).isEmpty()) return false
        if (source.endedAt != null) return sample.endSample <= source.samples
        return source.endReason == "ACTIVE" && sample.state == "READY" && sample.reviewedAt != null &&
            sample.deleteRequestedAt == null && !sample.providerId.isNullOrBlank() && hasConfirmedClip()
    }

    fun newlyRejected(previous:String?,stamp:String,verdict:String,sealed:Boolean,source:String,legacyStamp:String?=null):Boolean =
        source=="CLOUD_STREAM" && sealed && verdict=="0|" && previous!="0|$stamp" &&
            (legacyStamp==null || previous!="0|$legacyStamp")

    fun supports(references: List<ShortVoiceReviewPolicy.Embedding>, probes: List<ShortVoiceReviewPolicy.Embedding>): Boolean {
        if (references.size != 2 || probes.isEmpty()) return false
        // Each part of a long turn must be supported by the same reviewed voice crop.
        return references.any { reference -> probes.all { probe ->
            cosine(probe.eres, reference.eres) >= .45 && cosine(probe.camp, reference.camp) >= .35
        } }
    }

    internal fun cosine(first: FloatArray, second: FloatArray): Double {
        if (first.isEmpty() || first.size != second.size) return Double.NaN
        // LocalVoiceEncoders already normalizes each embedding.
        var result = 0.0
        for (index in first.indices) result += first[index].toDouble() * second[index]
        return result
    }
}

/** Monotonic deadlines for transient failures. A fresh audio/assignment version starts a new sequence. */
internal class StreamVoiceRetries {
    private data class Failure(val stamp: String, val count: Int, val next: Long)
    private val failures = LinkedHashMap<String,Failure>()
    fun ready(key: String, stamp: String, now: Long): Boolean {
        val previous = failures[key] ?: return true
        return previous.stamp != stamp || now >= previous.next
    }
    fun success(key: String) { failures.remove(key) }
    fun failed(key: String, stamp: String, now: Long): Long? {
        val prior = failures[key]?.takeIf { it.stamp == stamp }
        val count = (prior?.count ?: 0) + 1
        val delay = listOf(1500L, 5000L, 15_000L).getOrNull(count-1)
        failures[key] = Failure(stamp,count,if (delay == null) Long.MAX_VALUE else now + delay)
        while (failures.size > 4096) failures.remove(failures.keys.first())
        return delay
    }
}
