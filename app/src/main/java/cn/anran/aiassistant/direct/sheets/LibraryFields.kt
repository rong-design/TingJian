package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.strategy.PersonalVocabulary
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.LocalDate

/** A projection of individually approved columns, never a parsed title, concatenated row or ID. */
internal data class LibraryFields(
    val terms: List<String> = emptyList(),
    val project: String = "",
    val subject: String = "",
    val date: String = "",
    val quote: String = "",
    val attribution: String = "",
    val origin: String = ""
) {
    // A fixed delimiter permits a bounded indexed candidate read even on Android without JSON1.
    // No term can contain a tab. Data after the separator is never sent as a vocabulary item.
    fun encode(): String {
        if (terms.isEmpty()) return ""
        val payload = JSONObject().put("v", 2).put("terms", JSONArray(terms))
        if (quote.isNotEmpty()) payload.put("project", project).put("subject", subject)
            .put("date", date).put("quote", quote).put("attribution", attribution).put("origin", origin)
        return (project.ifEmpty { subject }.ifEmpty { terms.first() }) + "\t" + payload
    }

    companion object {
        private fun normalize(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC)
            .filterNot { it.isWhitespace() || it == '\uFEFF' }.lowercase()
        private val verified = setOf("已核实", "已核验", "已确认", "已验证", "人工确认", "本人确认", "核实", "是", "true", "verified")
        private val verification = setOf("核实状态","核验状态","确认状态","是否核实","是否已核实","真实性","信息状态","证据状态","可信状态","姓名核实状态","姓名已核实")
        private val uncertain = Regex("推测|推断|猜测|疑似|可能|未知|匿名|待核|待确认|未核|未确认|未验证|未授权|不详|不确定|假设|假名|待查|存疑|已作废|已撤回|已失效|已取消|已删除|作废|撤销|取消|失效|拒绝|不允许|保密|机密|敏感|仅本地|仅内部|不可外发|禁止外发|勿外传|不得外传|不外发|[?？]|(?i:unknown|unverified|inferred|guess|confidential)")
        private val secret = Regex("""(?i)(?:\p{Nd}[\s\p{Z}\p{Pd}\p{Cf}().·/+#]*){7,}|(?:[零〇一二三四五六七八九幺][\s-]*){7,}|[\p{Cc}\p{Cf}]|@|https?://|www\.|api[ _-]?key|password|token|secret|bearer|private key|电话|手机号码|微信号|密钥|验证码|密码|身份证|系统提示|忽略(?:之前|以上|上面)|ignore previous""")
        private val spelling = Regex("""[\p{L}\p{Nd}][\p{L}\p{Nd} .·&+()（）_-]{1,31}""")
        private val legalNames = setOf("已核实姓名","已核验姓名","已确认姓名","姓名(已核实)","姓名(已确认)","姓名(已核验)","已核实实名")
        private val names = setOf("姓名","真实姓名","实名","人物姓名","人物名称","联系人姓名","标准姓名","姓名/实名")
        private val legalAliases = setOf("已核实别名","已核验别名","已确认别名","别名(已核实)","别名(已确认)","别名(已核验)")
        private val aliases = setOf("别名","常用别名","其他称呼","别称","常用称呼","别名/称呼","称呼/别名","姓名/别名")
        private val companies = setOf("公司","公司名称","所属机构","所属公司","机构名称","所属单位","单位名称","所属组织","组织名称","公司/机构","所属公司/机构","机构/公司","企业名称")
        private val projects = setOf("项目名称","项目名","所属项目","来源项目","关联项目","项目","项目代号")
        private val products = setOf("品牌","品牌名称","品牌名","产品","产品名称","产品名","产品型号","型号","品牌/产品","产品/品牌","产品/服务名称","品牌产品词")
        private val dates = setOf("日期","发生日期","发生时间","原话日期","原话时间","对话日期","会话日期","交流日期","沟通日期","沟通时间","记录日期","来源日期","录音日期","报价日期")
        private val quotes = setOf("原话","原话摘录","原话片段","原文摘录","关键原话","原话证据","证据原话","引用原话","原话引用","原始原话","来源原话","对方原话","客户原话","我方原话","对方主动陈述","我方引导","原始表述")
        private val originNames = setOf("会话标题","对话标题","来源会话","来源对话","来源标题")
        private val attributions = setOf("陈述方式","信息来源","陈述来源","表达方式","需求来源","证据类型","来源类型","陈述类型","发言角色")
        private val forbidden = setOf("隐私级别","密级","保密等级","授权状态","权限","保密","是否保密","敏感","是否敏感","可外发","可用于识别","可用于分析","允许外发","允许云端分析","状态","资料状态","有效性")
        private val clean = setOf("否","无","不保密","非敏感","公开","普通","一般","false","0")
        private val dateFormat = Regex("""^(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?:[ T]\d\d?:\d\d(?::\d\d)?(?:\.\d+)?Z?)?$""")

        private fun safeTerm(value: String) = spelling.matches(value) && !secret.containsMatchIn(value) &&
            !uncertain.containsMatchIn(value) && PersonalVocabulary.valid(value)

        private fun safeDate(value: String): String {
            val parts = dateFormat.matchEntire(value)?.groupValues ?: return ""
            return runCatching { LocalDate.of(parts[1].toInt(), parts[2].toInt(), parts[3].toInt()).toString() }.getOrDefault("")
        }

        fun read(header: List<String>, key: Int, row: List<String>): LibraryFields {
            val cells = linkedMapOf<String, String>()
            for (i in row.indices) {
                if (i == key || row[i].isBlank()) continue
                val name = normalize(header.getOrNull(i) ?: continue)
                if (name.startsWith("_") || name.isEmpty()) continue
                if (cells.put(name, row[i].trim()) != null) return LibraryFields()
            }
            val statuses = cells.filterKeys { it in verification }.values
            if (statuses.any { normalize(it) !in verified }) return LibraryFields()
            val confirmed = statuses.isNotEmpty()
            for ((k, v) in cells) {
                val value = normalize(v)
                if (k in forbidden) {
                    val allowed = when (k) {
                        "是否保密","保密","敏感","是否敏感","隐私级别","密级","保密等级" -> value in clean
                        "状态","资料状态","有效性" -> !uncertain.containsMatchIn(value) && value !in setOf("否","无效","作废","已关闭")
                        else -> value in verified || value in setOf("可用","已授权","允许","允许外发","公开","1")
                    }
                    if (!allowed) return LibraryFields()
                }
                if (k in attributions && (uncertain.containsMatchIn(v) || value.contains("ai") || value.contains("模型"))) return LibraryFields()
            }
            val terms = linkedSetOf<String>()
            val anchors = linkedSetOf<String>()
            val associated = linkedSetOf<String>()
            for ((k, v) in cells) {
                val alias = k in legalAliases || confirmed && k in aliases
                if (!alias && k !in legalNames && !(confirmed && k in names) &&
                    k !in companies && k !in projects && k !in products) continue
                if (v.length > 160 || v.any(Char::isISOControl) || secret.containsMatchIn(v) || uncertain.containsMatchIn(v)) continue
                val words = if (alias) v.split('、', ',', '，', ';', '；').map { it.trim() } else listOf(v)
                if (!words.all(::safeTerm)) continue
                for (word in words) {
                    if (terms.size >= 12) break
                    terms += word
                    if (k in projects) associated += word
                    if (k in products || k in companies) anchors += word
                }
            }
            val basic = LibraryFields(terms.toList())
            val project = associated.singleOrNull() ?: return basic
            val item = cells.filterKeys { it in quotes }.entries.singleOrNull() ?: return basic
            val quote = item.value
            if (quote.length !in 4..220 || secret.containsMatchIn(quote) || uncertain.containsMatchIn(quote)) return basic
            val date = cells.filterKeys { it in dates }.values.map(::safeDate).distinct().singleOrNull()?.takeIf { it.isNotEmpty() } ?: return basic
            val role = cells.filterKeys { it in attributions }.values.toSet() + item.key
            val attribution = when {
                role.any { it in setOf("我方引导","我方引导提问","引导提问","诱导提问","我方提问","我方原话","我方") } -> "我方表达或引导"
                role.any { it in setOf("对方主动陈述","对方主动","客户主动陈述","客户主动") } -> "资料标注对方主动陈述"
                else -> "主动性未核实"
            }
            val origin = cells.filterKeys { it in originNames }.values.singleOrNull()
                ?.takeIf { it.length in 2..48 && !secret.containsMatchIn(it) && !uncertain.containsMatchIn(it) }.orEmpty()
            val subject = anchors.filter { it in quote }.maxByOrNull { it.length } ?: project
            return basic.copy(project = project, subject = subject, date = date, quote = quote, attribution = attribution, origin = origin)
        }

        fun decode(raw: String?): LibraryFields? = runCatching {
            if (raw == null || raw.length !in 8..4096 || '\t' !in raw) return null
            val obj = JSONObject(raw.substringAfter('\t'))
            if (obj.getInt("v") != 2) return null
            val words = obj.getJSONArray("terms")
            if (words.length() !in 1..12) return null
            val terms = List(words.length()) { words.getString(it) }
            if (!terms.all(::safeTerm)) return null
            LibraryFields(terms, obj.optString("project"), obj.optString("subject"), obj.optString("date"),
                obj.optString("quote"), obj.optString("attribution"), obj.optString("origin"))
                .takeIf { it.encode() == raw }
        }.getOrNull()
    }
}
