package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.cloud.ArkFailurePolicy
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.summary.SummaryRequestBudget
import cn.anran.aiassistant.direct.summary.SummaryOutput
import cn.anran.aiassistant.direct.summary.SummaryOutputIssue
import cn.anran.aiassistant.direct.summary.SummarySubmission
import cn.anran.aiassistant.direct.summary.SummaryTransport
import org.json.JSONObject
import java.util.concurrent.Callable

internal object SelectedSummaryDiagnostics {
    private const val MAX_REQUESTS = 1024
    private const val LATEST = """SELECT j.state,j.error,CASE WHEN length(j.plan)<=524288 THEN j.plan END
        FROM (SELECT COALESCE(NULLIF(logicalId,''),id) AS logical FROM recordings
              WHERE COALESCE(NULLIF(logicalId,''),id)=? AND endReason NOT LIKE 'VOICE_SAMPLE%' LIMIT 1) r
        LEFT JOIN logical_summary_jobs j ON j.id=(
            SELECT latest.id FROM logical_summary_jobs latest WHERE latest.logicalId=r.logical AND latest.generation=?
            ORDER BY latest.createdAt DESC,latest.id DESC LIMIT 1)"""
    private const val REQUESTS = """SELECT id,kind,state FROM logical_summary_requests
        WHERE logicalId=? AND generation=? AND id IN ({request_placeholders})"""

    enum class State {
        QUEUED, RUNNING, WAITING_ACTIVE, WAITING_BUDGET, WAITING_CONFIG, PAUSED, UNKNOWN,
        NEEDS_REVIEW, COMPLETE, STALE, SUPERSEDED, RESTORED_HISTORY, RESTORED_UNCONFIRMED,
        RESTORED_INVALID_HISTORY, OTHER,
    }
    enum class Reason {
        NONE, LOCAL_REQUEST_LIMIT, PROVIDER_USAGE_LIMIT, PROVIDER_RATE_LIMIT, RESULT_UNCONFIRMED,
        CONFIGURATION, VALIDATION, CAPTURE_ACTIVE, TRANSCRIPT_PENDING, HISTORY_PENDING,
        HISTORY_CHANGED, AUTHORIZATION, SOURCE_CHANGED, RESPONSE_WAIT_TIMEOUT, RESPONSE_BODY_TIMEOUT,
        RESPONSE_BODY_INTERRUPTED, CONNECTION_INTERRUPTED_BEFORE_REQUEST, OTHER,
        VALIDATION_INPUT, VALIDATION_FIELDS, VALIDATION_SIZE, VALIDATION_CITATION_FIELDS,
        VALIDATION_CITATION_SOURCE, VALIDATION_CITATION_QUOTE, VALIDATION_TASK_DETAIL,
        RESPONSE_WAIT_INTERRUPTED, REQUEST_SEND_INTERRUPTED, LOCAL_AFTER_REPLY, PROCESS_INTERRUPTED, RESPONSE_TRUNCATED,
    }
    enum class Stage { MAP, REDUCE, FINAL, NONE }
    internal data class RequestState(val kind: String, val state: String)
    private val currentRequestStates = setOf("COMPLETE", "PREPARED", "SUBMITTING", "UNKNOWN", "ERROR")

    private fun stateOf(rawState: String) = State.entries.firstOrNull { it.name == rawState } ?: State.OTHER

    fun scope(value: String): JSONObject = JSONObject().put("scope", value)

    fun snapshot(store: LocalStore, logical: String, generation: Long): JSONObject =
        store.runInTransaction(Callable {
            val database = store.openHelper.readableDatabase
            val latest = database.query(LATEST, arrayOf(logical, generation)).use { cursor ->
                if (!cursor.moveToFirst()) return@Callable scope("NOT_FOUND")
                if (cursor.isNull(0)) return@Callable scope("NO_JOB")
                Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
            }
            val references = planReferences(latest.third)
            val states = mutableMapOf<String, RequestState>()
            references?.chunked(400)?.forEach { batch ->
                val sql = REQUESTS.replace("{request_placeholders}", batch.joinToString(",") { "?" })
                database.query(sql, (listOf<Any>(logical, generation) + batch).toTypedArray()).use { cursor ->
                    while (cursor.moveToNext()) states[cursor.getString(0)] = RequestState(cursor.getString(1), cursor.getString(2))
                }
            }
            report(latest.first, latest.second, store.summaries().attempts(logical, generation),
                progress(references, states, stateOf(latest.first)))
        })

    internal fun planReferences(plan: String?): List<String>? = runCatching {
        val ids = JSONObject(requireNotNull(plan)).getJSONArray("requests")
        require(ids.length() in 1..MAX_REQUESTS)
        (0 until ids.length()).map { ids.get(it) as String }.also { keys ->
            require(keys.all { it.length in 1..128 } && keys.toSet().size == keys.size)
        }
    }.getOrNull()

