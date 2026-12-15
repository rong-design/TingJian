package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.export.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class WorkspaceExport(
    val view: ConversationView, val stamp: ConversationExportStamp,
    val selection: ConversationExportSelection,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationExportSheet(request: WorkspaceExport, exporter: ConversationExportActivityState, dismiss: () -> Unit) {
    val context = LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val formats = request.selection.formats()
    var format by remember(request) { mutableStateOf(formats.first()) }
    val scope = rememberCoroutineScope()
    var copying by remember(request) { mutableStateOf(false) }
    var copyNotice by remember(request, format) { mutableStateOf("") }
    val hasDraft = (request.selection as? ConversationExportSelection.Map)?.draft != null
    var includeDraft by remember(request) { mutableStateOf(false) }
    var external by remember(request) { mutableStateOf(false) }
    var omitted by remember(request) { mutableStateOf(emptySet<String>()) }
    val baseSelection = when {
        request.selection is ConversationExportSelection.Minutes -> request.selection.copy(external = external)
        hasDraft && !includeDraft -> ConversationExportSelection.Map()
        else -> request.selection
    }
    val selection = if (external && baseSelection is ConversationExportSelection.Minutes) baseSelection.copy(omitted = omitted) else baseSelection
    var preview by remember(request, baseSelection) { mutableStateOf<Result<PreparedConversationExport>?>(null) }
    LaunchedEffect(request, baseSelection) {
        preview = withContext(Dispatchers.IO) { runCatching { ConversationExportRepository.prepare(context, request.stamp, baseSelection) } }
    }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * .80f).dp)
                .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("导出${request.view.label}", style = MaterialTheme.typography.titleLarge)
            if (request.selection is ConversationExportSelection.Transcript) {
                val scopeLabel = if (request.selection.speaker == null) "整场对话的转写" else "所选发言人的全部转写"
                Text("导出与复制范围为$scopeLabel。搜索和临时查看上下文不改变范围。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val original = preview?.getOrNull()
            val brief = (original?.content as? ConversationExportContent.Text)?.takeIf { external }
            val content = if (brief == null) original else original.copy(content = externalBrief(brief.briefItems, omitted))
            val ready = content != null && !copying && (brief == null || brief.briefItems.any { it.id !in omitted })
            content?.let { Text(it.title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (request.selection is ConversationExportSelection.Minutes) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !external, onClick = { external = false }, enabled = !copying, label = { Text("对内纪要") })
                    FilterChip(selected = external, onClick = { external = true }, enabled = !copying, label = { Text("对外简报") })
                }
            }
            Column(Modifier.selectableGroup()) {
                for (option in formats) Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(option == format, enabled = !copying, role = Role.RadioButton, onClick = { format = option }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(option == format, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Text(option.label)
                }
            }
            if (hasDraft) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeDraft, onCheckedChange = { includeDraft = it })
                Text("导出当前草稿")
            }
            when {
                preview == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                brief != null -> {
                    Text(if (brief.briefItems.isEmpty()) "当前没有可分享的已确认决定或待办" else "核对内容与人名",
                        style = MaterialTheme.typography.titleSmall)
                    for (item in brief.briefItems) {
                        val checked = item.id !in omitted
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = !copying,
                            role = Role.Checkbox, onValueChange = { omitted = if (it) omitted - item.id else omitted + item.id }),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked, onCheckedChange = null)
                            Spacer(Modifier.width(8.dp))
                            Column { Text(item.section, style = MaterialTheme.typography.labelSmall); Text(item.text) }
                        }
                    }
                }
                content != null -> ExportContentPreview(content.content)
                else -> Text("无法读取当前范围，请返回核对记录后重试。", color = MaterialTheme.colorScheme.error)
            }
            if (copyNotice.isNotEmpty()) Text(copyNotice, style = MaterialTheme.typography.bodySmall)
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = ready, onClick = {
                val ticket = ConversationExportSave.clipboardTicket()
                copying = true
                scope.launch {
                    val pending = java.util.concurrent.atomic.AtomicReference<ConversationExportSave>()
                    try {
                        val file = withContext(Dispatchers.IO) {
                            val fresh = ConversationExportRepository.prepare(context, request.stamp, selection)
                            check(fresh == content)
                            ConversationExportSave.prepare(context, request.stamp, selection, format, fresh).also(pending::set)
                        }
                        check(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                        file.share(context, ticket)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        copyNotice = "未能分享，请重新打开窗口，核对内容后重试。"
                    } finally {
                        pending.getAndSet(null)?.discard()
                        copying = false
                    }
                }
            }) { Text("系统分享") }
            if (selection is ConversationExportSelection.Transcript && format == ConversationExportFormat.TXT) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (withSource in listOf(false, true)) OutlinedButton(modifier = Modifier.weight(1f), enabled = content != null && !copying, onClick = {
                        val ticket = ConversationExportSave.clipboardTicket()
                        copying = true
                        scope.launch {
                            try {
                                val text = withContext(Dispatchers.IO) {
                                    val current = ConversationExportRepository.prepare(context, request.stamp, selection)
                                    check(current == content) { "TRANSCRIPT_PREVIEW_CHANGED" }
                                    val body = current.content as ConversationExportContent.Text
                                    val paragraphs = body.paragraphs
                                    // Leave room for Binder metadata. Never copy a truncated transcript.
                                    if (paragraphs.sumOf { it.text.length.toLong() + 2 } > 400_000) null
                                    else buildString { ConversationExportFiles.appendText(this, paragraphs.asSequence()) }
                                }
                                if (text == null) copyNotice = "转写较长，请使用「保存到文件」导出全文。"
                                else {
                                    check(lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
                                    val clip = android.content.ClipData.newPlainText("听见转写", clipboardTranscript(text, request.stamp.logicalId, withSource))
                                    clip.description.extras = android.os.PersistableBundle().apply {
                                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                                    }
                                    ConversationExportSave.publishClipboard(ticket) {
                                        ConversationExportRepository.checkCurrent(context, request.stamp)
                                        context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                                    }
                                    copyNotice = "已复制转写"
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                copyNotice = if (error.message == "TRANSCRIPT_PREVIEW_CHANGED")
                                    "转写内容已更新，请重新打开导出窗口后复制。"
                                else "未能复制，请重新打开导出窗口或保存到文件。"
                            } finally {
                                copying = false
                            }
                        }
                    }) { Text(if (withSource) "复制带来源" else "复制") }
                }
            }
            Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = ready, onClick = {
                    content?.let { exporter.prepare(context, request.stamp, selection, format, it) }
                    dismiss()
                }) { Text("保存到文件") }
            }
        }
    }
}

