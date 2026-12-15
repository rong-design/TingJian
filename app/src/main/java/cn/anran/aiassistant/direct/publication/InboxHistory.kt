package cn.anran.aiassistant.direct.publication

import cn.anran.aiassistant.direct.data.ConversationEdit
import org.json.JSONObject
import java.util.UUID

/** Optional disclosure scope. A missing scope always means latest-material uploads only. */
internal data class InboxHistoryScope(val revision: String, val generation: Long, val afterSequence: Long) {
    init {
        require(UUID.fromString(revision).toString() == revision && generation >= 0 && afterSequence >= 0)
    }
    fun allows(event: ConversationEdit) = event.generation == generation && event.id > afterSequence
    fun encode() = JSONObject().put("format", 1).put("revision", revision)
        .put("generation", generation).put("after_sequence", afterSequence)

    companion object {
        fun read(grant:JSONObject,generation:Long):InboxHistoryScope? =
            grant.optJSONObject("history_scope")?.let { value ->
                runCatching { decode(value).takeIf { it.generation==generation } }.getOrNull()
            }

        fun decode(value: JSONObject): InboxHistoryScope {
            require(value.get("format") == 1)
            fun integer(key:String):Long {
                val number=value.get(key)
                require(number is Number)
                return checkNotNull(number.toString().toLongOrNull())
            }
            return InboxHistoryScope(value.getString("revision"),integer("generation"),integer("after_sequence"))
        }
    }
}