    internal fun progress(ids: List<String>?, states: Map<String, RequestState>, jobState: State): JSONObject? {
        if (jobState in setOf(State.RESTORED_UNCONFIRMED, State.RESTORED_INVALID_HISTORY, State.OTHER)) return null
        val ordered = ids?.takeIf { it.isNotEmpty() }?.map { states[it] ?: return null } ?: return null
        val completed = if (jobState == State.RESTORED_HISTORY) "RESTORED_HISTORY" else "COMPLETE"
        val allowed = if (jobState in setOf(State.COMPLETE, State.RESTORED_HISTORY)) setOf(completed) else currentRequestStates
        if (ordered.any { it.state !in allowed }) return null
        val stages = ordered.map { request ->
            Stage.entries.firstOrNull { it != Stage.NONE && it.name == request.kind } ?: return null
        }
        val next = ordered.indexOfFirst { it.state != completed }
        return JSONObject().put("planned_requests", ordered.size).put("completed_requests", ordered.count { it.state == completed })
            .put("planned_maps", stages.count { it == Stage.MAP })
            .put("completed_maps", ordered.indices.count { stages[it] == Stage.MAP && ordered[it].state == completed })
            .put("next_stage", (if (next < 0) Stage.NONE else stages[next]).name)
    }

    internal fun report(rawState: String, error: String?, attempts: Long, progress: JSONObject?): JSONObject {
        val state = stateOf(rawState)
        val baseError = SummarySubmission.baseError(error)
        val outputIssue = SummaryOutputIssue.of(error)
        val reason = when {
            state == State.RESTORED_HISTORY -> Reason.NONE
            state == State.WAITING_BUDGET -> Reason.LOCAL_REQUEST_LIMIT
            state == State.WAITING_CONFIG -> Reason.CONFIGURATION
            state == State.UNKNOWN -> when (error) {
                SummaryTransport.WAIT_TIMEOUT -> Reason.RESPONSE_WAIT_TIMEOUT
                SummaryTransport.WAIT_INTERRUPTED -> Reason.RESPONSE_WAIT_INTERRUPTED
                SummaryTransport.SEND_INTERRUPTED -> Reason.REQUEST_SEND_INTERRUPTED
                SummaryTransport.LOCAL_AFTER_REPLY -> Reason.LOCAL_AFTER_REPLY
                "PROCESS_INTERRUPTED_NO_AUTORETRY" -> Reason.PROCESS_INTERRUPTED
                SummaryTransport.BODY_TIMEOUT -> Reason.RESPONSE_BODY_TIMEOUT
                SummaryTransport.BODY_INTERRUPTED -> Reason.RESPONSE_BODY_INTERRUPTED
                SummaryTransport.BEFORE_REQUEST -> Reason.CONNECTION_INTERRUPTED_BEFORE_REQUEST
                else -> Reason.RESULT_UNCONFIRMED
            }
            state == State.NEEDS_REVIEW && error == ArkFailurePolicy.USAGE_LIMIT -> Reason.PROVIDER_USAGE_LIMIT
            state == State.NEEDS_REVIEW && error == "ARK_HTTP_429_NO_AUTORETRY" -> Reason.PROVIDER_RATE_LIMIT
            outputIssue != null -> Reason.valueOf("VALIDATION_${outputIssue.name}")
            error == SummaryTransport.TRUNCATED_OUTPUT -> Reason.RESPONSE_TRUNCATED
            error in setOf(SummaryOutput.LEGACY_REJECTED, SummaryTransport.OUTPUT_NOT_JSON,
                SummaryTransport.INCOMPLETE_OUTPUT, SummaryTransport.INVALID_ENVELOPE) -> Reason.VALIDATION
            error == SummarySubmission.CAPTURE_BUSY -> Reason.CAPTURE_ACTIVE
            error == SummarySubmission.TRANSCRIPT_PENDING -> Reason.TRANSCRIPT_PENDING
            baseError == SummarySubmission.AIRTABLE_CONTEXT_PENDING -> Reason.HISTORY_PENDING
            baseError == SummarySubmission.AIRTABLE_CONTEXT_CHANGED -> Reason.HISTORY_CHANGED
            error in setOf("SUMMARY_AUTHORIZATION_OFF", SummarySubmission.AUTHORIZATION_OFF) -> Reason.AUTHORIZATION
            state == State.STALE -> Reason.SOURCE_CHANGED
            error == null -> Reason.NONE
            else -> Reason.OTHER
        }
        val pause = SummaryRequestBudget.pause(error)?.takeIf { reason == Reason.LOCAL_REQUEST_LIMIT }
        val budget = pause?.let {
            JSONObject().put("attempts_at_pause", it.used).put("limit_at_pause", it.limit)
                .put("minimum_remaining_at_pause", it.needed)
        }
        return scope("SELECTED_CONVERSATION").put("state", state.name).put("reason", reason.name)
            .put("recorded_attempts", attempts.coerceAtLeast(0)).put("progress", progress ?: JSONObject.NULL)
            .put("budget_at_pause", budget ?: JSONObject.NULL)
    }
}
