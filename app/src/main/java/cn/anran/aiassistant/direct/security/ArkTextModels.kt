package cn.anran.aiassistant.direct.security

import org.json.JSONObject

internal class ArkTextModels(private val config: JSONObject) {
    val realtime: String = string(REALTIME_FIELD).ifBlank { DEFAULT_REALTIME }
    private val summaryOverride = string(SUMMARY_FIELD)
    val summary: String = summaryOverride.ifBlank { DEFAULT_SUMMARY }
    val key: String = rawString("ark_api_key")
    private val resumableModels = setOfNotNull(summary, rawString("ark_model")
        .takeIf { summaryOverride.isEmpty() && it.isNotBlank() })

    fun permitsSummaryResume(model: String): Boolean =
        key.isNotBlank() && model in resumableModels

    fun sameSummaryConfiguration(other: ArkTextModels): Boolean =
        key == other.key && summary == other.summary && resumableModels == other.resumableModels

    private fun rawString(field: String): String = (config.opt(field) as? String).orEmpty()
    private fun string(field: String): String = rawString(field).trim()

    companion object {
        const val REALTIME_FIELD = "ark_realtime_model"
        const val SUMMARY_FIELD = "ark_summary_model"
        const val DEFAULT_REALTIME = "doubao-seed-2-1-lite-260915"
        const val DEFAULT_SUMMARY = "deepseek-v4-1-flash-economy-261017"

        fun validOverrides(config: JSONObject): Boolean =
            listOf(REALTIME_FIELD, SUMMARY_FIELD).all { !config.has(it) || config.opt(it) is String }

        fun displayName(model: String): String = when (model) {
            DEFAULT_REALTIME -> "Doubao‑Seed‑2.1‑lite"
            DEFAULT_SUMMARY -> "DeepSeek‑V4.1‑Flash 经济版"
            else -> "自定义模型或接入点"
        }
    }
}
