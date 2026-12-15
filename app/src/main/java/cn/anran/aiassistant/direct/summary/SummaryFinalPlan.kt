package cn.anran.aiassistant.direct.summary

import cn.anran.aiassistant.direct.data.LogicalSummaryRequest
import cn.anran.aiassistant.direct.security.ArkTextModels
import org.json.JSONArray
import org.json.JSONObject

internal object SummaryFinalPlan {
    // Includes the stage and array wrapper in the persisted FINAL input.
    const val MAX_INPUT_CHARS = 161_000

    fun fits(model: String, nodes: List<JSONObject>): Boolean {
        val length = nodes.sumOf { SummaryPolicy.encode(it).length.toLong() }
        return length <= 12_000 || (model == ArkTextModels.DEFAULT_SUMMARY && nodes.size <= 64 && length <= 160_000)
    }

    /** Only an explicit retry of a known truncated reduction can replace its outstanding schedule. */
    fun resumeMaps(plan: JSONObject, model: String, failed: LogicalSummaryRequest?,
                   requests: List<LogicalSummaryRequest>): Boolean {
        if (model != ArkTextModels.DEFAULT_SUMMARY || failed?.kind != "REDUCE" || failed.state != "ERROR" ||
            failed.error != SummaryTransport.TRUNCATED_OUTPUT || plan.has("final")) return false
        if (requests.any { it.id != failed.id && it.state != "COMPLETE" && !(it.state == "PREPARED" && it.attempts == 0) })
            return false
        val maps = plan.getJSONArray("maps")
        if (maps.length() !in 1..64) return false
        val byId = requests.associateBy { it.id }
        val nodes = List(maps.length()) { i ->
            val row = byId[maps.getString(i)] ?: return false
            if (row.kind != "MAP" || row.state != "COMPLETE" || row.model != model ||
                row.configRevision != failed.configRevision || row.providerFingerprint != failed.providerFingerprint ||
                row.logicalId != failed.logicalId || row.generation != failed.generation) return false
            JSONObject().put("id", row.id).put("result", JSONObject(row.output))
        }
        if (!fits(model, nodes)) return false
        // No request rows are changed. Usage and previous merge receipts keep their original history.
        plan.put("requests", JSONArray(requests.filter { it.state == "COMPLETE" }.map { it.id }))
        plan.put("nodes", JSONArray(maps.toString()))
        return true
    }
}
