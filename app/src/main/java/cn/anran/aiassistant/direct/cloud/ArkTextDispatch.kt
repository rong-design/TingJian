package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.security.ArkTextModels
import org.json.JSONObject

/** Separate call lifetimes for live analysis and after-conversation analysis. */
internal object ArkTextDispatch {
    const val CONFIGURATION_CHANGED = "ARK_TEXT_CONFIGURATION_CHANGED"
    val realtime = FileVoiceScope(CONFIGURATION_CHANGED)
    val summary = FileVoiceScope(CONFIGURATION_CHANGED)

    /** Invalidate in-flight operations even when the user turns access back on immediately. */
    fun revokeAnalysis(persist: () -> Unit) {
        realtime.beginChange()
        summary.beginChange()
        try { persist() } finally {
            summary.endChange()
            realtime.endChange()
        }
    }

    @Synchronized fun update(after: JSONObject?, readCurrent: () -> JSONObject?, persist: () -> Unit) {
        val before = if (after == null) null else readCurrent()?.let(::ArkTextModels)
        val next = after?.let(::ArkTextModels)
        val changed = mutableListOf<FileVoiceScope>()
        if (before == null || next == null || before.key != next.key || before.realtime != next.realtime)
            changed.add(realtime)
        if (before == null || next == null || !before.sameSummaryConfiguration(next))
            changed.add(summary)
        changed.forEach { it.beginChange() }
        try {
            persist()
        } finally {
            changed.forEach { it.endChange() }
        }
    }
}