@Composable private fun ExportContentPreview(content: ConversationExportContent) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            when (content) {
                is ConversationExportContent.Text -> {
                    val paragraphs = content.paragraphs
                    paragraphs.take(7).forEach {
                        Text(it.text, maxLines = 4, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            style = if (it.style == ExportParagraphStyle.BODY) MaterialTheme.typography.bodySmall
                            else MaterialTheme.typography.titleSmall)
                    }
                    if (paragraphs.size > 7) Text("这里只显示开头，文件包含全部内容。", style = MaterialTheme.typography.labelSmall)
                }
                is ConversationExportContent.Tasks -> {
                    Text("${content.rows.size} 项待办", style = MaterialTheme.typography.titleSmall)
                    content.rows.take(6).forEach { Text("${it.title} · ${it.status}", style = MaterialTheme.typography.bodySmall) }
                }
                is ConversationExportContent.Map -> {
                    Text(content.document.root.title, style = MaterialTheme.typography.titleSmall)
                    Text("${content.document.nodes.size} 个节点 · 导出完整层级", style = MaterialTheme.typography.bodySmall)
                    content.document.nodes.drop(1).take(5).forEach { Text(it.title, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}

internal fun clipboardTranscript(text:String,logicalId:String,withSource:Boolean):String {
    if(!withSource)return text
    val key=cn.anran.aiassistant.direct.publication.InboxContent.hash(logicalId).take(12).uppercase()
    return text.trimEnd() + "\n\n听见 · TJ-" + key
}
