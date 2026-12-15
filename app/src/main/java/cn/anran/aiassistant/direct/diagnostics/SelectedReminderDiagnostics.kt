package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.data.LocalStore
import java.util.concurrent.Callable
import org.json.JSONObject

internal object SelectedReminderDiagnostics {
    private const val EXISTS = "SELECT 1 FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=? AND endReason NOT LIKE 'VOICE_SAMPLE%' LIMIT 1"
    private const val COUNTS = """SELECT a.deliveryStatus,COUNT(*) FROM rule_alerts a JOIN recordings r ON r.id=a.recordingId
        WHERE a.logicalId=? AND COALESCE(NULLIF(r.logicalId,''),r.id)=a.logicalId AND a.generation=?
          AND r.endReason NOT LIKE 'VOICE_SAMPLE%' GROUP BY a.deliveryStatus"""

    private val allowed = setOf(
        "TEXT", "PRIVATE_AUDIO_PENDING", "TEXT_REPEATED_FACT", "TEXT_NO_OUTPUT_ROUTE", "TEXT_SYSTEM_AUDIO_BLOCKED",
        "TEXT_OUTPUT_ROUTE_UNVERIFIED", "TEXT_AUDIO_FOCUS_DENIED", "TEXT_PRIVATE_OUTPUT_UNAVAILABLE",
        "TEXT_PRIVATE_OUTPUT_INTERRUPTED", "TEXT_EXPIRED", "TEXT_BUSY", "PRIVATE_AUDIO_ATTEMPTED_ISOLATED",
        "PRIVATE_AUDIO_BRIEF_ATTEMPTED_ISOLATED", "RESTORED_NO_REPLAY",
    )

    fun scope(value: String) = JSONObject().put("scope", value)

    fun snapshot(store: LocalStore, logical: String, generation: Long) = store.runInTransaction(Callable {
        val db = store.openHelper.readableDatabase
        if (!db.query(EXISTS, arrayOf(logical)).use { it.moveToFirst() }) return@Callable scope("NOT_FOUND")
        db.query(COUNTS, arrayOf(logical, generation)).use { cursor ->
            report(buildList {
                while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getLong(1))
            })
        }
    })

    internal fun report(rows: List<Pair<String, Long>>): JSONObject {
        val counts = mutableMapOf<String, Long>()
        for ((value, count) in rows) {
            val key = value.takeIf(allowed::contains) ?: "OTHER"
            counts[key] = counts.getOrDefault(key, 0) + count.coerceAtLeast(0)
        }
        return scope("SELECTED_CONVERSATION").put("recorded_delivery_counts", JSONObject(counts))
    }
}
