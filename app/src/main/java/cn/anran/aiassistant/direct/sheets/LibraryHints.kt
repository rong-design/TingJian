package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.strategy.AnalysisSource
import org.json.JSONArray
import org.json.JSONObject

/** References have request-local numbers only. No row ID, transcript ID or user identifier is shared. */
internal object LibraryHints {
    const val KEY = "library_checks"
    const val PROMPT = "library_checks最多一项。只在本次新终稿出现值得现在追问、尚未解决的同项目同对象问题时选择历史ref，source_id、revision与连续quote取自新终稿，topic沿用明确规则主题。PRICE核对报价单位税费及前提，COMMITMENT追问承诺适用条件与进展，NEED核实对方尚未满足的需求，QUESTION追问决策缺口。我方引导不能当对方主动需求，不问已经确认或失效的事。不得与alerts重复，依据不足返回空数组。"
    enum class Kind(val cue: Regex, val question: String) {
        PRICE(Regex("报价|价格|单价|费用|含税|未税|税费|元[/／每]|每.{1,5}元|折扣|价钱|多少钱|成本"), "可追问这次报价的规格、单位、税费和适用条件。"),
        COMMITMENT(Regex("承诺|保证|答应|约定|交付|兑现|交期|付款|回款|交货|到期"), "可核实原约定是否仍有效、由谁在何时落实。"),
        NEED(Regex("需要|需求|缺少|缺乏|希望|还缺|不够|不方便|没法|无法|解决不了|痛点|想要"), "可请对方举例说明还有哪一步无法满足。"),
        QUESTION(Regex("待定|未定|没定|待确认|尚未|未解决|谁来|怎么|如何|什么时候|哪天|还差|担心|不明确"), "可追问还缺什么条件，下一步由谁确认。")
    }
    data class Reference(val book: String, val fields: LibraryFields, val position: Int, val kinds: List<Kind>) {
        fun json(n: Int) = JSONObject().put("ref", "history_$n").put("book", book)
            .put("date", fields.date).put("project", fields.project).put("subject", fields.subject)
            .put("historical_quote", fields.quote).put("attribution", fields.attribution)
            .put("checks", JSONArray(kinds.map { it.name }))
    }

    fun window(turns: List<String>, use: LibraryUse): String {
        if (use == LibraryUse.LIVE) return turns.takeLast(12).joinToString("\n").takeLast(3600)
        val start = turns.take(60).joinToString("\n").take(6000)
        return if (turns.size <= 60 && start.length < 6000) start
            else start + "\n" + turns.takeLast(100).joinToString("\n").takeLast(10000)
    }

    fun reference(book: String, fields: LibraryFields, input: String): Reference? {
        if (book.isBlank() || book.length > 80 || book.any(Char::isISOControl) ||
            fields.project.length < 3 || fields.project !in fields.terms || fields.subject !in fields.terms ||
            fields.date.isBlank() || fields.quote.isBlank() || fields.project !in input ||
            fields.subject !in input || fields.subject !in fields.quote) return null
        val kinds = Kind.entries.filter { kind ->
            kind.cue.containsMatchIn(fields.quote) && kind.cue.containsMatchIn(input) &&
                (kind != Kind.NEED || fields.attribution == "资料标注对方主动陈述")
        }
        if (kinds.isEmpty()) return null
        return Reference(book, fields, input.lastIndexOf(fields.subject), kinds)
    }

    fun payload(matches: List<Reference>, use: LibraryUse): JSONArray {
        val selected = matches.sortedWith(compareByDescending<Reference> { it.position }.thenByDescending { it.fields.date })
            .distinctBy { Triple(it.fields.project, it.fields.subject, it.fields.quote) }
            .take(if (use == LibraryUse.LIVE) 2 else 5)
        return JSONArray(selected.mapIndexed { i, row -> row.json(i + 1) })
    }

    fun schema(base: JSONObject): JSONObject {
        val copy = JSONObject(base.toString())
        val fields = listOf("ref", "kind", "source_id", "revision", "quote", "topic")
        val properties = JSONObject()
        for (name in fields) properties.put(name, JSONObject().put("type", if (name == "revision") "integer" else "string"))
        properties.getJSONObject("kind").put("enum", JSONArray(Kind.entries.map { it.name }))
        copy.getJSONObject("properties").put(KEY, JSONObject().put("type", "array")
            .put("items", JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(fields)).put("additionalProperties", false)))
        copy.getJSONArray("required").put(KEY)
        return copy
    }

    data class Check(val source: AnalysisSource, val quote: String, val topic: String, val text: String, val key: String)
    /** No wording supplied by the model can become a historical citation or an attributed fact. */
    fun checked(raw: JSONArray?, payload: JSONArray, sources: List<AnalysisSource>, fresh: Set<String>): Check? = runCatching {
        if (raw == null || raw.length() != 1) return null
        val item = raw.getJSONObject(0)
        val match = (0 until payload.length()).map(payload::getJSONObject).singleOrNull {
            it.getString("ref") == item.getString("ref")
        } ?: return null
        val kind = Kind.valueOf(item.getString("kind"))
        val supported = match.getJSONArray("checks")
        if ((0 until supported.length()).none { supported.getString(it) == kind.name }) return null
        val source = sources.singleOrNull {
            it.id in fresh && it.id == item.getString("source_id") && it.revision == item.getInt("revision")
        } ?: return null
        val quote = item.getString("quote")
        val topic = item.getString("topic").trim()
        val project = match.getString("project")
        val subject = match.getString("subject")
        if (topic.length !in 1..80 || quote.length !in 4..240 || !source.text.contains(quote) ||
            !kind.cue.containsMatchIn(quote) || subject !in quote || project !in source.text) return null
        if (Regex("不用再|已解决|已处理|已取消|已撤销|已作废|已终止|不再需要|无需再|不必再|已经确认").containsMatchIn(source.text)) return null
        val text = kind.question + "\n" + listOf(match.getString("date"), match.getString("book"), project).joinToString(" · ") +
            "\n" + match.getString("attribution") + "「" + match.getString("historical_quote") + "」"
        Check(source, quote, topic, text, listOf(project, subject, kind.name).joinToString("\t"))
    }.getOrNull()
}
