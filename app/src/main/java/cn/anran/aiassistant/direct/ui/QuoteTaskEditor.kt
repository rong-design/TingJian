package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.TaskRepository
import cn.anran.aiassistant.direct.domain.createFromQuote
import cn.anran.aiassistant.direct.domain.taskSourceAvailable
import kotlinx.coroutines.*
import java.util.UUID

@Composable
internal fun QuoteTaskEditor(logical: String, generation: Long, row: Utterance, onDismiss: () -> Unit, onNotice: (String) -> Unit) {
    if (!taskSourceAvailable(row)) {
        LaunchedEffect(row) { onDismiss(); onNotice("请等这段原话定稿后再记为任务") }
        return
    }
    key(logical, generation, row) {
        val context = LocalContext.current.applicationContext
        val id = remember { UUID.randomUUID().toString() }
        val scope = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        TaskEditor(TaskForm(generation = generation, sourceQuote = row.displayText), busy, error, false,
            onDismiss = { if (!busy) onDismiss() }) { title, owner, due, status, notes ->
            if (busy) return@TaskEditor
            busy = true
            scope.launch {
                try {
                    val scheduled = withContext(Dispatchers.IO) {
                        TaskRepository.createFromQuote(context, id, logical, generation, row, title, owner, due, status, notes)
                    }
                    onDismiss()
                    onNotice(if (scheduled) "已保存任务" else "任务已保存，请稍后核对日历同步")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    error = "任务未保存，请核对原话与会话是否已变化。"
                } finally { busy = false }
            }
        }
    }
}

@Composable
internal fun TaskQuotePicker(
    turns: List<Utterance>, people: Map<String, ReadingSpeaker>, loading: Boolean,
    onDismiss: () -> Unit, onSelect: (Utterance) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val rows = remember(turns, query) {
        turns.filter { taskSourceAvailable(it) && it.displayText.contains(query.trim(), ignoreCase = true) }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("选择一句原话") }, text = {
        Column {
            JournalSearch(query, "搜索本次转写") { query = it }
            Spacer(Modifier.height(8.dp))
            when {
                loading -> Text("正在读取转写…")
                rows.isEmpty() -> SettingNote(if (query.isBlank()) "还没有定稿的原话，请稍后再试。" else "没有找到这句话，换个关键词试试。")
                else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
                    items(rows, key = { it.id }) { row ->
                        Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { onSelect(row) }.padding(vertical = 10.dp)) {
                            Text(people[row.id]?.filterName ?: "未标注发言人", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary)
                            Text(row.displayText, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                        SettingsDivider()
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}
