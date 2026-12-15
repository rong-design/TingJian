package cn.anran.aiassistant.direct.maintenance

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** Local receipts only. No file location, hash, credentials or backup identifier. */
internal data class BackupStamp(val createdAt: Long, val bytes: Long)

internal object BackupHistory {
    const val LAST = "last_verified_backup"
    const val HISTORY = "verified_backup_dates"

    private fun stamp(value: JSONObject?): BackupStamp? {
        value ?: return null
        val at = value.optLong("createdAt")
        val bytes = value.optLong("bytes")
        return if (at > 0 && bytes > 0) BackupStamp(at, bytes) else null
    }

    fun read(last: String?, history: String?): List<BackupStamp> {
        val receipt = runCatching { JSONObject(last.orEmpty()) }.getOrNull()
        if (receipt?.optBoolean("destinationReadbackVerified") != true) return emptyList()
        val latest = stamp(receipt) ?: return emptyList()
        val earlier = runCatching { JSONArray(history.orEmpty()) }.getOrNull()
        return buildList {
            add(latest)
            if (earlier != null) for (i in 0 until minOf(30, earlier.length())) {
                stamp(earlier.optJSONObject(i))?.let { if (it !in this && size < 30) add(it) }
            }
        }
    }

    fun read(prefs: SharedPreferences) = read(prefs.getString(LAST, null), prefs.getString(HISTORY, null))

    fun append(prefs: SharedPreferences, receipt: JSONObject): Boolean {
        check(receipt.optBoolean("destinationReadbackVerified"))
        val fresh = checkNotNull(stamp(receipt))
        val recent = (listOf(fresh) + read(prefs)).distinct().take(30)
        val dates = JSONArray(recent.map { JSONObject().put("createdAt",it.createdAt).put("bytes",it.bytes) })
        return prefs.edit().putString(LAST, receipt.toString()).putString(HISTORY, dates.toString()).commit()
    }
}
