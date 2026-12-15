package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import org.json.JSONObject

internal data class SummaryBudgetPause(val used: Long, val limit: Int, val needed: Int)

internal object SummaryRequestBudget {
    const val MAX_LIMIT = 500
    private const val CONFIRMED_LIMIT = "confirmedRequestLimit"

    fun needsLegacyRecheck(error: String?): Boolean =
        error == "CONSERVATIVE_SUMMARY_ESTIMATE_EXCEEDS_REMAINING_LIMIT" || error == "LOGICAL_SUMMARY_REQUEST_LIMIT"

    fun matchesPausedJob(expected: LogicalSummaryJob, current: LogicalSummaryJob?): Boolean =
        current?.state == "WAITING_BUDGET" && current == expected

    fun pause(error: String?): SummaryBudgetPause? {
        val fields = error?.split(':') ?: return null
        if (fields.size != 4 || fields[0] != "SUMMARY_BUDGET") return null
        val used = fields[1].toLongOrNull()?.takeIf { it in 0..Int.MAX_VALUE.toLong() } ?: return null
        val limit = fields[2].toIntOrNull()?.takeIf { it in 1..MAX_LIMIT } ?: return null
        val needed = fields[3].toIntOrNull()?.takeIf { it in 1..513 } ?: return null
        return SummaryBudgetPause(used, limit, needed).takeIf { used + needed > limit }
    }

    fun effectiveLimit(configured: Int, plan: JSONObject): Int =
        maxOf(configured.coerceIn(1, MAX_LIMIT), plan.optInt(CONFIRMED_LIMIT).takeIf { it in 1..MAX_LIMIT } ?: 0)

    fun suggestedLimit(error: String?, plan: JSONObject): Int? {
        val pause = pause(error) ?: return null
        val minimum = pause.used + pause.needed
        if (minimum > MAX_LIMIT) return null
        val nodes = plan.optJSONArray("nodes")?.length()?.takeIf { it in 1..512 } ?: return null
        // Future merges are bounded by the number of nodes that remain in the current level.
        val reserve = when {
            plan.optString("final").isNotBlank() -> 0
            !plan.optBoolean("preflightPassed") -> nodes - 1
            else -> 2 * nodes - 1
        }
        return (minimum + reserve).coerceAtMost(MAX_LIMIT.toLong()).toInt()
    }

    fun confirm(plan: JSONObject, limit: Int) {
        require(limit in 1..MAX_LIMIT)
        plan.put(CONFIRMED_LIMIT, limit)
    }

    fun keepConfirmedLimit(previous: JSONObject, current: JSONObject) {
        previous.optInt(CONFIRMED_LIMIT).takeIf { it in 1..MAX_LIMIT }?.let { confirm(current, it) }
    }
}
