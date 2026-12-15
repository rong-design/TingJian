package cn.anran.aiassistant.direct.domain

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.data.SavedConversationMindMap
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.BackupManifest
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.summary.SummaryPolicy
import cn.anran.aiassistant.direct.summary.completedSummaryResult
import cn.anran.aiassistant.direct.summary.summaryAudioSource
import cn.anran.aiassistant.direct.summary.summaryItemCitations
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.Callable

internal data class ConversationMindMapSnapshot(
    val logicalId: String,
    val generation: Long,
    val epoch: Long,
    val revision: Int,
    val document: ConversationMindMap,
) {
    fun matchesSavedSource(saved: SavedConversationMindMap?, nodeId: String, anchor: MindMapSource): Boolean {
        if (saved == null || saved.logicalId != logicalId || saved.revision != revision) return false
        val tree = saved.readDocument()
        return tree.summaryId == document.summaryId && tree.hasSource(nodeId, anchor)
    }
}

internal object ConversationMindMapRepository {
    fun load(context: Context, logical: String): ConversationMindMapSnapshot = OperationGate.shared {
        val generation = generation(context)
        val epoch = OperationGate.epoch.get()
        val store = LocalStore.get(context)
        store.runInTransaction(Callable {
            check(store.mindMaps().hasConversation(logical)) { "会话已不存在" }
            val saved = store.mindMaps().find(logical)
            val tree = saved?.readDocument() ?: ConversationMindMap.empty(title(store, logical))
            ConversationMindMapSnapshot(logical, generation, epoch, saved?.revision ?: 0, tree)
        })
    }

    fun generate(context: Context, logical: String, expectedGeneration: Long, job: LogicalSummaryJob): ConversationMindMapSnapshot? = OperationGate.shared {
        val generation = generation(context)
        check(generation == expectedGeneration) { "数据空间已变化" }
        val epoch = OperationGate.epoch.get()
        val store = LocalStore.get(context)
        store.runInTransaction(Callable {
            val maps = store.mindMaps()
            check(maps.hasConversation(logical)) { "会话已不存在" }
            maps.find(logical)?.let { saved ->
                return@Callable ConversationMindMapSnapshot(logical, generation, epoch, saved.revision, saved.readDocument())
            }
            val tree = initialTree(store, logical, generation, job)?.takeIf { it.nodes.size > 1 } ?: return@Callable null
            val saved = SavedConversationMindMap(logical, 1, System.currentTimeMillis(), tree.encode())
            saved.readDocument()
            check(maps.insert(saved) != -1L) { "导图已有新版本，请重新打开核对" }
            ConversationMindMapSnapshot(logical, generation, epoch, saved.revision, tree)
        })
    }

    fun save(context: Context, baseline: ConversationMindMapSnapshot, edited: ConversationMindMap): ConversationMindMapSnapshot =
        OperationGate.shared {
            check(baseline.generation == generation(context) && baseline.epoch == OperationGate.epoch.get()) { "数据空间已变化" }
            check(baseline.revision > 0) { "请先生成导图" }
            val old = baseline.document.nodes.associateBy { it.id }
            require(edited.summaryId == baseline.document.summaryId)
            require(edited.nodes.all { node -> node.sources == old[node.id]?.sources.orEmpty() })
            val next = Math.addExact(baseline.revision, 1)
            val row = SavedConversationMindMap(baseline.logicalId, next, System.currentTimeMillis(), edited.encode())
            row.readDocument()
            val store = LocalStore.get(context)
            store.runInTransaction(Callable {
                val dao = store.mindMaps()
                check(dao.hasConversation(baseline.logicalId)) { "会话已不存在" }
                val committed = dao.update(row.logicalId, baseline.revision, next, row.updatedAt, row.document) == 1
                check(committed) { "导图已有新版本，请重新打开核对" }
                baseline.copy(revision = next, document = edited)
            })
        }

    fun source(context: Context, snapshot: ConversationMindMapSnapshot, nodeId: String, anchor: MindMapSource): Utterance? =
        OperationGate.shared {
            if (snapshot.generation != generation(context) || snapshot.epoch != OperationGate.epoch.get()) return@shared null
            if (!snapshot.document.hasSource(nodeId, anchor)) return@shared null
            val summaryId = snapshot.document.summaryId ?: return@shared null
            val store = LocalStore.get(context)
            store.runInTransaction(Callable {
                val saved = store.mindMaps().find(snapshot.logicalId)
                if (!snapshot.matchesSavedSource(saved, nodeId, anchor)) return@Callable null
                val job = store.summaries().job(summaryId) ?: return@Callable null
                val origin = completedSummaryResult(store, job, snapshot.logicalId, snapshot.generation, allowHistoricalEvidence = true)
                    ?: return@Callable null
                summaryItemCitations(origin, nodeId).firstNotNullOfOrNull { cite ->
                    if (cite.recording != anchor.recordingId || cite.source.substringBefore("#part:") != anchor.turnId ||
                        cite.revision != anchor.revision
                    ) null else store.summaryAudioSource(snapshot.logicalId, cite)?.turn
                }
            })
        }

    private fun title(store: LocalStore, logical: String): String =
        store.business().metadata(logical)?.title?.map { if (it.isISOControl()) ' ' else it }
            ?.joinToString("")?.trim()?.takeIf { it.isNotBlank() && it.length <= 200 } ?: "会话导图"

    private fun initialTree(store: LocalStore, logical: String, generation: Long, job: LogicalSummaryJob): ConversationMindMap? {
        check(store.summaries().job(job.id) == job && job.logicalId == logical && job.generation == generation)
        val output = completedSummaryResult(store, job, logical, generation) ?: return null
        val current = SummaryPolicy.citations(output).all { store.summaryAudioSource(logical, it) != null }
        return if (current) project(title(store, logical), job.id, output) else null
    }

    private fun project(title: String, summary: String, result: JSONObject): ConversationMindMap? =
        try { ConversationMindMap.fromCheckedSummary(title, summary, result) }
        catch (_: IllegalArgumentException) { null }
        catch (_: JSONException) { null }

    private fun generation(context: Context) = context.getSharedPreferences("settings", 0).getLong("generation", 0)
}

internal fun SavedConversationMindMap.readDocument(): ConversationMindMap {
    BackupManifest.uuid(logicalId)
    require(revision in 1 until Int.MAX_VALUE && updatedAt >= 0)
    // The outer NDJSON record escapes the document, which can be larger than its raw UTF-8 size.
    val row = JSONObject().put("logicalId", logicalId).put("revision", revision).put("updatedAt", updatedAt)
        .put("document", document)
    require(row.toString().toByteArray(Charsets.UTF_8).size <= 1024 * 1024)
    return ConversationMindMap.decode(document)
}
