package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.ContextSuggestion
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.strategy.ContextRecommendations
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ContextSuggestions(recording: String?, kind: String, generation: Long) {
    val context = LocalContext.current
    val dao = remember(context) { LocalStore.get(context).contexts() }
    val repository = StrategyRepository.get(context)
    val coroutine = rememberCoroutineScope()
    val revision by repository.revisions.collectAsState()
    val pending by key(recording, generation, revision, kind) {
        remember { if (recording != null) dao.observePending(recording, generation, revision, kind) else flowOf(emptyList()) }
            .collectAsState(initial = emptyList())
    }
    val unknown by key(generation, kind) {
        remember { dao.observeUnknown(generation, kind) }.collectAsState(initial = emptyList())
    }
    val names = remember(revision) { repository.profiles().associate { it.getString("id") to it.getString("name") } }
    var runToReview by remember(recording, generation, revision) { mutableStateOf<String?>(null) }
    var selected by remember(recording, generation, revision) { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    LaunchedEffect(generation, revision) {
        withContext(Dispatchers.IO) { ContextRecommendations.reconcile(context) }
    }

    fun resolve(action: () -> Unit, success: String) {
        busy = true
        coroutine.launch {
            try {
                val saved = withContext(Dispatchers.IO) { runCatching(action).isSuccess }
                message = if (saved) success else "未能完成，请核对当前选择"
                if (saved) runToReview = null
                else withContext(Dispatchers.IO) { ContextRecommendations.reconcile(context) }
            } finally {
                busy = false
            }
        }
    }

    val visible = pending.groupBy { it.runId }
    for ((run, rows) in visible.entries.take(3)) {
        Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
            Column(Modifier.padding(10.dp)) {
                Text(if (kind == "SCENE") "建议场景" else "建议行业", style = MaterialTheme.typography.labelLarge)
                rows.forEach { row ->
                    Text(names[row.profileId] ?: row.profileId, style = MaterialTheme.typography.titleSmall)
                    Text(row.reason, style = MaterialTheme.typography.bodySmall)
                }
                ActionRow {
                    TextButton(enabled = !busy, onClick = {
                        runToReview = run
                        selected = if (kind == "SCENE") setOf(rows.first().id) else rows.take(3).map { it.id }.toSet()
                        message = ""
                    }) { Text("核对本轮建议") }
                    TextButton(enabled = !busy, onClick = {
                        resolve({ ContextRecommendations.reject(context, rows.map { it.id }) }, "已忽略此类建议")
                    }) { Text("忽略") }
                }
            }
        }
    }
    if (unknown.isNotEmpty()) {
        Text("有 ${unknown.size} 条应用结果待核对。可根据上方显示确认当前选择。", style = MaterialTheme.typography.bodySmall)
        TextButton(enabled = !busy, onClick = {
            resolve({ ContextRecommendations.reject(context, unknown.map { it.id }) }, "已关闭待核查记录")
        }) { Text("关闭待核查记录") }
    }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)

    val run = runToReview ?: return
    if (recording == null) return
    val loaded by key(recording, generation, revision, run) {
        remember { dao.observePendingRun(recording, generation, revision, run) }.collectAsState(initial = null)
    }
    val reviewed = loaded.orEmpty()
    val activeIds = reviewed.map { it.id }.toSet()
    fun check(row: ContextSuggestion, checked: Boolean) {
        selected = when {
            !checked -> selected - row.id
            row.kind == "SCENE" -> selected - reviewed.filter { it.kind == "SCENE" }.map { it.id }.toSet() + row.id
            else -> selected + row.id
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) runToReview = null },
        title = { Text("核对本轮建议") },
        text = { FormBody {
            Text(when {
                loaded == null -> "正在核对本轮建议"
                reviewed.isEmpty() -> "本轮建议已变化，可重新查看当前建议"
                else -> "可一并确认场景和行业。选择将用于之后的处理。"
            })
            val industryCount = reviewed.count { it.kind == "INDUSTRY" && it.id in selected }
            for (row in reviewed) {
                val label = if (row.kind == "SCENE") "场景" else "行业"
                CheckOption("$label · ${names[row.profileId] ?: row.profileId}", row.id in selected,
                    enabled = !busy && (row.kind == "SCENE" || row.id in selected || industryCount < 3)) { check(row, it) }
                Text(row.quote, style = MaterialTheme.typography.bodySmall)
            }
        } },
        confirmButton = {
            TextButton(enabled = !busy && selected.any { it in activeIds }, onClick = {
                val ids = selected.intersect(activeIds).toList()
                resolve({ ContextRecommendations.apply(context, ids) }, "已保存选择")
            }) { Text(if (busy) "保存中" else "应用所选") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { runToReview = null }) { Text("取消") } },
    )
}
