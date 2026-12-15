package cn.anran.aiassistant.direct.summary

import org.json.JSONArray
import org.json.JSONObject

/** Short references exist only within this exchange. Saved requests and results use full evidence. */
internal class SummaryWire @JvmOverloads constructor(private val input: JSONObject, private val selectGroundedFinal: Boolean = false,
    orderedSources: List<SummarySource> = emptyList()) {
    private val stage = input.getString("stage")
    private val sources = SummaryPolicy.allowed(input)
    private val excerpts = if (stage == "MAP") SummaryAnchors(sources) else null
    private var partialInput = false
    private val evidence = mutableMapOf<SummaryCitation, Int>()
    private val candidates = mutableListOf<Pair<String, JSONObject>>()
    private val wireInput = JSONObject().put("stage", stage)

    init {
        require(!selectGroundedFinal || stage == "FINAL")
        if (stage == "MAP") {
            wireInput.put("sources", requireNotNull(excerpts).rows)
        } else {
            val rows = JSONArray()
            val sourceOrder = orderedSources.withIndex().associateBy { (_,row) -> Triple(row.recording,row.id,row.revision) }
            val nodes = input.getJSONArray("nodes")
            for (node in 0 until nodes.length()) {
                val result = nodes.getJSONObject(node).getJSONObject("result")
                if (SummaryPolicy.isPartial(result)) partialInput = true
                for (field in SummaryPolicy.fields) {
                    val items = result.getJSONArray(field)
                    for (i in 0 until items.length()) {
                        val item = items.getJSONObject(i)
                        candidates.add(field to item)
                        val refs = item.getJSONArray("citations")
                        val references = (0 until refs.length()).map {
                            val cite = SummaryPolicy.citation(refs.getJSONObject(it))
                            if (selectGroundedFinal) cite.quote else evidence.getOrPut(cite) { evidence.size + 1 }
                        }
                        val row = JSONObject(item.toString()).put("citations", JSONArray(references))
                            .put("item", candidates.size).put("section", field).put("batch", node + 1)
                        if (selectGroundedFinal) {
                            val locations = (0 until refs.length()).map { j ->
                                val cite = SummaryPolicy.citation(refs.getJSONObject(j))
                                sourceOrder[Triple(cite.recording,cite.source,cite.revision)]?.let { (index,source) ->
                                    val offset = source.text.indexOf(cite.quote)
                                    val unique = offset >= 0 && offset == source.text.lastIndexOf(cite.quote)
                                    (index + 1) to offset.takeIf { unique }
                                }
                            }
                            if (locations.isNotEmpty() && locations.all { it != null }) {
                                val last = locations.filterNotNull().maxWith(compareBy({ it.first },{ it.second ?: -1 }))
                                row.put("last_turn",last.first).put("quote_offset",last.second ?: JSONObject.NULL)
                            }
                        }
                        rows.put(row)
                    }
                }
            }
            wireInput.put("items", rows)
            if (selectGroundedFinal) {
                // Provide a compact chronology alongside the full candidates and their quotes.
                val arrangements = (0 until rows.length()).map(rows::getJSONObject).filter {
                    it.has("last_turn") && it.getString("section") in setOf("decisions","tasks","open_questions")
                }.sortedWith(compareBy({ it.getInt("last_turn") },{ it.optInt("quote_offset",-1) }))
                val latest = arrangements.asReversed().distinctBy { it.getString("section") to it.getString("text") }
                    .take(48).asReversed()
                wireInput.put("latest_arrangements", JSONArray(latest.map { row ->
                    JSONObject().put("last_turn",row.getInt("last_turn")).put("quote_offset",row.get("quote_offset")).put("item",row.getInt("item"))
                        .put("section",row.getString("section")).put("text",row.getString("text").take(160))
                }))
            }
            if (!selectGroundedFinal) wireInput.put("evidence",
                JSONArray(evidence.map { (cite, number) -> cite.json().put("ref", number) }))
        }
    }

    fun payload(): String = SummaryPolicy.encode(wireInput)

    internal fun finalReferences(): Map<Int, SummaryCitation> =
        if (stage == "FINAL" && !selectGroundedFinal) evidence.entries.associate { it.value to it.key }
        else emptyMap()

    fun schema(base: JSONObject): JSONObject {
        val integer = JSONObject().put("type", "integer")
        if (selectGroundedFinal) {
            val choice = JSONObject().put("type", "integer")
            if (candidates.isNotEmpty()) choice.put("enum", JSONArray(candidates.indices.map { it + 1 }))
            return JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", JSONArray(listOf("title", "keep")))
                .put("properties", JSONObject().put("title", base.getJSONObject("properties").getJSONObject("title"))
                    .put("keep", JSONObject().put("type", "array").put("items", choice)))
        }
        if (stage == "REDUCE") {
            return JSONObject().put("type", "object").put("additionalProperties", false)
                .put("required", JSONArray(listOf("keep")))
                .put("properties", JSONObject().put("keep", JSONObject().put("type", "array").put("items", integer)))
        }
        val count = excerpts?.anchors?.size ?: evidence.size
        if (count in 1..256) integer.put("enum", JSONArray((1..count).toList()))
        val schema = JSONObject(base.toString())
        for (field in SummaryPolicy.fields) {
            val item = schema.getJSONObject("properties").getJSONObject(field).getJSONObject("items")
            val properties = item.getJSONObject("properties")
            properties.getJSONObject("citations").put("items", integer)
            if (field == "tasks") {
                properties.remove("owner_quote")
                properties.remove("due_quote")
                item.put("required", JSONArray(listOf("text", "citations", "owner_text", "due_text")))
            }
        }
        return schema
    }

    val instruction: String get() = if (selectGroundedFinal)
        "回复只含title和keep。先从后向前查看latest_arrangements，确认整场结束时仍然有效的安排。同一话轮内按唯一引文的位置判断先后，位置相同或未知时不能从排列推断。凡后文已撤回、改期或替换的任务，从keep中剔除之前所有批次的旧任务编号，只选最终安排。再通读items及原话，按议题选代表性item编号。同一内容出现多次只选一项，不凑条数；若原话实际涉及不同对象或事项可分别保留。按整场反复讨论或形成决定的核心议题拟简短标题，写明对象和事项，忽略寒暄与试音，不摘录开场白。每类至多6项，整场优先6至12项。"
    else when (stage) {
        "MAP" -> "按sources中按原话顺序排列的fragments整理。citations只填直接支持该项的片段ref整数编号数组，不写原话、行号或长标识。无编号片段只作上下文。每项一条短句，合计优先保留8项，最多12项。"
        "REDUCE" -> "从items选择本轮应保留的条目。只输出keep数组，填item的整数编号，按重要性排序，每个编号只出现一次。有候选时至少保留一项，同类项重复时保留最有代表性的一项。合计最多12项，每一类最多6项。照顾不同批次的实质议题、分歧和最新明确安排，去掉重复及已撤回的待办。不要输出正文、原话或解释。"
        else -> "综合所有批次，生成整场纪要。items是分批提要，evidence是原话。每项citations只写能支持该项的evidence.ref整数编号，不写引文、来源长标识或item编号。任务仅引用一条并保留可核实的负责人和截止时间。各项正文宜在80字以内，合计优先保留12项，最多24项。"
    }

    /** An invalid reference invalidates its whole claim, never just the offending citation. */
    fun expand(reply: JSONObject): JSONObject? = try {
        val selection = selectGroundedFinal || stage == "REDUCE"
        val result = SummaryPolicy.empty(partialInput)
        var dropped = false
        if (selection) {
            require(reply.keys().asSequence().toSet() == if (selectGroundedFinal) setOf("title", "keep") else setOf("keep"))
            val keep = reply.getJSONArray("keep")
            if (!selectGroundedFinal) require(keep.length() <= SummaryPolicy.resultItemLimit(false))
            val seen = mutableSetOf<Int>()
            for (i in 0 until keep.length()) {
                val n = index(keep.get(i), candidates.size)
                if (n == null) {
                    dropped = true
                    continue
                }
                if (seen.add(n)) {
                    val (field, item) = candidates[n]
                    val items = result.getJSONArray(field)
                    items.put(item)
                    if (!selectGroundedFinal && (items.length() > SummaryPolicy.MAX_ITEMS_PER_FIELD ||
                        SummaryPolicy.encode(result).length > SummaryPolicy.resultLengthLimit(false))) {
                        items.remove(items.length() - 1)
                        dropped = true
                    }
                } else require(selectGroundedFinal)
            }
        } else {
            val extra = reply.keys().asSequence().toSet() - SummaryPolicy.fields.toSet()
            require(extra.isEmpty() || (stage == "FINAL" && extra == setOf("title")))
            val catalog = excerpts?.anchors?.map { it.citation() } ?: evidence.keys.toList()
            for (field in SummaryPolicy.fields) {
                val items = reply.getJSONArray(field)
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i)?.let { resolve(it, field, catalog) }
                    if (item == null) dropped = true else result.getJSONArray(field).put(item)
                }
            }
        }
        val any = SummaryPolicy.fields.any { result.getJSONArray(it).length() > 0 }
        require(any || !dropped && candidates.isEmpty())
        if (dropped) result.put(SummaryPolicy.PARTIAL, true)
        if (stage == "FINAL" && (reply.has("title") || selectGroundedFinal)) {
            val title = reply.get("title")
            require(title == JSONObject.NULL || title is String)
            result.put("title", if (dropped || !any) JSONObject.NULL else title)
        }
        result
    } catch (_: org.json.JSONException) { null }
      catch (_: IllegalArgumentException) { null }
      catch (_: ClassCastException) { null }

    private fun resolve(raw: JSONObject, field: String, catalog: List<SummaryCitation>): JSONObject? {
        val refs = raw.optJSONArray("citations") ?: return null
        if (refs.length() !in 1..(if (field == "tasks") 1 else 3)) return null
        val resolved = JSONArray()
        for (j in 0 until refs.length()) {
            val number = index(refs.get(j), catalog.size) ?: return null
            resolved.put(catalog[number].json())
        }
        val item = JSONObject(raw.toString()).put("citations", resolved)
        if (field == "tasks") {
            for (name in listOf("owner", "due")) {
                if (raw.has(name + "_quote") || !raw.has(name + "_text")) return null
                item.put(name + "_quote", raw.get(name + "_text"))
            }
        }
        return item
    }

    private fun index(value: Any, size: Int): Int? {
        if (value !is Int && value !is Long) return null
        val number = (value as Number).toLong()
        if (number !in 1..size.toLong()) return null
        return number.toInt() - 1
    }
}
