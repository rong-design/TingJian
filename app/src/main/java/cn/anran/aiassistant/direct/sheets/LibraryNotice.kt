package cn.anran.aiassistant.direct.sheets

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Local-only status. No subject, record, field value or credential is stored in the notice. */
internal data class LibraryNotice(val state: State, val syncedAt: Long? = null) {
    init {
        require(if (state.result) syncedAt != null && syncedAt > 0 else syncedAt == null)
    }

    enum class State(val failure: String? = null, val retryable: Boolean = false) {
        FOUND, NO_MATCH,
        SUBJECT_UNCLEAR("请补充要查的项目代号或机构全称。"),
        INPUT_LIMIT("本次要核对的上下文过长，请缩小查询范围。"),
        ACCESS_CHANGED("资料授权或读取范围有变化。"),
        NO_SNAPSHOT("手机没有可用的完整资料副本，请先同步。"),
        OLD_SNAPSHOT("手机资料副本时效不足，请先同步。"),
        FIELDS_CHANGED("已授权表的字段有变化，请重新核对授权。"),
        SNAPSHOT_CHANGED("手机资料副本正在更新。", retryable = true),
        TOO_MANY_CANDIDATES("相关候选超出本次可核对范围。"),
        CONTENT_LIMIT("获准资料超过本次分析可用的内容上限。"),
        BUSY("手机正在处理另一条资料查询。", retryable = true),
        TIMEOUT("手机资料查询超时。", retryable = true),
        LOCAL_READ_FAILED("手机暂时无法读取资料副本。", retryable = true);

        val result get() = failure == null
    }

    fun message(zone: ZoneId = ZoneId.systemDefault()): String {
        state.failure?.let { return "本次知识库调用失败：$it" }
        val time = FORMAT.withZone(zone).format(Instant.ofEpochMilli(checkNotNull(syncedAt)))
        return when (state) {
            State.FOUND -> "找到获准的历史资料 · 手机副本同步于 $time"
            State.NO_MATCH -> "在本次授权范围内未找到符合条件的资料 · 手机副本同步于 $time"
            else -> error("Unknown history result")
        }
    }

    fun writeTo(plan: JSONObject, grantRevision: String) {
        require(grantRevision.isNotBlank())
        plan.put(PLAN_KEY, JSONObject().put("state", state.name).put("syncedAt", syncedAt).put("grant", grantRevision))
    }

    companion object {
        const val PLAN_KEY = "local_library_lookup"
        private val FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")

        fun fromPlan(plan: String, currentGrant: String?): LibraryNotice? = runCatching {
            val json = JSONObject(plan).getJSONObject(PLAN_KEY)
            if (currentGrant == null || json.optString("grant") != currentGrant) return null
            val state = State.valueOf(json.getString("state"))
            val syncedAt = if (json.has("syncedAt")) json.getLong("syncedAt") else null
            LibraryNotice(state, syncedAt)
        }.getOrNull()
    }
}
