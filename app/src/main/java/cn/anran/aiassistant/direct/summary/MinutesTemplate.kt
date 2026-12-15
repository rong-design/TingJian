package cn.anran.aiassistant.direct.summary

import org.json.JSONObject

internal data class MinutesItem(val id: String, val text: String, val citations: List<SummaryCitation>)
internal data class MinutesSection(val field: String, val label: String, val items: List<MinutesItem>)

/** Applies a local presentation to a validated final summary without changing its evidence keys. */
internal enum class MinutesTemplate(val title: String, private val sections: List<Pair<String, String>>) {
    RECORD("会话纪要", listOf(
        "summary" to "整体摘要",
        "decisions" to "明确决定",
        "open_questions" to "未核实 / 分歧",
        "tasks" to "待办候选（任务页确认）",
        "people" to "人物事实候选（未入档）",
    )),
    FOLLOW_UP("决策与跟进", listOf(
        "decisions" to "明确决定",
        "tasks" to "后续跟进（待办候选）",
        "open_questions" to "待核实问题",
    ));

    fun present(result: JSONObject): List<MinutesSection> = sections.map { (field, label) ->
        val entries = result.getJSONArray(field)
        MinutesSection(field, label, SummaryClaimPolicy.itemIndices(field, entries).map { index ->
            val itemId = "$field:$index"
            MinutesItem(itemId, entries.getJSONObject(index).getString("text"), summaryItemCitations(result, itemId))
        })
    }
}
