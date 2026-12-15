package cn.anran.aiassistant.direct.summary

import android.content.Context
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import cn.anran.aiassistant.direct.project.EvidenceEvents
import cn.anran.aiassistant.direct.project.ProjectIndex
import cn.anran.aiassistant.direct.strategy.AnalysisSource
import cn.anran.aiassistant.direct.strategy.VocabularySources
import org.json.JSONArray
import org.json.JSONObject

/** Optional consumer of the first, already-authorized FINAL exchange. Never change summary cache
 * identities or saved MAP/REDUCE/FINAL input/output. A cache hit is not a reason to send again. */
internal class SummaryEvidence private constructor(private val epoch: Long, private val revision: Long) {
    private var verified = JSONArray()
    fun current(context: Context) = VocabularySources.reminders(context) &&
        VocabularySources.memoryEpoch(context) == epoch && VocabularySources.reminderRevision(context) == revision

    fun capture(raw: JSONArray?, references: Map<Int, SummaryCitation>, grounded: JSONObject,
                original: (SummaryCitation) -> String?) {
        verified = resolve(raw, references, grounded, original)
    }

    /** Called only in the accepted response's Room transaction. The job is still private until
     * the normal minutes publication commits for this version of the logical conversation. */
    fun attach(context: Context, job: LogicalSummaryJob, result: LogicalSummaryRequest): String {
        if (verified.length() == 0 || result.state != "COMPLETE" || result.kind != "FINAL" ||
            result.logicalId != job.logicalId || result.generation != job.generation ||
            !permitted(context, job) || !current(context)) return job.plan
        val plan = JSONObject(job.plan)
        if (plan.optString("final") != result.id) return job.plan
        plan.put(KEY, JSONObject().put("epoch", epoch).put("request", result.id).put("events", verified))
        return SummaryPolicy.encode(plan).takeIf { it.length <= 500 * 1024 } ?: job.plan
    }

    companion object {
        const val KEY = "local_import_evidence_v1"
        val prompt = "额外的project_facts只用本次最终保留的纪要引文。ref只填evidence.ref整数，不返回原话、source_id或revision。无把握留空。" +
            EvidenceEvents.DIMENSIONS + "最多2项。"

        fun schema(base: JSONObject): JSONObject {
            val copy = EvidenceEvents.schema(base)
            val item = copy.getJSONObject("properties").getJSONObject(EvidenceEvents.KEY).getJSONObject("items")
            val fields = item.getJSONObject("properties")
            listOf("source_id", "revision", "quote").forEach { fields.remove(it) }
            fields.put("ref", JSONObject().put("type", "integer"))
            item.put("required", JSONArray(fields.keys().asSequence().toList()))
            return copy
        }

        internal fun requested(selection: PostMeetingSelection, autoFeatures: Set<String>,
                               kind: String, attempts: Int, newImport: Boolean, enabled: Boolean) =
            enabled && newImport && kind == "FINAL" && attempts == 0 &&
                PostMeetingSettings.MINUTES in selection.eligible(autoFeatures)

        private fun permitted(context: Context, job: LogicalSummaryJob): Boolean {
            if (!VocabularySources.reminders(context) || !PostMeetingSettings.authorized(context, job.generation)) return false
            val db = LocalStore.get(context)
            if (!ProjectIndex(db.maintenance(), job.generation).eligible(job.logicalId) ||
                !PostMeetingSettings.isNew(context, job.logicalId, job.generation)) return false
            val parts = db.business().conversationSegmentsNow(job.logicalId)
            return requested(PostMeetingSelection.of(job), LogicalSummaries.autoFeatures(context), "FINAL", 0,
                parts.isNotEmpty() && parts.all { it.endReason == AudioImportRepository.IMPORTED }, true)
        }

        fun prepare(context: Context, job: LogicalSummaryJob, pending: LogicalSummaryRequest): SummaryEvidence? {
            if (pending.kind != "FINAL" || pending.attempts != 0 || pending.logicalId != job.logicalId ||
                pending.generation != job.generation || JSONObject(job.plan).optString("final") != pending.id) return null
            val rev = VocabularySources.reminderRevision(context)
            return if (permitted(context, job)) SummaryEvidence(VocabularySources.memoryEpoch(context), rev) else null
        }

        /** Resolve request-local reference numbers only after the existing summary validators run.
         * Cropped fragments, invented IDs and items missing from the final minutes are discarded. */
        fun resolve(raw: JSONArray?, references: Map<Int, SummaryCitation>, grounded: JSONObject,
                    original: (SummaryCitation) -> String?): JSONArray {
            if (raw == null || raw.length() !in 1..2 || SummaryPolicy.isPartial(grounded)) return JSONArray()
            val result = JSONArray()
            val retained = citations(grounded)
            for (i in 0 until raw.length()) runCatching {
                val item = JSONObject(raw.getJSONObject(i).toString())
                val ref = item.remove("ref") as? Int ?: return@runCatching
                require(!item.has("quote") && !item.has("source_id") && !item.has("revision"))
                val cite = references[ref]?.takeIf { it in retained } ?: return@runCatching
                item.put("source_id", cite.source).put("revision", cite.revision).put("quote", cite.quote)
                if (valid(item, cite, original(cite))) result.put(item)
            }
            return result
        }

        fun valid(item: JSONObject, cite: SummaryCitation, text: String?): Boolean {
            if (text == null || item.optString("quote") != cite.quote) return false
            val source = AnalysisSource(cite.source, cite.revision, text)
            return EvidenceEvents.verified(JSONArray().put(item), listOf(source), setOf(cite.source)).length() == 1
        }

        fun citations(grounded: JSONObject): Set<SummaryCitation> {
            val minutes = JSONObject(SummaryClaimPolicy.curate(grounded).toString())
                .put("tasks", JSONArray()).put("people", JSONArray())
            return SummaryPolicy.citations(minutes).toSet()
        }
    }
}
