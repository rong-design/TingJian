package cn.anran.aiassistant.direct.ui

import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.recordingTime
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import cn.anran.aiassistant.direct.sheets.SheetsAccess
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val lineBreaks = Regex("[\\r\\n\\u0085\\u2028\\u2029]+")
internal fun singleLineHistoryTitle(title: String) = title.replace(lineBreaks, " ")

internal data class HistoryOrigin(
    val label: String, val imported: Boolean = false, val fileName: String? = null, val importedAt: Long? = null,
    val medium:String?=null,val automatic:Boolean=false,val history:Boolean=false,val estimated:Boolean=false,
)

// Old imported recordings can retain the explicit import marker even without session-info.
// startedAt is the editable recording date. It is never a substitute for addedAt.
internal fun historyOrigin(raw: String?, endReason: String?): HistoryOrigin {
    val info = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
    val source = info?.optString("source")
    val markedImport = endReason == AudioImportRepository.IMPORTED
    if (markedImport && (source == "MANUAL" || source == "AUTO")) return HistoryOrigin("来源待核对")
    if (source == "IMPORT" || markedImport) {
        val name = (info?.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val addedAt = info?.opt("addedAt")?.toString()?.toLongOrNull()?.takeIf { it in 1L..253402300799999L }
        val medium=cn.anran.aiassistant.direct.phonesync.callSources[info?.optString("mediaOrigin")]
        val automatic=info?.optBoolean("autoSync")==true
        return HistoryOrigin(medium?:"本地导入", true, name, addedAt,medium,automatic,
            info?.optBoolean("syncHistory")==true,info?.optBoolean("estimated")==true)
    }
    return HistoryOrigin(when (source) {
        "MANUAL" -> "手动开启"
        "AUTO" -> "自动感知"
        else -> "未记录"
    })
}

internal fun speakerSummary(speakers: Collection<ReadingSpeaker>): String {
    val keys = speakers.asSequence().filter { it.counted }.map { it.key }.toSet()
    val identified = keys.count { it.person != null }
    val groups = keys.size - identified
    return listOfNotNull(
        "$identified 位已识别".takeIf { identified > 0 },
        "$groups 个发言分组".takeIf { groups > 0 },
    ).joinToString(" · ").ifEmpty { "暂无识别结果" }
}

@Composable
internal fun ConversationInfoDialog(
    logical: String, generation: Long, store: LocalStore, segments: List<Recording>,
    speakers: Map<String, ReadingSpeaker>?, onEdit: () -> Unit, onDismiss: () -> Unit,
) {
    val first = segments.firstOrNull()
    val details by remember(logical, generation, first?.endReason) {
        store.maintenance().observeValue(SessionInfo.key(logical)).map { historyOrigin(it, first?.endReason) to SessionInfo.place(it) }
    }.collectAsState(initial = null)
    val origin = details?.first
    val summary = remember(speakers) { speakers?.let { speakerSummary(it.values) } }
    val date = remember { DateFormat.getDateTimeInstance() }
    AlertDialog(
        onDismissRequest = onDismiss, title = { Text("会话信息") },
        text = {
            FormBody {
                origin?.let { source ->
                    Text("对话来源 · " + source.label)
                    if (source.imported) {
                        Text("加入方式 · " + when {
                            source.history -> "历史录音补录"
                            source.automatic -> "自动同步"
                            else -> "手动导入"
                        })
                        Text("导入文件名 · " + (source.fileName ?: "未记录"))
                        Text("导入时间 · " + (source.importedAt?.let { date.format(Date(it)) } ?: "未记录"))
                    }
                } ?: Text("正在读取对话来源…")
                if (first != null) {
                    Text("对话时间 · " + date.format(Date(first.startedAt)) + if(origin?.estimated==true)"（估算）" else "")
                    Text("录音时长 · " + recordingTime(segments.sumOf { it.samples } / 16_000))
                }
                val place = details?.second.orEmpty()
                if(place.isNotBlank()) Text("对话地点 · " + place)
                if(first!=null && segments.all { it.endedAt!=null }) {
                    TextButton(onClick=onEdit) { Text("修改时间和地点") }
                }
                if(origin?.imported==true) ImportRosterInfo(store,logical,generation)
                Text("发言人识别 · " + (summary ?: "正在读取…"))
                HorizontalDivider()
                ProjectLinks(logical, generation)
                HorizontalDivider()
                HistorySheetsInfo(logical, generation)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun HistorySheetsInfo(logical: String, generation: Long) {
    val app = LocalContext.current.applicationContext
    // Only read local configuration. A saved grant does not prove the service is reachable.
    var connection by remember(app,generation) { mutableStateOf("正在读取连接设置…") }
    LaunchedEffect(app,generation) {
        connection = try {
            withContext(Dispatchers.IO) {
                val grant = SheetsAccess(app).libraryGrant()?.takeIf { it.optLong("generation", -1) == generation }
                when {
                    grant == null -> "未配置连接"
                    grant.optBoolean("enabled") -> "已配置连接 · 会话同步已开启"
                    else -> "已配置连接 · 会话同步已关闭"
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            "无法读取连接设置，请在「我的」中检查"
        }
    }
    Text("Google Sheets", style = MaterialTheme.typography.titleSmall)
    Text(connection, style = MaterialTheme.typography.bodyMedium)
    SheetsHistoryStatus(logical)
}

@Composable private fun ImportRosterInfo(store:LocalStore,logical:String,generation:Long) {
    val c=LocalContext.current.applicationContext
    var roster by remember(logical,generation){mutableStateOf("")}
    LaunchedEffect(logical,generation){
        roster=withContext(Dispatchers.IO) {
            val key=cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy.importKey(logical)
            val raw=store.maintenance().value(key) ?: return@withContext ""
            runCatching {
                val ids=cn.anran.aiassistant.direct.strategy.StrategySnapshotPolicy.ids(JSONObject(raw),"participants")
                val people=store.voices().allPeople().filter{!it.deleted && it.mergedInto==null}
                val self=cn.anran.aiassistant.direct.identity.SessionParticipants.self(c)
                (listOf("我")+people.filter{it.id in ids && it.id!=self}.map{
                    cn.anran.aiassistant.direct.identity.personChoiceLabel(it,people)
                }).joinToString("、")
            }.getOrDefault("")
        }
    }
    if(roster.isNotBlank()) Text("录前识别名单 · "+roster)
}
