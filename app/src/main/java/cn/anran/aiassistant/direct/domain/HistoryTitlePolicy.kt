package cn.anran.aiassistant.direct.domain

import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

internal object HistoryTitlePolicy {
    private const val AUTO_LIMIT = 48
    const val MANUAL_LIMIT = 200

    fun display(title: String, startedAt: Long?): String = title.ifBlank {
        startedAt?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
            ?: "会话记录"
    }

    fun generated(result: JSONObject): String? {
        val summaries = result.optJSONArray("summary") ?: return null
        if (summaries.length() == 0) return null
        val explicit = result.opt("title") as? String
        // Some older results have only summary items. Accept a short topic, never truncate a sentence to invent a title.
        val text = explicit ?: if (!result.has("title")) summaries.optJSONObject(0)?.optString("text") else null
        return normalize(text, explicit != null)
    }

    fun topic(text: String): String? = normalize(text, true)

    private fun normalize(text: String?, supplied: Boolean): String? {
        val compact = text?.replace(Regex("[\\p{Z}\\s]+"), " ")?.trim()?.trimEnd('。', '.', '，', ',') ?: return null
        val length = compact.codePointCount(0, compact.length)
        if (length !in 2..AUTO_LIMIT || compact.any(Char::isISOControl)) return null
        if (compact.any { it in "。！？!?；;…" } || !supplied && (length > 24 || compact.any { it in "，," })) return null
        return compact
    }
}
