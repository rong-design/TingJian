package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.SummaryCatalogReader
import org.json.JSONObject
import cn.anran.aiassistant.direct.summary.SummaryRepository
import cn.anran.aiassistant.direct.summary.completedSummaryResult
import cn.anran.aiassistant.direct.summary.summaryAudioSource

/** A user-selected local view never changes the analysis job, its permissions, or a provider receipt. */
internal object LocalAnalysisProjection {
    enum class Outcome { UNAVAILABLE, EMPTY, READY, RESTORED, OUTDATED }

    fun generate(context: Context, logical: String, generation: Long, feature: String): Outcome {
        if (feature != PostMeetingSettings.CHAPTERS && feature != PostMeetingSettings.MAP) return Outcome.UNAVAILABLE
        return OperationGate.shared {
            val store = LocalStore.get(context)
            store.runInTransaction<Outcome> {
                check(context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation)
                val job = store.summaries().latestAnalysis(logical, generation)
                    ?: return@runInTransaction Outcome.UNAVAILABLE
                val archived = job.state == "RESTORED_HISTORY"
                val unavailable = if (archived) Outcome.OUTDATED else Outcome.UNAVAILABLE
                val output = completedSummaryResult(store, job, logical, generation)
                    ?: return@runInTransaction unavailable
                if (archived) {
                    // Restore clears live identities. Keep archived attribution local to this historical view.
                    val speaker = JSONObject(job.plan).optJSONObject("coverage")?.optString("speaker_hash")
                        ?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                    val source = SummaryCatalogReader.read(logical, includeHistoricalWallClockHash = true,
                        includeCloudFinals = speaker != null) { sql, args -> store.openHelper.readableDatabase.query(sql, args) }
                    val valid = if (speaker == null) source.hash == job.inputHash || source.historicalWallClockHash == job.inputHash
                        else SummaryPolicy.hash(source.hash + "|speakers:" + speaker) == job.inputHash
                    if (!valid) return@runInTransaction Outcome.OUTDATED
                } else if (!SummaryRepository.matchesSources(context, job)) return@runInTransaction Outcome.UNAVAILABLE
                if (!SummaryPolicy.current(output) { store.summaryAudioSource(logical, it) != null })
                    return@runInTransaction unavailable
                val created = if (feature == PostMeetingSettings.CHAPTERS)
                    ConversationChapterRepository.generate(context, logical, generation, job) != null
                else ConversationMindMapRepository.generate(context, logical, generation, job) != null
                when {
                    !created -> Outcome.EMPTY
                    archived -> Outcome.RESTORED
                    else -> Outcome.READY
                }
            }
        }
    }
}
