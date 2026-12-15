package cn.anran.aiassistant.direct.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.anran.aiassistant.direct.data.HistoryGroup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.PersonTalkSource
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.PersonCommitments
import cn.anran.aiassistant.direct.domain.PersonRelationPolicy
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.identity.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date

internal enum class PersonDetailSection(val label: String) {
    DETAILS("基础资料"), RELATIONS("人物关系"), SOURCES("来源原话"),
    FACTS("事实与审核"), VOICE("声纹管理"), BACKGROUND("背景发送"),
    MANAGEMENT("档案管理"),
}

internal fun personDetailRole(person: Person): String =
    listOf(person.position.ifBlank { person.profession }, person.company)
        .map(String::trim).filter(String::isNotEmpty).distinct().joinToString(" · ")

@Composable
private fun PersonDetailHeader(person: Person, status: String, code: String) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        PersonAvatarBadge(person, size = 68.dp)
        Text(person.name, Modifier.padding(top = 6.dp).semantics { heading() },
            style = MaterialTheme.typography.headlineSmall, fontSize = 23.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center)
        val role = listOf(code, personDetailRole(person)).filter(String::isNotEmpty).joinToString(" · ")
        if (role.isNotEmpty()) Text(role, style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
        Row(Modifier.padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(JournalIcons["AudioLines"], null, Modifier.size(16.dp), tint = colors.primary)
            Text("声纹 · $status", style = MaterialTheme.typography.bodySmall, color = colors.primary,
                textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun DetailShortcut(
    label: String, icon: ImageVector, modifier: Modifier = Modifier, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.clip(MaterialTheme.shapes.medium)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Surface(shape = CircleShape, modifier = Modifier.size(44.dp),
            color = when {
                !enabled -> colors.onSurface.copy(alpha = 0.12f)
                primary -> colors.primary
                else -> colors.secondaryContainer
            },
            contentColor = when {
                !enabled -> colors.onSurface.copy(alpha = 0.38f)
                primary -> colors.onPrimary
                else -> colors.onSecondaryContainer
            }) {
            Box(contentAlignment = Alignment.Center) { Icon(icon.journal(), null, Modifier.size(22.dp)) }
        }
        Text(label, style = MaterialTheme.typography.labelLarge, fontSize = 13.sp,
            color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f),
            textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PersonDetailActions(
    busy: Boolean, onStartWith: () -> Unit, onEdit: () -> Unit,
    onOpen: (PersonDetailSection) -> Unit, onReview: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        // Scale one glyph first. Large text scales nonlinearly on Android 14 and above.
        val buttonWidth = with(LocalDensity.current) { 13.sp.toDp() * 4 + 6.dp }
        val columns = if (maxWidth >= buttonWidth * 4) 4 else 2
        FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = columns) {
            DetailShortcut("开始对话", JournalIcons["Mic"], Modifier.weight(1f),
                primary = true, enabled = !busy, onClick = onStartWith)
            DetailShortcut("声纹", JournalIcons["AudioLines"], Modifier.weight(1f)) { onOpen(PersonDetailSection.VOICE) }
            DetailShortcut("编辑", JournalIcons["Pencil"], Modifier.weight(1f), enabled = !busy, onClick = onEdit)
            Box(Modifier.weight(1f)) {
                var more by remember { mutableStateOf(false) }
                DetailShortcut("更多", JournalIcons["Ellipsis"], Modifier.fillMaxWidth()) { more = true }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    PersonDetailSection.entries.filterNot { it == PersonDetailSection.VOICE }.forEach { section ->
                        DropdownMenuItem(text = { Text(section.label) }, onClick = { more = false; onOpen(section) })
                    }
                    DropdownMenuItem(text = { Text("资料候选审核") }, onClick = { more = false; onReview() })
                }
            }
        }
    }
}
@Composable
internal fun PersonDetailHeading(title: String, action: (@Composable () -> Unit)? = null) {
    HorizontalDivider(Modifier.padding(top = 14.dp), color = MaterialTheme.colorScheme.outlineVariant)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        action?.invoke()
    }
}

