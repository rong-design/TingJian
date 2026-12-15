package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.invalidationTrackerFlow
import cn.anran.aiassistant.direct.capture.*
import cn.anran.aiassistant.direct.data.LocalStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Read-only observation of the intake journal. The saved rows open the normal session processing sheet. */
@Composable
internal fun AudioImportQueue(generation: Long, onOpen: (String) -> Unit) {
    val app = LocalContext.current.applicationContext
    var retry by remember(generation) { mutableIntStateOf(0) }
    val source = remember(app, generation, retry) {
        val tick = flow { while (true) { emit(Unit); delay(60_000) } }
        combine(LocalStore.get(app).invalidationTrackerFlow("local_meta", "recordings").conflate(), tick) { _, _ ->
            runCatching {
                AudioImportBatch.list(app, generation).filter { batch ->
                    // The sync log owns filter, failure and duplicate feedback for automatic discoveries.
                    batch.files.any { it.outcome == null }
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }
    val result by source.collectAsStateWithLifecycle(initialValue = null)
    val loaded = result
    if (loaded == null) { LinearProgressIndicator(Modifier.fillMaxWidth()); return }
    val batches = loaded.getOrElse {
        Text("暂时无法读取导入任务")
        TextButton(onClick = { retry++ }) { Text("重试") }
        return
    }
    if (batches.isEmpty()) { Text("暂无导入任务"); return }
    val active by AudioImportWork.live.collectAsStateWithLifecycle()
    val pending = batches.sumOf { it.files.count { file -> file.status.pending } }
    val failed = batches.sumOf { it.files.count { file -> file.status == ImportStatus.FAILED } }
    var visible by rememberSaveable(generation, batches.first().id) { mutableIntStateOf(2) }
    Column(Modifier.fillMaxWidth()) {
        if (pending > 0 || failed > 0) {
            Text(listOfNotNull(if (pending > 0) "$pending 份处理中" else null,
                if (failed > 0) "$failed 份失败" else null).joinToString(" · "))
        }
        val sorted = batches.sortedByDescending { batch -> batch.files.any { it.status.pending } }
        sorted.take(visible).forEach { batch ->
            key(batch.id) {
                val created = remember(batch.created) {
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(batch.created))
                }
                Text("$created · " + batch.files.size + " 份", style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                var limit by rememberSaveable(batch.id) { mutableIntStateOf(3) }
                val files = batch.files.sortedByDescending { it.status.pending }
                for (file in files.take(limit)) key(file.id) {
                    ImportQueueRow(batch, file, active[file.id], onOpen)
                }
                if (files.size > limit) TextButton(onClick = { limit += 5 }) { Text("查看更多文件") }
            }
        }
        if (sorted.size > visible) TextButton(onClick = { visible += 3 }) { Text("查看更多批次") }
    }
}

@Composable
private fun ImportQueueRow(batch: AudioImportBatch, file: PendingImportFile, live: ImportLive?, onOpen: (String) -> Unit) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var issue by remember(file.status) { mutableStateOf<String?>(null) }
    val cancellable = file.status.cancellable && live?.cancellable != false
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (file.status == ImportStatus.SAVED) {
                ImportCloudProgress(file.id, batch.generation)
            } else {
                val text = when (file.status) {
                    ImportStatus.QUEUED -> live?.text ?: "等待接收"
                    ImportStatus.READY -> live?.text ?: "已接收，等待转换"
                    ImportStatus.SAVING -> "正在保存到历史"
                    ImportStatus.FAILED -> file.error ?: "导入失败，请重新选择文件"
                    ImportStatus.DUPLICATE -> file.error ?: "已导入"
                    ImportStatus.CANCELLED -> "已取消"
                    ImportStatus.SAVED -> ""
                }
                Text(text, style = MaterialTheme.typography.bodySmall, color = if (file.status == ImportStatus.FAILED)
                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if (file.status.pending) live?.percent?.let { progress ->
                    LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                }
            }
            issue?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        when {
            cancellable -> TextButton(onClick = {
                scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    val cancelled = withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                        runCatching { AudioImportWork.cancel(app, batch.id, batch.generation, file.id) }.getOrDefault(false)
                    }
                    if (!cancelled) issue = "状态已变化，请核对进度"
                }
            }) { Text("取消") }
            file.status == ImportStatus.SAVED -> TextButton(onClick = { onOpen(file.id) }) { Text("查看") }
            file.status == ImportStatus.DUPLICATE && file.duplicateOf != null ->
                TextButton(onClick = { onOpen(file.duplicateOf) }) { Text("查看已有") }
            !file.status.pending -> TextButton(onClick = {
                scope.launch {
                    val dismissed = withContext(Dispatchers.IO) {
                        runCatching { AudioImportBatch.dismiss(app, batch.generation, file.id) }.isSuccess
                    }
                    if (!dismissed) issue = "暂时无法移除，请稍后重试"
                }
            }) { Text("移除") }
        }
    }
}

@Composable
private fun ImportCloudProgress(logical: String, generation: Long) {
    ImportTranscriptProgress(logical, generation, queue = true)
}
