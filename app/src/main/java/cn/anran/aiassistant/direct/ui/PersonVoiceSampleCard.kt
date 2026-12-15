package cn.anran.aiassistant.direct.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.VoiceSample
import java.text.DateFormat
import java.util.Date

/** Local audition references must never be handled as rows in voice_samples, even if IDs coincide. */
internal data class LocalVoiceCard(val sample: VoiceSample, val number: Int) {
    val restored get() = sample.state == "RESTORED_CLIP"
    val source get() = (if (restored) "备份样本" else "内置样本") + " $number"
    val playbackKey get() = "person-local-voice:${sample.state}:${sample.id}"
    val removalText get() = if (restored)
        "将移除这条备份样本的本机试听片段。原备份文件保留，不会向云端发送请求。"
    else "将停用这条内置登记在本机的后续比对和本机试听。其他样本仍保留，不会删除云端登记，也不会上传或重新登记。"
}

internal fun localVoiceCards(samples: List<VoiceSample>, generation: Long, members: Set<String>): List<LocalVoiceCard> {
    val numbers = mutableMapOf<String, Int>()
    return samples.asSequence().filter {
        it.state in setOf("PRESET_CLIP", "RESTORED_CLIP") && it.personId in members &&
            it.generation == generation && it.deleteRequestedAt == null && it.recordingId.isEmpty() &&
            it.pcmHash.isNotBlank() && it.startSample == 0L && it.endSample > 0L
    }.distinctBy { it.state to it.id }.map { sample ->
        val index = (numbers[sample.state] ?: 0) + 1
        numbers[sample.state] = index
        LocalVoiceCard(sample, index)
    }.toList()
}

internal fun localVoiceSummary(registered: Int?, cards: List<LocalVoiceCard>): String {
    val presets = cards.count { !it.restored }
    val restored = cards.size - presets
    return listOfNotNull(
        when {
            registered != null && registered > 0 -> "内置登记 $registered 份 · 可在本机试听 $presets 份"
            presets > 0 -> "内置样本可试听 $presets 份"
            else -> null
        },
        if (restored > 0) "备份样本 $restored 份 · 仅供本机试听" else null
    ).joinToString("\n")
}