@Composable
private fun PersonBasics(
    relations: List<String>, notes: String, facts: List<String>, busy: Boolean,
    onEdit: () -> Unit, onOpen: (PersonDetailSection) -> Unit,
) {
    PersonDetailHeading("基础资料") {
        var manage by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { manage = true }) { Text("管理") }
            DropdownMenu(expanded = manage, onDismissRequest = { manage = false }) {
                DropdownMenuItem(text = { Text("资料、头像与生日") }, onClick = { manage = false; onOpen(PersonDetailSection.DETAILS) })
                DropdownMenuItem(text = { Text("人物关系") }, onClick = { manage = false; onOpen(PersonDetailSection.RELATIONS) })
                DropdownMenuItem(text = { Text("编辑备注") }, enabled = !busy, onClick = { manage = false; onEdit() })
                DropdownMenuItem(text = { Text("已确认事实与原话") }, onClick = { manage = false; onOpen(PersonDetailSection.FACTS) })
            }
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (relations.isNotEmpty()) PersonField("关系", relations.joinToString("\n"))
        if (notes.isNotBlank()) PersonField("备注", notes)
        if (facts.isNotEmpty()) PersonField("已确认事实", facts.joinToString("\n"))
        if (relations.isEmpty() && notes.isBlank() && facts.isEmpty()) {
            Text("可在「管理」中添加关系和备注。", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun PersonField(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, Modifier.weight(0.24f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, Modifier.weight(0.76f), style = MaterialTheme.typography.bodyMedium,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

private val detailDate = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm")
private val detailClock = DateTimeFormatter.ofPattern("HH:mm")

internal fun personMeetingCaption(group: HistoryGroup, zone: ZoneId): String = buildString {
    val start = Instant.ofEpochMilli(group.startedAt).atZone(zone)
    append(detailDate.format(start))
    group.endedAt?.takeIf { it >= group.startedAt }?.let {
        val end = Instant.ofEpochMilli(it).atZone(zone)
        append("–")
        append(if (start.toLocalDate() == end.toLocalDate()) detailClock.format(end) else detailDate.format(end))
    }
    val place = SessionInfo.place(group.info).trim()
    if (place.isNotEmpty()) append(" · $place")
}

@Composable
private fun PersonSourceRow(title: String, summary: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (summary.isNotBlank() && summary != title) Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(JournalIcons["ChevronRight"], null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun PersonDetailOverview(
    person: Person, people: List<Person>, generation: Long, busy: Boolean,
    onEdit: () -> Unit, onOpen: (PersonDetailSection) -> Unit, onStartWith: () -> Unit,
    onHistoryFor: () -> Unit, onReview: () -> Unit, onSource: (String,String) -> Unit,
    onCommitmentSource: (Utterance) -> Unit, onLoaded: () -> Unit, onProject: (String) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { LocalStore.get(context) }
    val scope = rememberCoroutineScope()
    val voiceRevision = rememberVoiceSettingsRevision()
    val facts by remember(person.id){store.profiles().facts(person.id,100)}.collectAsState(initial=null)
    val relations by remember(person.id){store.personRelations().observe()}.collectAsState(initial=null)
    val history = remember(person.id,generation,voiceRevision) {
        personHistoryResults(context,store,person.id,generation,3) { count ->
            store.business().history("%%",0,Long.MAX_VALUE,"",person.id,generation,false,count,pin=false)
        }
    }
    val recent by key(history){history.collectAsState(initial=null)}
    val voice = remember(person,people,generation,voiceRevision) {
        val ids=cn.anran.aiassistant.direct.domain.PersonRepository.members(person.id,people)
        combine(store.voices().samples(), CloudTestSeed.status, SeedVoiceClips.revision) { samples, _, _ ->
            val prefs=context.getSharedPreferences("settings",0)
            val included=PersonMatchPreferences.read(prefs).includesMember(person.id,cn.anran.aiassistant.direct.domain.PersonRepository.parents(people))
            val ready=runCatching{ VoiceIdentity.roster(context,reportStatus=false,participants=setOf(person.id)).isNotEmpty() }.getOrDefault(false)
            val owners=people.associateBy{it.id}
            val entries=(samples+CloudTestSeed.ready(store,generation)).filter{sample->
                val owner=owners[sample.personId]
                sample.personId in ids&&sample.generation==generation&&owner!=null&&!owner.deleted&&owner.revokedAt==null&&
                    sample.consentVersion==owner.consentVersion&&sample.consentAt==owner.consentAt
            }
            val status = personVoiceStatus(person,included,ready,entries)
            // A restored clip is still accessible when cloud consent was reset on restore.
            val hasBackup = (person.consentAt == null || person.revokedAt != null) && runCatching {
                cn.anran.aiassistant.direct.maintenance.OperationGate.shared {
                    SeedVoiceClips.list(context, store, generation, ids).any { it.state == "RESTORED_CLIP" }
                }
            }.getOrDefault(false)
            when {
                !hasBackup -> status
                status == "未添加" -> "仅备份样本可试听"
                else -> "$status · 备份样本可试听"
            }
        }.catch{emit("读取失败")}.flowOn(Dispatchers.IO)
    }
    val status by key(voice){voice.collectAsState(initial="读取中")}
    LaunchedEffect(facts!=null,relations!=null,recent!=null){if(facts!=null&&relations!=null&&recent!=null)onLoaded()}
    PersonDetailHeader(person, status, remember(person, people) { personShortCode(person, people) })
    PersonDetailActions(busy, onStartWith, onEdit, onOpen, onReview)
    PersonPortraitPanel(person, generation)

    val links = remember(people, person.id, relations) {
        PersonRelationPolicy.display(person.id, people, relations.orEmpty()).take(3).map {
            "${personChoiceLabel(it.other, people)} · ${it.otherToSelf}"
        }
    }
    val confirmed = remember(facts, generation) {
        facts.orEmpty().filter { it.evidenceState == "VALID" && it.generation == generation }
            .take(3).map { it.value }
    }
    PersonBasics(links, person.notes, confirmed, busy, onEdit, onOpen)
    ProjectLinks(person.id, generation, person = true, onProject = onProject)
    MemoryPerson(person.id)
    PersonDetailHeading("最近会话") {
        TextButton(onClick = onHistoryFor) { Text("全部") }
    }
    if (recent == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else if (recent.isNullOrEmpty()) {
        Text("还没有关联会话。确认对话中的发言人后，可在这里回看。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val zone = ZoneId.systemDefault()
    recent.orEmpty().forEach { group ->
        val title = group.title.ifBlank { group.sessionInfo()?.optString("name").orEmpty().ifBlank { "未命名对话" } }
        PersonSourceRow(title, personMeetingCaption(group, zone)) {
            scope.launch {
                val row = withContext(Dispatchers.IO) {
                    val speakers = conversationSpeakerDecisions(context, store, group.logicalId, generation, false)
                    store.business().transcriptNow(group.logicalId).firstOrNull { speakers[it.id].canDisplayTalkSource(person.id) }
                }
                if (row != null) onSource(row.recordingId, row.id) else onHistoryFor()
            }
        }
    }
    PersonCommitmentSections(person, generation, onCommitmentSource)
}

@Composable
private fun PersonCommitmentSections(person: Person, generation: Long, onSource: (Utterance) -> Unit) {
    val context = LocalContext.current
    val voiceRevision = rememberVoiceSettingsRevision()
    val flow = remember(person.id, generation, voiceRevision) { PersonCommitments.observe(context, person, generation) }
    val items by key(flow) { flow.collectAsState(initial = emptyList()) }
    val latest = items.firstOrNull() ?: return
    PersonDetailHeading("上次约定") {
        if (latest.pending) Text("仍未完成", style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    PersonSourceRow(latest.task.title, latest.task.quote) { onSource(latest.original) }
    val changes = items.flatMap { item -> item.changes.map { item.task.title to it } }
    CommitmentList("后续变更", changes, onSource)
    CommitmentList("其他未完成约定", items.drop(1).filter { it.pending }.map { it.task.title to it.original }, onSource)
}

@Composable
private fun CommitmentList(title: String, entries: List<Pair<String, Utterance>>, onSource: (Utterance) -> Unit) {
    if (entries.isEmpty()) return
    var expanded by remember(title, entries.first().second.id) { mutableStateOf(false) }
    PersonDetailHeading(title)
    (if (expanded) entries else entries.take(3)).forEach { (caption, source) ->
        PersonSourceRow(caption, source.displayText) { onSource(source) }
    }
    if (entries.size > 3) TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起" else "查看全部 ${entries.size} 条")
    }
}

internal fun talkSourceIdentityLabel(row: PersonTalkSource): String = when (row.identitySource) {
    "HUMAN" -> "人工确认归属"
    "CLOUD_FILE" -> "文件回填候选"
    else -> "云端实时候选"
}

private fun talkSourceCaption(row: PersonTalkSource): String {
    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(row.startedAt))
    val start = DateUtils.formatElapsedTime(row.startSample / 16000)
    return "${row.title.ifBlank { date }} · 片段 $start"
}
