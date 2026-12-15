package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.strategy.LiveAnalysis
import cn.anran.aiassistant.direct.strategy.LiveSourceOrigin
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

private data class Insight(val text: String, val at: Long, val detail: String?, val source: Utterance?)
private data class InsightHistory(val reminders: List<Insight>, val points: List<Insight>)

@Composable
internal fun HistoryInsights(store: LocalStore, logical: String, generation: Long, turns: List<Utterance>, recordings: Map<String, Recording>,
                             onSource: (Utterance) -> Unit, onDismiss: () -> Unit) {
    var failure by remember(logical, generation) { mutableStateOf(false) }
    var attempt by remember(logical, generation) { mutableIntStateOf(0) }
    val sourceRows = remember(turns) { turns.filter { it.final && !it.hidden }.associateBy { it.id } }
    val flow = remember(store, logical, generation, sourceRows, recordings, attempt) {
        combine(store.reminders().historicalReminders(logical, generation), store.analysis().historicalLiveRuns(logical, generation)) { alerts, runs ->
            val now = System.currentTimeMillis()
            val reminders = alerts.map { alert ->
                val source = sourceRows[alert.sourceId]?.takeIf { it.recordingId == alert.recordingId &&
                    it.revision == alert.sourceRevision && alert.evidence in it.displayText }
                Insight(alert.text, alert.createdAt, when {
                    alert.state == "DISMISSED" -> "当时已隐藏"
                    alert.state == "STALE" || source == null -> "历史提醒 · 请核对当前原话"
                    alert.expiresAt <= now -> "已过期"
                    else -> null
                }, source)
            }
            val points = runs.flatMap(LiveAnalysis::recordedPoints)
            val sourceOrder = points.associateWith { point ->
                LiveAnalysis.sourceOrder(point) { evidence ->
                    val row = sourceRows[evidence.utteranceId]
                    val recording = row?.let { recordings[it.recordingId] }
                    if (row != null && recording != null && row.startSample >= 0)
                        LiveSourceOrigin(recording.id, recording.startedAt, row.startSample)
                    else null
                }
            }
            val latest = points.groupBy { it.topic }.mapValues { (_, entries) ->
                entries.maxBy { sourceOrder.getValue(it) }
            }
            val displayed = points.distinctBy { Triple(it.run.id, it.topic, it.text) }.map { point ->
                val matching = point.evidence.mapNotNull { item ->
                    sourceRows[item.utteranceId]?.takeIf { row ->
                        row.revision == item.revision && item.quote in row.displayText
                    }
                }
                Insight(point.text, point.run.createdAt, when {
                    point.run.state != "COMPLETE" || matching.size != point.evidence.size -> "历史重点 · 请核对当前原话"
                    latest[point.topic] != point -> "此议题后来已更新"
                    else -> null
                }, matching.firstOrNull())
            }
            InsightHistory(reminders, displayed)
        }.flowOn(Dispatchers.Default).catch { failure = true }
    }
    val history by key(flow) { flow.collectAsState(initial = null) }
    var showPoints by remember(logical, generation) { mutableStateOf(false) }
    val reminderScroll = rememberLazyListState()
    val pointScroll = rememberLazyListState()
    val timeFormat = remember { DateFormat.getTimeInstance(DateFormat.SHORT) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("当时提醒与实时重点") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TabRow(selectedTabIndex = if (showPoints) 1 else 0) {
                Tab(selected = !showPoints, onClick = { showPoints = false }, text = { Text("提醒") })
                Tab(selected = showPoints, onClick = { showPoints = true }, text = { Text("重点") })
            }
            val result = history
            when {
                failure -> Column {
                    Text("暂时无法读取这次会话的提醒与重点。")
                    TextButton(onClick = { failure = false; attempt++ }) { Text("重试") }
                }
                result == null -> Text("正在读取会话记录…")
                else -> {
                    val entries = if (showPoints) result.points else result.reminders
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp),
                        state = if (showPoints) pointScroll else reminderScroll, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (entries.isEmpty()) item { Text(if (showPoints) "本次会话未记录实时重点。" else "本次会话未记录提醒。") }
                        items(entries) { entry ->
                            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                Text(entry.text)
                                Text(listOfNotNull(timeFormat.format(Date(entry.at)), entry.detail).joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                entry.source?.let { source ->
                                    TextButton(onClick = { onSource(source) }) { Text("查看原话") }
                                }
                            }
                        }
                    }
                }
            }
        } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
