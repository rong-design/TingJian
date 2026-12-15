package cn.anran.aiassistant.direct.strategy

import cn.anran.aiassistant.direct.data.AnalysisRun
import cn.anran.aiassistant.direct.data.Recording
import org.json.JSONArray
import org.json.JSONObject

internal data class LiveAnalysisBatch(val fresh: List<AnalysisSource>, val sources: List<AnalysisSource>)
internal data class LiveEvidence(val sourceId: String, val revision: Int, val quote: String) {
    val utteranceId get() = sourceId.substringBefore("#part:")

    fun matches(source: AnalysisSource): Boolean =
        source.id == sourceId && source.revision == revision && quote in source.text

    companion object {
        fun read(item: JSONObject): LiveEvidence = LiveEvidence(
            item.getString("source_id"), item.getInt("revision"), item.getString("quote"),
        ).also { require(it.sourceId.isNotBlank() && it.revision > 0 && it.quote.isNotBlank() && it.quote.length <= 4000) }
    }
}

internal data class LivePoint(val topic: String, val text: String, val evidence: List<LiveEvidence>, val run: AnalysisRun,
                              val previous:LivePoint?=null)
internal data class LiveSourceOrigin(val recording: String, val startedAt: Long, val sample: Long) {
    fun order(revision: Int) = LiveSourceOrder(startedAt, recording, sample, revision)
    fun json() = JSONObject().put("recording", recording).put("started_at", startedAt).put("sample", sample)
}
internal data class LiveSourceOrder(val startedAt: Long, val recording: String, val sample: Long, val revision: Int) : Comparable<LiveSourceOrder> {
    override fun compareTo(other: LiveSourceOrder) = compareValuesBy(this, other, { it.startedAt }, { it.recording }, { it.sample }, { it.revision })
}

internal object LiveAnalysis {
    private const val CONTEXT_SAMPLES = 120L * 16_000
    const val TOPIC_LOOKBACK_MS=600_000L
    const val TOPIC_LOOKBACK_TURNS=64
    const val NEW_SOURCES = "new_source_ids"
    const val SOURCE_ORIGINS = "local_source_origins"
    private val whitespace = Regex("\\s+")

    fun origin(policy: JSONObject, id: String): LiveSourceOrigin? = policy.optJSONObject(SOURCE_ORIGINS)?.optJSONObject(id.substringBefore("#part:"))?.let {
        LiveSourceOrigin(it.getString("recording"), it.getLong("started_at"), it.getLong("sample"))
    }

    fun continuous(endReason: String, endedAt: Long?, nextStart: Long): Boolean =
        endReason in setOf("ROTATED", "LOCAL_OUTPUT", "OUTPUT_CUE") && endedAt != null && nextStart - endedAt in 0..120_000

    fun previousParts(records:List<Recording>,current:Recording):List<Recording>{
        val index=records.indexOfFirst{it.id==current.id}
        if(index<=0)return emptyList()
        var next=current
        return records.subList(0,index).asReversed().takeWhile{earlier->
            val keep=earlier.logicalId.ifBlank{earlier.id}==current.logicalId.ifBlank{current.id}&&
                continuous(earlier.endReason,earlier.endedAt,next.startedAt)&&
                requireNotNull(earlier.endedAt)>=current.startedAt-TOPIC_LOOKBACK_MS
            next=earlier
            keep
        }
    }

    /** Model state uses a request-local alias and evidence already in this request. */
    fun topicHint(alias: String, evidence: LiveEvidence, sources: List<AnalysisSource>): JSONObject? =
        sources.firstOrNull(evidence::matches)?.let {
            JSONObject().put("topic", alias).put("source_id", it.id).put("quote", evidence.quote.take(160))
        }

    fun batch(fresh: List<AnalysisSource>, ordered: List<AnalysisSource>, startSample: (AnalysisSource) -> Long): LiveAnalysisBatch? {
        val incoming = AnalysisPolicy.chunks(fresh, maxChars = 4800, maxTurns = 12).firstOrNull() ?: return null
        val first = incoming.first()
        val start = startSample(first)
        var charsLeft = 8000 - incoming.sumOf { it.text.length }
        val before=ordered.takeWhile { it != first }.takeLast(TOPIC_LOOKBACK_TURNS)
        val earlier = before.asReversed().asSequence()
            .filter { startSample(it) in (start-CONTEXT_SAMPLES)..start }
            .take(8)
            .takeWhile { source ->
                val fits = source.text.length <= charsLeft
                if(fits)charsLeft -= source.text.length
                fits
            }.toList().asReversed()
        val remaining=minOf(2,20-incoming.size-earlier.size)
        if(remaining<=0 || charsLeft<=0)return LiveAnalysisBatch(incoming,earlier+incoming)
        val words=incoming.flatMapTo(mutableSetOf()){topicTerms(it.text)}
        val related=before.asReversed().asSequence().filter{
            it !in earlier && it.text.length<=charsLeft && startSample(it) in (start-TOPIC_LOOKBACK_MS*16)..start
        }.map{source->source to topicTerms(source.text).count{it in words}}.filter{it.second>0}
            .sortedByDescending{it.second}.filter{(source,_)->
                (source.text.length<=charsLeft).also{fits->if(fits)charsLeft-=source.text.length}
            }.take(remaining).map{it.first}.toSet()
        return LiveAnalysisBatch(incoming,before.filter{it in related || it in earlier}+incoming)
    }

