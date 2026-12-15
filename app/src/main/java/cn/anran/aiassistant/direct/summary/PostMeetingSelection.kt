package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.summary.PostMeetingSettings.CHAPTERS
import cn.anran.aiassistant.direct.summary.PostMeetingSettings.MAP
import cn.anran.aiassistant.direct.summary.PostMeetingSettings.MINUTES
import cn.anran.aiassistant.direct.summary.PostMeetingSettings.TASKS
import org.json.JSONArray
import org.json.JSONObject

/** Local consumers are deliberately absent from provider inputs and request identities. */
internal data class PostMeetingSelection(
    val manual: Set<String> = emptySet(),
    val automatic: Set<String> = emptySet(),
    val published: Set<String> = emptySet(),
) {
    val requested get() = manual + automatic + published
    fun eligible(enabled: Set<String>) = manual + automatic.intersect(enabled)
    fun join(features: Set<String>, auto: Boolean): PostMeetingSelection {
        require(features.isNotEmpty() && ALL.containsAll(features))
        return if (auto) copy(automatic = automatic + features) else copy(manual = manual + features)
    }

    fun finish(enabled: Set<String>): PostMeetingSelection =
        PostMeetingSelection(published = published + eligible(enabled))

    fun write(plan: JSONObject): JSONObject {
        plan.put("manualOutputs", JSONArray(manual.sorted()))
        plan.put("autoOutputs", JSONArray(automatic.sorted()))
        plan.put("publishedOutputs", JSONArray(published.sorted()))
        // Indexed by the existing DAO queries without relying on a particular Android JSON1 build.
        if (MINUTES in requested) plan.remove("hiddenMinutes") else plan.put("hiddenMinutes", true)
        return plan
    }

    companion object {
        val ALL = setOf(MINUTES, TASKS, CHAPTERS, MAP)
        private val legacy = setOf(MINUTES, TASKS)

        fun read(plan: JSONObject, completed: Boolean): PostMeetingSelection {
            fun names(field: String) = plan.optJSONArray(field)?.let { rows ->
                ALL.intersect(List(rows.length()) { rows.optString(it) }.toSet())
            }.orEmpty()
            // Legacy work has no continuing permission to send, but its saved outputs remain readable.
            if (!plan.has("publishedOutputs")) return if (completed) PostMeetingSelection(published = legacy)
                else PostMeetingSelection()
            return PostMeetingSelection(names("manualOutputs"), names("autoOutputs"), names("publishedOutputs"))
        }

        fun of(job: LogicalSummaryJob) = read(JSONObject(job.plan), job.finalRequestId != null)

        fun visible(job: LogicalSummaryJob, feature: String): Boolean = runCatching {
            val plan = JSONObject(job.plan)
            if (!plan.has("publishedOutputs")) feature in legacy
            else feature in read(plan, job.finalRequestId != null).requested
        }.getOrDefault(false)

        fun partial(job: LogicalSummaryJob?) = job != null &&
            runCatching { JSONObject(job.plan).optBoolean("partialAnalysis") }.getOrDefault(false)

        /** Never export task candidates via minutes unless that consumer was selected. */
        fun minutesBody(job: LogicalSummaryJob, result: JSONObject): JSONObject {
            val features = of(job).published
            require(MINUTES in features)
            return if (TASKS in features) result else JSONObject(result.toString()).put("tasks", JSONArray())
        }
    }
}
