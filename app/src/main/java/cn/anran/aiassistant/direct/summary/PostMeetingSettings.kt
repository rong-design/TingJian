package cn.anran.aiassistant.direct.summary

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.SessionInfo
import org.json.JSONObject

/** Permission is independent of the five per-feature scheduling preferences. */
internal object PostMeetingSettings {
    const val TITLE = "title"
    const val MINUTES = "minutes"
    const val TASKS = "tasks"
    const val CHAPTERS = "chapters"
    const val MAP = "map"

    private fun prefs(context: Context) = context.getSharedPreferences("settings", 0)
    private fun key(generation: Long, feature: String) = "post-meeting:$generation:$feature"
    fun defaultAuto(feature: String) = feature == TITLE

    fun authorized(context: Context, generation: Long): Boolean {
        val settings = prefs(context)
        return settings.getLong("generation", 0) == generation && settings.getBoolean("cloud_ai", false)
    }

    fun auto(context: Context, feature: String): Boolean {
        val settings = prefs(context)
        return settings.getBoolean(key(settings.getLong("generation", 0), feature), defaultAuto(feature))
    }

    fun setAuto(context: Context, feature: String, enabled: Boolean) {
        val settings = prefs(context)
        settings.edit().putBoolean(key(settings.getLong("generation", 0), feature), enabled).apply()
    }

    internal fun marked(raw: String?): Boolean = raw != null &&
        runCatching { JSONObject(raw).optInt("postMeeting") == 1 }.getOrDefault(false)

    /** New sessions carry a marker independent of the original timestamp of an imported file. */
    fun isNew(context: Context, logical: String, generation: Long): Boolean =
        prefs(context).getLong("generation", 0) == generation &&
            marked(LocalStore.get(context).maintenance().value(SessionInfo.key(logical)))
}
