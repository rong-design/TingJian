package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.LogicalSummaryJob
import cn.anran.aiassistant.direct.domain.LocalAnalysisProjection
import cn.anran.aiassistant.direct.summary.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal fun List<LogicalSummaryJob>.forOutput(feature: String) =
    firstOrNull { PostMeetingSelection.visible(it, feature) }

@Composable
internal fun PartialAnalysisNotice(job: LogicalSummaryJob?) {
    if (remember(job) { PostMeetingSelection.partial(job) }) {
        Text("部分完成 · 部分条目未通过原话核对，已保留通过核对的内容。", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun PostMeetingAction(
    logical: String, generation: Long, feature: String, label: String, job: LogicalSummaryJob?,
    onNotice: (String) -> Unit, empty: Boolean, allowGeneration: Boolean = true,
    onLocalReady: () -> Unit = {},
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val scope = rememberCoroutineScope()
    val grant = rememberSummaryHistoryGrant(generation)
    val plan = remember(job) { job?.let { runCatching { JSONObject(it.plan) }.getOrNull() } }
    val budget = remember(job) { plan?.let { SummaryRequestBudget.suggestedLimit(job?.error, it) } }
    val status = summaryActivityMessage(job?.state, job?.error)?.replace("纪要", label)
    val attention = summaryReviewMessage(job?.state, job?.error, job?.policy, grant, budget)?.replace("纪要", label)
    var confirming by remember(logical, generation, feature, job) { mutableStateOf(false) }
    var busy by remember(logical, generation, feature) { mutableStateOf(false) }
    if (status != null) Text(status, style = MaterialTheme.typography.labelLarge)
    if (job != null && plan != null && job.state in setOf("QUEUED", "RUNNING", "WAITING_ACTIVE", "UNKNOWN",
            "NEEDS_REVIEW", "WAITING_BUDGET", "WAITING_CONFIG", "PAUSED")) {
        val maps = remember(job) { runCatching {
            val ids = plan.getJSONArray("maps")
            require(ids.length() in 1..512)
            List(ids.length()) { ids.getString(it) }.also { require(it.distinct().size == it.size) }
        }.getOrNull() }
        if (maps != null) {
            val count by remember(logical, generation, maps) {
                store.summaries().observeCompletedMaps(logical, generation, maps)
            }.collectAsState(initial = null)
            count?.let { Text("已保存 $it / ${maps.size} 批", style = MaterialTheme.typography.labelMedium) }
        }
    }
    if (busy || (job?.state == "RUNNING" && !LocalReducedMotion.current))
        LinearProgressIndicator(Modifier.fillMaxWidth())
    if (attention != null) Text(attention, style = MaterialTheme.typography.bodySmall)
    PartialAnalysisNotice(job)
    if (empty && job?.state == "COMPLETE" && feature != PostMeetingSettings.TASKS)
        Text("本次没有可用于生成${label}的原话要点。", style = MaterialTheme.typography.bodyMedium)
    val canResume = status == null || SummarySubmission.canSkipWaitingHistory(job?.state, job?.error)
    val hasBudget = job?.state != "WAITING_BUDGET" || budget != null || SummaryRequestBudget.needsLegacyRecheck(job.error)
    if (canResume && hasBudget && (allowGeneration || attention != null)) {
        val button = if (job == null) "生成$label" else "重新生成$label"
        FilledTonalButton(enabled = !busy, onClick = { confirming = true }) { Text(button) }
        if (confirming) AlertDialog(
            onDismissRequest = { confirming = false }, title = { Text("$button？") },
            text = { DialogText(listOfNotNull(attention,
                "优先复用本场已核对的结果。需要云端分析时可能产生费用。",
                if (feature == PostMeetingSettings.TASKS) "候选由你确认后才加入任务。" else null,
            ).joinToString("\n")) },
            confirmButton = { TextButton(onClick = {
                confirming = false
                busy = true
                scope.launch {
                    try {
                        val local = withContext(Dispatchers.IO) {
                            LocalAnalysisProjection.generate(context, logical, generation, feature)
                        }
                        when (local) {
                            LocalAnalysisProjection.Outcome.READY -> onLocalReady()
                            LocalAnalysisProjection.Outcome.RESTORED -> {
                                onLocalReady()
                                onNotice("已使用备份中的历史分析，人物信息以当时记录为准。")
                            }
                            LocalAnalysisProjection.Outcome.OUTDATED -> onNotice("原话已变化，请先重新整理当前会话。")
                            LocalAnalysisProjection.Outcome.EMPTY -> onNotice("已核对本地结果，暂无可整理的要点。")
                            LocalAnalysisProjection.Outcome.UNAVAILABLE -> {
                                val message = withContext(Dispatchers.IO) {
                                    LogicalSummaries.regenerate(context, logical, generation, job, feature)
                                }
                                if (message != LogicalSummaries.SCHEDULED_MESSAGE) onNotice(message)
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (blocked: SummaryRetryUnavailable) { onNotice(summaryRetryMessage(blocked.reason).replace("纪要", label)) }
                    catch (_: Exception) { onNotice("${label}生成失败，请稍后重试。") }
                    finally { busy = false }
                }
            }) { Text("生成") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } },
        )
    }
}
