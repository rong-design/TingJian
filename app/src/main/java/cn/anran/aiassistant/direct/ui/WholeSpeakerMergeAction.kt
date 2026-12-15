package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import cn.anran.aiassistant.direct.identity.ShortVoiceReview
import cn.anran.aiassistant.direct.identity.WholeConversationSpeakers

@Composable
internal fun WholeSpeakerMergeAction(logical: String, generation: Long, hasTranscript: Boolean, onNotice: (String) -> Unit) {
    val context = LocalContext.current
    val name = WholeConversationSpeakers.workName(logical, generation)
    val flow = remember(context, name) { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow(name) }
    val jobs by key(flow) { flow.collectAsStateWithLifecycle(emptyList()) }
    val started = remember(context, name) { WholeConversationSpeakers.observeLatestJob(context, logical, generation) }
    val latestId by key(started) { started.collectAsStateWithLifecycle(null) }
    val active = jobs.firstOrNull { it.state == WorkInfo.State.RUNNING } ?: jobs.firstOrNull { !it.state.isFinished }
    val latest = latestId?.let { id -> jobs.firstOrNull { it.id.toString() == id } } ?: jobs.lastOrNull()
    val unavailable = latest?.outputData?.getString("state")
    val status = when (active?.state ?: latest?.state) {
        WorkInfo.State.RUNNING -> "正在本机比对整场原音"
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> "等待本机处理"
        WorkInfo.State.SUCCEEDED, WorkInfo.State.FAILED -> {
            val merged = latest?.outputData?.getInt("merged", 0) ?: 0
            val named = latest?.outputData?.getInt("named", 0) ?: 0
            val unreadable = latest?.outputData?.getInt("unreadable", 0) ?: 0
            when {
                unavailable == "AUTHORIZATION" -> "请先开启声纹比对"
                unavailable == "NO_AUDIO" -> "本机没有可读取的原音"
                unavailable == "ENCODER" -> "本机声纹模型暂不可用"
                unavailable != null || latest?.state == WorkInfo.State.FAILED -> "本次比对未完成，可重试"
                unreadable > 0 && (merged > 0 || named > 0) -> "合并 ${merged} 组，匹配 ${named} 组 · ${unreadable} 段原音无法核对"
                unreadable > 0 -> "${unreadable} 段原音无法核对，已保留原代号"
                merged > 0 && named > 0 -> "已合并 ${merged} 组，匹配 ${named} 组"
                merged > 0 -> "已合并 ${merged} 组"
                named > 0 -> "已匹配 ${named} 组"
                else -> "本次证据不足，已保留原代号"
            }
        }
        else -> null
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = hasTranscript && active == null, onClick = {
            if (!ShortVoiceReview.authorized(context, generation)) onNotice("请先在人物页开启声纹比对。")
            else runCatching { WholeConversationSpeakers.schedule(context, logical, generation, automatic = false) }
                .onFailure { onNotice("暂时无法安排整场比对，请稍后重试。") }
        }) { Text("合并发言人") }
        status?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
    }
}
