package cn.anran.aiassistant.direct.ui
import cn.anran.aiassistant.direct.identity.personChoiceLabel

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PlayCircleOutline
import androidx.compose.material.icons.outlined.StopCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.DetailVoiceAudition
import cn.anran.aiassistant.direct.identity.LiveSampleSession
import cn.anran.aiassistant.direct.identity.PersonUsage
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.VoiceSuggestions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
private fun rememberClipAudition(clip: VoiceSuggestions.DetailClip): DetailVoiceAudition.State? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val audition by DetailVoiceAudition.state.collectAsState()
    DisposableEffect(lifecycle, clip.auditionId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) DetailVoiceAudition.stop(clip.auditionId)
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            DetailVoiceAudition.stop(clip.auditionId)
        }
    }
    return audition.takeIf { it.sourceId == clip.auditionId }
}

/** History retains optional audition, including when reading the active conversation in full. */
@Composable
internal fun HistorySampleDialog(
    clip: VoiceSuggestions.DetailClip,
    people: List<Person>,
    onSaved: (VoiceSuggestions.DetailRegistration) -> Unit,
    onDismiss: () -> Unit,
    timelineOffset: Long = 0L,
) = DetailSampleDialog(clip, people, onSaved, onDismiss, timelineOffset, reviewRequired = false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailSampleDialog(
    clip: VoiceSuggestions.DetailClip,
    people: List<Person>,
    onSaved: (VoiceSuggestions.DetailRegistration) -> Unit,
    onDismiss: () -> Unit,
    timelineOffset: Long = 0L,
    reviewRequired: Boolean = true,
) = key(clip, reviewRequired) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val form = remember { HistorySampleForm(reviewRequired) }
    val live = remember { LiveSampleSession.open(clip.logical, clip.generation) }
    val audition = rememberClipAudition(clip)
    LaunchedEffect(audition?.playing) { if (audition?.playing == true) form.heardPlayback() }
    val playing = audition?.playing == true || audition?.preparing == true
    val available = remember(people) { people.filter { !it.deleted && it.mergedInto == null } }
    val person = form.chosen
    val creating = form.page == HistorySampleForm.Page.CREATE
    val registrations = if (reviewRequired) remember(context, clip.generation) {
        VoiceIdentity.recentRegistrations(context, clip.generation)
    }.collectAsState(initial = emptyMap()).value else emptyMap()
    fun submit() {
        val owner = form.beginSubmission(available) ?: return
        val active = live?.takeIf { it.current(context) }
        DetailVoiceAudition.stop(clip.auditionId)
        scope.launch {
            val notice = try {
                withContext(Dispatchers.IO) {
                    val receipt = VoiceSuggestions.registerDetailClip(context, clip, owner, grantIfNeeded = true, live = active)
                    runCatching { PersonUsage.record(context, clip.generation, setOf(owner.person.id)) }
                    receipt
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                form.failed(e)
                return@launch
            }
            onSaved(notice)
        }
    }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !form.busy })
    ModalBottomSheet(onDismissRequest = { if (!form.busy) onDismiss() }, sheetState = sheet) {
        BackHandler(enabled = form.busy || form.page != HistorySampleForm.Page.CONFIRM) { form.back() }
        if (form.page == HistorySampleForm.Page.PICK) {
            BoxWithConstraints(Modifier.fillMaxWidth().imePadding()) {
                Box(Modifier.heightIn(max = maxHeight * .88f)) {
                    PersonGridContent(available, setOfNotNull(person?.id), onDismiss = form::back,
                        onConfirm = { ids -> form.choose(available.singleOrNull { it.id in ids }) },
                        query = form.query, onQuery = { form.query = it }, onCreate = form::create)
                }
            }
        } else {
            Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (creating) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(enabled = !form.busy, onClick = form::back) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回选人")
                        }
                        Text("新建人物", style = MaterialTheme.typography.titleLarge)
                    }
                    OutlinedTextField(form.name, form::edit, label = { Text("填写姓名") }, singleLine = true,
                        enabled = !form.busy, modifier = Modifier.fillMaxWidth())
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("登记声纹样本", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        IconButton(enabled = !form.busy, onClick = onDismiss) { Icon(Icons.Outlined.Close, "关闭") }
                    }
                }
                if (!creating || reviewRequired) {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(historySampleTime(clip.window, timelineOffset), Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyMedium)
                            TextButton(enabled = !form.busy, onClick = {
                                form.error = ""
                                if (playing) DetailVoiceAudition.stop(clip.auditionId)
                                else DetailVoiceAudition.play(context, clip)
                            }) {
                                Icon(if (playing) Icons.Outlined.StopCircle else Icons.Outlined.PlayCircleOutline, null)
                                Spacer(Modifier.width(4.dp))
                                Text(if (playing) "停止" else "试听")
                            }
                        }
                    }
                }
                if (!creating) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = !form.busy, role = Role.Button) {
                        DetailVoiceAudition.stop(clip.auditionId)
                        form.pick()
                    }, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("人物")
                        val current = person?.takeIf { it in available }
                        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically) {
                            if (current != null) PersonAvatarBadge(current, size = 32.dp)
                            Text(current?.let { personChoiceLabel(it, available) } ?: "选择或新建人物",
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Icon(Icons.Outlined.ChevronRight, null)
                    }
                    registrations[person?.id]?.let { time ->
                        Text("最近登记 " + java.text.DateFormat.getDateTimeInstance(
                            java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date(time)),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    HorizontalDivider()
                }
                val consent = when {
                    creating -> "请先取得本人同意，确定后新建人物并将片段上传豆包登记声纹。"
                    person?.revokedAt != null -> "请重新取得本人同意，确定后将片段上传豆包登记声纹，旧样本保持停用。"
                    else -> "请先取得本人同意，确定后将片段上传豆包登记声纹。"
                }
                Text(consent, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (live != null) Text("授权和名额允许时，确定后自动加入本场识别人员。声纹仅供后续识别，不改动已转写的发言人。",
                    style = MaterialTheme.typography.bodySmall)
                if (reviewRequired) {
                    val label = if (creating) form.name.trim() else person?.takeIf { it in available }
                        ?.let { personChoiceLabel(it, available) }.orEmpty()
                    if (label.isNotBlank()) CheckOption(
                        "已试听，确认仅有${label}发言，并已获声纹使用同意",
                        checked = form.confirmed, enabled = !form.busy && form.heard, onCheckedChange = form::confirm,
                    )
                }
                val issue = when {
                    form.error.isNotBlank() -> form.error
                    !creating && !form.busy && person != null && person !in available -> "人物资料已变化，请重新选择"
                    else -> audition?.error.orEmpty()
                }
                if (issue.isNotBlank()) Text(issue, color = MaterialTheme.colorScheme.error)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(enabled = !form.busy, modifier = Modifier.weight(1f),
                        onClick = { if (creating) form.back() else onDismiss() }) { Text(if (creating) "返回" else "取消") }
                    Button(enabled = form.canSubmit(available), modifier = Modifier.weight(1.5f), onClick = ::submit) {
                        Text(if (form.busy) "正在提交" else if (creating) "新建并登记" else "确定")
                    }
                }
            }
        }
    }
}

