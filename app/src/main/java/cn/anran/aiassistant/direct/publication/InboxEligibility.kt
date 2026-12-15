package cn.anran.aiassistant.direct.publication

import org.json.JSONObject

/** Authorization follows admission to this installation, independent of the date printed on the recording. */
internal object InboxEligibility {
    fun allows(start: Long, sessionInfo: String?, authorizedAt: Long, edited: Boolean): Boolean {
        if (start <= 0 || authorizedAt < 0) return false
        if (sessionInfo == null) return edited || start >= authorizedAt
        val meta = runCatching { JSONObject(sessionInfo) }.getOrNull() ?: return false
        val added = meta.optLong("addedAt")
        if (meta.optBoolean("autoSync")) {
            return meta.optString("source") == "IMPORT" && meta.optBoolean("syncSheets") &&
                added > 0 && added >= authorizedAt
        }
        if (edited) return true
        if (added > 0) return added >= authorizedAt
        return meta.optString("source") != "IMPORT" && start >= authorizedAt
    }
}