    private val topicWords=Regex("[\\p{IsHan}]{3,}|[a-zA-Z][a-zA-Z0-9_-]{2,}")
    private fun topicTerms(text:String):Set<String> = topicWords.findAll(text).flatMap{match->
        if(match.value.first().code<128)sequenceOf(match.value.lowercase())
        else match.value.windowed(3).asSequence()
    }.toSet()

    fun freshFromRun(run: AnalysisRun, sources: List<AnalysisSource>): List<AnalysisSource> {
        val markers = runCatching { JSONObject(run.policy).optJSONArray(NEW_SOURCES) }.getOrNull() ?: return sources
        val ids = List(markers.length(), markers::getString).toSet()
        return sources.filter { it.id in ids }
    }

    fun evidence(item: JSONObject): List<LiveEvidence> {
        val primary = LiveEvidence.read(item)
        val related = if (item.has("related_sources")) item.getJSONArray("related_sources") else JSONArray()
        require(related.length() <= 2)
        val references = listOf(primary) + List(related.length()) { LiveEvidence.read(related.getJSONObject(it)) }
        require(references.map { it.sourceId }.distinct().size == references.size)
        return references
    }

    /** Keep the first position of each topic. A stale update cannot resurrect an older decision. */
    fun points(runs: List<AnalysisRun>, legacyOrigin: (LiveEvidence) -> LiveSourceOrigin? = { null }, limit: Int = 12,
               includePrevious:Boolean=false, valid: (LivePoint) -> Boolean): List<LivePoint> {
        require(limit >= 0)
        val topics = linkedMapOf<String, Pair<LiveSourceOrder, LivePoint?>>()
        val versions = mutableMapOf<String,MutableList<Pair<LiveSourceOrder,LivePoint>>>()
        for (run in runs.sortedWith(compareBy<AnalysisRun> { it.createdAt }.thenBy { it.id })) {
            if (run.kind != "REALTIME" || run.state !in setOf("COMPLETE", "STALE")) continue
            for (point in recordedPoints(run)) {
                val order = sourceOrder(point, legacyOrigin)
                if(includePrevious && run.state=="COMPLETE")versions.getOrPut(point.topic){ mutableListOf() }.add(order to point)
                if (topics[point.topic]?.first?.let { order < it } != true) {
                    topics[point.topic] = order to point.takeIf { run.state == "COMPLETE" && valid(it) }
                }
            }
        }
        val retained=if(topics.size<=limit)null else topics.entries.filter{it.value.second!=null}
            .sortedBy{it.value.first}.takeLast(limit).mapTo(mutableSetOf()){it.key}
        return topics.filterKeys{retained==null||it in retained}.values.mapNotNull { (order,point) ->
            if(point==null || !includePrevious)point else {
                val prior=versions[point.topic].orEmpty().asSequence().filter { (stamp,candidate) ->
                    stamp<order && candidate.text!=point.text && candidate.evidence.first().utteranceId!=point.evidence.first().utteranceId
                }.sortedByDescending { it.first }.map { it.second }.firstOrNull(valid)
                point.copy(previous=prior)
            }
        }
    }

    /** Presentation recency follows speech, not the order in which cloud requests finish. */
    fun latestPoint(points: List<LivePoint>, legacyOrigin: (LiveEvidence) -> LiveSourceOrigin? = { null }): LivePoint? =
        points.maxWithOrNull(compareBy<LivePoint> { sourceOrder(it, legacyOrigin) }
            .thenBy { it.run.createdAt }.thenBy { it.run.id }.thenBy { it.topic })

    fun sourceOrder(point: LivePoint, legacyOrigin: (LiveEvidence) -> LiveSourceOrigin?): LiveSourceOrder {
        val primary = point.evidence.first()
        val run = point.run
        val origin = runCatching { origin(JSONObject(run.policy), primary.sourceId) }.getOrNull()
            ?: legacyOrigin(primary) ?: LiveSourceOrigin(run.recordingId, run.createdAt, 0)
        return origin.order(primary.revision)
    }

    fun recordedPoints(run: AnalysisRun): List<LivePoint> {
        if (run.kind != "REALTIME" || run.state !in setOf("COMPLETE", "STALE", "RESTORED_REVIEW")) return emptyList()
        val items = runCatching { JSONObject(run.result).getJSONArray("keypoints") }.getOrNull() ?: return emptyList()
        return (0 until items.length()).mapNotNull { index ->
            runCatching {
                val item = items.getJSONObject(index)
                val topic = RuleInheritance.topic(item.getString("topic"))
                val text = item.getString("text")
                require(topic.isNotBlank() && text.isNotBlank())
                LivePoint(topic, text, evidence(item), run)
            }.getOrNull()
        }
    }

    fun mayRepeatAlert(previous: String, previousQuote: String, incoming: String, incomingQuote: String, changed: Boolean): Boolean =
        changed && normalize(previous) != normalize(incoming) && normalize(previousQuote) != normalize(incomingQuote)

    fun sameRuleFact(previous:String,incoming:String):Boolean =
        LocalRuleEngine.normalize(previous).trim()==LocalRuleEngine.normalize(incoming).trim()

    private fun normalize(text: String) = whitespace.replace(RuleInheritance.topic(text), "").trimEnd('。','！','!','？','?','，',',','；',';')
}
