package cn.anran.aiassistant.direct.project

import cn.anran.aiassistant.direct.strategy.AnalysisSource
import cn.anran.aiassistant.direct.strategy.LiveEvidence
import cn.anran.aiassistant.direct.summary.SummaryOutput
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Optional extension of the existing request. Only the current transcript goes to the model.
 * Never let a malformed event cause a paid, otherwise valid response to be discarded. */
internal object EvidenceEvents {
    const val KEY = "project_facts"
    const val GRANT = "local_project_fact_revision"
    const val DIMENSIONS = "subject是具体合同代号或产品/事项全名，metric是对应条款或安排，counterparty是交易对象。每一项都按原话连续摘取，不能用人名、代词或猜测代替事项。specification规格、quantity数量、unit完整计价单位、tax税费、conditions适用条件、period适用期、amount阿拉伯数值、term非数值条款或安排，缺少一律空串，绝不补全。区分提议PROPOSED、附条件CONDITIONAL、明确承诺COMMITTED、已确认CONFIRMED、变更CHANGED、未决OPEN、取消CANCELLED、原约定失效SUPERSEDED。没有依据返回空数组，优先保留取消或变更。"
    const val PROMPT = "project_facts最多2项。只抽取新终稿内明确且值得回查的事项。source_id、revision照抄，quote用单条完整短原话（最多240字），不要剪掉否定、条件或后续修订。" + DIMENSIONS
    private val fields = listOf("source_id", "revision", "quote", "state", "subject", "metric",
        "counterparty", "specification", "quantity", "unit", "tax", "conditions", "period", "amount", "term")

    fun schema(base: JSONObject): JSONObject {
        val copy = JSONObject(base.toString())
        val properties = JSONObject()
        for (field in fields) properties.put(field, JSONObject().put("type", if (field == "revision") "integer" else "string"))
        properties.getJSONObject("state").put("enum", JSONArray(EvidenceState.values().map { it.name }))
        copy.getJSONObject("properties").put(KEY, JSONObject().put("type", "array").put("items",
            JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray(fields)).put("additionalProperties", false)))
        copy.getJSONArray("required").put(KEY)
        return copy
    }

    private val unsure = Regex("假设|假如|例如|比如|举例|可能|据说|听说|大概|不确定|约为|预计|差不多|[?？]|[“”「」]")
    private val cancelled = Regex("取消|作废|撤回|撤销|终止|不再|失效|废止|替代|不用了")
    private val conditional = Regex("如果|假使|要是|前提|才会|条件是|只有|除非|一旦")
    private val rejected = Regex("并非|不是|不算|没有|尚未|还没|未曾|未确认|不确认|不承诺|不保证|不能|不确定|不要|不会|不接受|不取消|没取消|未取消|" +
        "拒绝|不同意|未同意|没同意|不予|不打算|未承诺|没承诺|无法保证|不敢保证|不愿|不认可|不答应|反对|否认|未决定|未安排|未达成|" +
        "(?:不|未|没|无法|并无|并未|不可|拒绝)(?:再|能|会|曾|予以|作出|明确|正式|做出|完全|最终|接受|表示|可以|作|做|可|被|予|将){0,4}" +
        "(?:同意|承诺|确认|保证|答应|负责|约定|安排|决定|敲定|改为|改成|改到|变更|调整为|撤回|取消|认可)")
    private val proposed = Regex("建议|提议|考虑|打算|拟定|希望|计划|要不|暂定")
    private val committed = Regex("承诺|保证|答应|负责|一定会")
    private val confirmed = Regex("确定|确认|同意|敲定|就定|约定|已经安排|已安排|定为|已定")
    private val changed = Regex("改成|改为|改到|变更|调整为|更改|改至")
    private val pending = Regex("待定|待确认|尚待|还需|仍需|未决|待核实|待商量|待办")
    private val vague = setOf("合同", "项目", "会议", "事项", "产品", "这个", "那个", "本次", "本人", "对方", "公司", "双方", "我们", "他们", "你们", "甲方", "乙方", "客户", "报价", "待定", "未知", "不适用")

    private fun validState(state: EvidenceState, text: String): Boolean {
        if (unsure.containsMatchIn(text) || rejected.containsMatchIn(text)) return false
        if (conditional.containsMatchIn(text)) return state == EvidenceState.CONDITIONAL
        if (proposed.containsMatchIn(text)) return state == EvidenceState.PROPOSED && !cancelled.containsMatchIn(text)
        if (cancelled.containsMatchIn(text)) return state in setOf(EvidenceState.CANCELLED, EvidenceState.SUPERSEDED)
        if (pending.containsMatchIn(text)) return state == EvidenceState.OPEN
        return when (state) {
            EvidenceState.COMMITTED -> committed.containsMatchIn(text)
            EvidenceState.CONFIRMED -> confirmed.containsMatchIn(text)
            EvidenceState.CHANGED -> changed.containsMatchIn(text)
            else -> false
        }
    }

    private fun literal(value: String, text: String): Boolean {
        if (value.isEmpty()) return true
        if (value.length > 80 || value.trim() != value || value in vague || value.any(Char::isISOControl)) return false
        var start = text.indexOf(value)
        while (start >= 0) {
            val end = start + value.length
            val negated = value in setOf("含税", "包税") && text.getOrNull(start - 1) in listOf('不', '未')
            if (!negated && SummaryOutput.hasTokenBoundaries(text, start, end)) return true
            start = text.indexOf(value, start + 1)
        }
        return false
    }

    fun verified(raw: JSONArray?, sources: List<AnalysisSource>, fresh: Set<String>): JSONArray {
        val verified = JSONArray()
        if (raw == null || raw.length() > 2) return verified
        for (i in 0 until raw.length()) runCatching {
            val item = raw.getJSONObject(i)
            require(item.keys().asSequence().toSet() == fields.toSet())
            require(fields.all { if (it == "revision") item.opt(it) is Int else item.opt(it) is String })
            val e = LiveEvidence.read(item)
            require(e.sourceId in fresh && "#part:" !in e.sourceId && e.quote.length <= 240)
            require(sources.single(e::matches).text.trim() == e.quote)
            require(validState(EvidenceState.valueOf(item.getString("state")), e.quote))
            require(fields.drop(4).all { literal(item.getString(it), e.quote) })
            val subject = item.getString("subject")
            val metric = item.getString("metric")
            require(subject.length >= 3 && metric.length >= 2 && subject !in metric && metric !in subject)
            verified.put(item)
        }
        return verified
    }

    fun fact(item: JSONObject, project: String, generation: Long, logical: String, recording: String,
             spokenAt: Long, basis: Long): EvidenceFact {
        val e = LiveEvidence.read(item)
        val terms = EvidenceTerms(item.getString("subject"), item.getString("metric"),
            item.getString("counterparty"), item.getString("specification"), item.getString("quantity"),
            item.getString("unit"), item.getString("tax"), item.getString("conditions"), item.getString("period"))
        // Same explicit subject and clause form a timeline, even when a cancellation omits the amount.
        val key = MessageDigest.getInstance("SHA-256").digest(
            (terms.subjectId + "\u0000" + terms.metric).toByteArray()).joinToString("") { "%02x".format(it) }
        val version = EvidenceVersion(generation, EvidenceMatter(project, key), logical, recording, e.utteranceId, e.revision, basis)
        val amount = item.getString("amount").takeIf(String::isNotEmpty)
        val term = item.getString("term").takeIf(String::isNotEmpty)
        return EvidenceFact(version, spokenAt, e, EvidenceState.valueOf(item.getString("state")), terms, amount,
            literalTerm = term)
    }
}