@Composable
internal fun PersonVoiceSampleCard(
    sample: VoiceSample,
    recording: Recording?,
    busy: Boolean,
    includedInCurrentStream: Boolean,
    onRemove: () -> Unit,
    local: LocalVoiceCard? = null,
    actions: @Composable () -> Unit,
) {
    var showDetails by remember(sample.id) { mutableStateOf(false) }
    var showTechnical by remember(sample.id) { mutableStateOf(false) }
    val label = voiceSampleLabel(sample, includedInCurrentStream)
    val hasSource = sample.recordingId.isNotBlank()
    val source = when {
        local != null -> local.source
        !hasSource -> "原会话已删除"
        recording?.endReason == "VOICE_SAMPLE_FILE" -> "本地音频"
        recording?.endReason?.startsWith("VOICE_SAMPLE") == true -> "现场录制"
        else -> "会话片段"
    }
    val duration = ((sample.endSample - sample.startSample).coerceAtLeast(0) + 8_000) / 16_000
    val time = remember(recording?.startedAt) {
        recording?.startedAt?.let { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it)) }
    }
    val detail = listOfNotNull("$duration 秒".takeIf { duration > 0 }, time).joinToString(" · ")
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall,
            modifier = confirmedMotion(sample.state.takeIf { it == "READY" && sample.deleteRequestedAt == null }, 220))
        Text(listOf(source, detail).filter { it.isNotBlank() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        ActionRow {
            actions()
            if(sample.state!="DELETED"&&sample.deleteRequestedAt==null)
                TextButton(enabled=!busy,onClick=onRemove){Text("移除",color=MaterialTheme.colorScheme.error)}
            TextButton(onClick = { showTechnical = false; showDetails = true }) { Text("详情") }
        }
    }
    if (showDetails) AlertDialog(
        onDismissRequest = { showDetails = false },
        title = { Text("样本详情") },
        text = {
            FormBody {
                Text(label)
                Text(listOf(source, detail).filter { it.isNotBlank() }.joinToString(" · "))
                if (local != null) {
                    Text(if (local.restored) "恢复的片段仅供本机试听，不会用于声纹比对或云端登记。"
                        else "试听仅在本机播放。已有登记继续按现有授权参与比对。")
                } else TextButton(onClick = { showTechnical = !showTechnical }) {
                    Text(if (showTechnical) "收起技术信息" else "技术信息")
                }
                if (local == null && showTechnical) {
                    if (hasSource && duration > 0) {
                        val start = DateUtils.formatElapsedTime(sample.startSample / 16_000)
                        val end = DateUtils.formatElapsedTime(sample.endSample / 16_000)
                        Text("原音位置 $start–$end")
                    }
                    Text("临时文件 ${sample.cleanupState} · 云端删除 ${sample.providerDeleteState}")
                    sample.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showDetails = false }) { Text("关闭") } },
        dismissButton = {
            if (sample.state != "DELETED" && sample.deleteRequestedAt == null) {
                TextButton(enabled = !busy, onClick = { showDetails = false; onRemove() }) {
                    Text("移除此样本", color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}

internal fun CaptureView.activeVoiceRecording(): String? =
    sessionId?.takeIf { mode == "ACTIVE" && !waitingForInputRelease && !inputRecovering && !pausedConversation }

internal fun voiceSampleLabel(sample: VoiceSample, includedInCurrentStream: Boolean): String {
    if (sample.deleteRequestedAt != null && sample.state != "DELETED") return "已停止使用"
    return when (sample.state) {
        "PRESET_CLIP" -> if (includedInCurrentStream) "本机可试听 · 已用于本场识别" else "本机可试听"
        "RESTORED_CLIP" -> "仅供本机试听"
        "CAPTURING" -> "录制中"
        "LOCAL_REVIEW" -> "本机待审核"
        "WAITING_SOURCE_SEAL" -> "本机已登记 · 等待原音封口"
        "QUEUED" -> "已加入登记队列"
        "PREPARING", "UPLOADING", "SUBMITTING" -> "正在登记声纹"
        "VERIFYING" -> "正在核对云端登记"
        "UNKNOWN_SUBMISSION", "UNKNOWN_REVIEW_REQUIRED" -> "云端登记结果待确认"
        "READY" -> if (includedInCurrentStream) "云端已登记 · 已用于本场识别" else "云端已登记"
        "SOURCE_DELETED_DISABLED" -> "已停用 · 原音不可用"
        "QUALITY_REJECTED" -> "样本质量未通过"
        "WAITING_CONFIG", "WAITING_AUTH", "WAITING_STORAGE", "WAITING_GROUP" -> "等待配置或授权"
        "DELETED" -> "已移除"
        else -> "样本需核对"
    }
}

internal fun personVoiceStatus(
    person: cn.anran.aiassistant.direct.data.Person,
    included: Boolean, ready: Boolean, entries: List<VoiceSample>,
): String {
    val active=entries.filter { it.deleteRequestedAt==null && it.state!="DELETED" }
    return when {
        person.revokedAt!=null -> "已撤回"
        !included -> "已排除"
        ready -> "可用"
        active.any{it.state=="READY"} -> "已登记 · 暂不可用"
        active.any{it.state in setOf("QUEUED","PREPARING","UPLOADING","SUBMITTING","VERIFYING","WAITING_SOURCE_SEAL")} -> "登记中"
        active.any{it.state=="CAPTURING"} -> "采集中"
        active.any{it.state=="LOCAL_REVIEW"} -> "待试听"
        active.any{it.state.startsWith("UNKNOWN")||it.state.startsWith("WAITING")} -> "待核对"
        active.isNotEmpty() -> "登记失败"
        else -> "未添加"
    }
}
