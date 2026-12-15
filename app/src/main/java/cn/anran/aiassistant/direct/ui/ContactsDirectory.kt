package cn.anran.aiassistant.direct.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.LocalStore
import kotlinx.coroutines.flow.map
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.SessionParticipants


internal fun avatarInitial(name: String): String {
    val value = name.trimStart()
    return if (value.isEmpty()) "?" else value.substring(0, value.offsetByCodePoints(0, 1))
}

internal fun directorySearchLetters(term: String): String? =
    term.takeIf { it.length >= 2 && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' } }
        ?.uppercase(java.util.Locale.ROOT)

internal fun directoryAbbreviation(name: String, bucket: (String) -> String): String = buildString {
    var i = 0
    while (i < name.length) {
        val end = name.offsetByCodePoints(i, 1)
        val label = bucket(name.substring(i, end))
        if (label.length == 1 && label[0] in 'A'..'Z') append(label)
        i = end
    }
}

@Composable
internal fun RowScope.DirectorySearch(query:String,onQuery:(String)->Unit,onFocus:(Boolean)->Unit={}){
        val focus=LocalFocusManager.current
        val colors = MaterialTheme.colorScheme
        BasicTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            modifier = Modifier.weight(1f).onFocusChanged { onFocus(it.isFocused) }
                .semantics { contentDescription = "搜索人物，支持姓名、首字母、别名、电话、公司或职务" },
            decorationBox = { editor ->
                Row(Modifier.fillMaxWidth().background(colors.surfaceVariant, androidx.compose.foundation.shape.RoundedCornerShape(15.dp))
                    .heightIn(min = 48.dp).padding(start = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(JournalIcons["Search"], null, Modifier.size(19.dp), tint = colors.onSurfaceVariant)
                    Box(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 8.dp)) {
                        if (query.isEmpty()) Text("姓名、简拼、公司或电话", color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.clearAndSetSemantics {})
                        editor()
                    }
                    if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) {
                        Icon(JournalIcons["X"], "清空搜索")
                    }
                }
            }
        )
}

@Composable
private fun DirectoryToolbar(
    query: String, busy: Boolean, onQuery: (String) -> Unit, onNew: () -> Unit,
    onImport: () -> Unit, onReview: () -> Unit, onTools: () -> Unit,
) {
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    val editing = focused || query.isNotEmpty()
    HistoryHeaderAction(onNew.takeUnless { busy || editing })
    fun dismiss() { focus.clearFocus(); onQuery("") }
    BackHandler(enabled = editing, onBack = ::dismiss)
    Row(Modifier.fillMaxWidth().padding(start = 21.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        DirectorySearch(query,onQuery){ focused=it }
        if (editing) TextButton(onClick = ::dismiss) { Text("取消") }
        else {
            Box {
                IconButton(enabled = !busy, onClick = { more = true }) { Icon(JournalIcons["Ellipsis"], "更多操作") }
                DropdownMenu(expanded = more, onDismissRequest = { more = false }) {
                    DropdownMenuItem(text = { Text("从通讯录导入") }, onClick = { more = false; onImport() })
                    DropdownMenuItem(text = { Text("资料候选审核") }, onClick = { more = false; onReview() })
                    DropdownMenuItem(text = { Text("合并记录") }, onClick = { more = false; onTools() })
                }
            }
        }
    }
}

@Composable
private fun DirectoryRow(
    person: Person?, title: String, subtitle: String, enabled: Boolean,
    loadAvatar: Boolean = true, checked:Boolean?=null, multi:Boolean=false, onClick: () -> Unit,
) {
    val tap=if(checked==null)Modifier.clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        else Modifier.toggleable(checked,enabled=enabled,role=if(multi)Role.Checkbox else Role.RadioButton){onClick()}
    Row(Modifier.fillMaxWidth().then(tap)
        .heightIn(min = if(checked==null)68.dp else 56.dp).padding(start = if(checked==null)21.dp else 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (person != null) PersonAvatarBadge(person, loadAvatar, if(checked==null)42.dp else 38.dp)
        else Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
            Icon(JournalIcons["UserRound"], null, Modifier.size(44.dp).padding(9.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if(checked==null) Icon(JournalIcons["ChevronRight"],null,Modifier.size(15.dp),tint=MaterialTheme.colorScheme.outline)
        else if(multi)Checkbox(checked=checked==true,onCheckedChange=null)
        else if(checked==true)Icon(JournalIcons["Check"],"已选择",tint=MaterialTheme.colorScheme.primary)
    }
    HorizontalDivider(Modifier.padding(start = 21.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
private fun FrequentContacts(people: List<Person>, codes: Map<String, String>, enabled: Boolean,
                             avatars:Set<String>, selected:Set<String>?,open: (String) -> Unit) {
    Text("常用", Modifier.padding(start = 21.dp, top = 12.dp).semantics { heading() },
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
    LazyRow(contentPadding = PaddingValues(horizontal = 6.dp)) {
        items(people, key = { it.id }) { person ->
            Column(Modifier.width(68.dp).clickable(enabled = enabled, role = Role.Button) { open(person.id) }
                .padding(horizontal = 2.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Box{
                    PersonAvatarBadge(person,person.id in avatars)
                    if(selected?.contains(person.id)==true) Icon(JournalIcons["CircleCheck"],"已选择",
                        Modifier.align(Alignment.BottomEnd).size(18.dp).background(MaterialTheme.colorScheme.surface,CircleShape),
                        tint=MaterialTheme.colorScheme.primary)
                }
                Text(person.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                codes[person.id]?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

// Room can emit the new row before the binding preference has been committed.
@Composable
internal fun rememberSelfContact(): String? {
    val context = LocalContext.current
    var personId by remember(context) { mutableStateOf(SessionParticipants.self(context)) }
    DisposableEffect(context) {
        val settings = context.getSharedPreferences("settings", 0)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (SessionParticipants.affectsSelf(key)) {
                personId = SessionParticipants.self(context)
            }
        }
        settings.registerOnSharedPreferenceChangeListener(listener)
        personId = SessionParticipants.self(context)
        onDispose { settings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return personId
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PeopleDirectory(
    people: List<Person>?, state: LazyListState, modifier: Modifier, query: String,
    busy: Boolean, message: String, onQuery: (String) -> Unit, onNew: () -> Unit,
    onNewSelf: () -> Unit, onImport: () -> Unit, onReview: () -> Unit, onTools: () -> Unit, onPerson: (String) -> Unit,
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val bound = rememberSelfContact()
    val me = people?.firstOrNull { it.id == bound }
    val data = rememberDirectory(people.orEmpty(), query, me?.id)
    val codes = data.codes
    var bindSelf by remember { mutableStateOf(false) }
    if (bindSelf) PersonGridDialog(people.orEmpty(), emptySet(), onDismiss = { bindSelf = false }, onConfirm = { ids ->
        bindSelf = false
        SessionParticipants.bind(context, ids.single())
        DirectSpeech.get(context).participantsChanged(CaptureStatus.state.value.logicalId)
    }, title = "设为我", hint = "我的可用声纹将固定加入识别人员。")
    fun open(id: String) { focus.clearFocus(); onPerson(id) }
    val searching = query.isNotBlank()
    val results = rememberLazyListState()
    val scroll = if (searching) results else state
    var lastQuery by rememberSaveable { mutableStateOf(query) }
    LaunchedEffect(query) {
        if (searching && query != lastQuery) results.scrollToItem(0)
        lastQuery = query
    }
    Column(modifier) {
        DirectoryToolbar(query, busy, onQuery, onNew, onImport, onReview, onTools)
        Box(Modifier.padding(horizontal = 16.dp)) { EnrollmentBanner() }
        if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodyMedium, maxLines = 3,
            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 16.dp).semantics { liveRegion = LiveRegionMode.Polite })
        if (people == null || !data.loaded) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return@Column
        }
        DirectoryList(data,scroll,searching,busy,onQuery,onNew,::open, intro={avatars->
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            BirthdayNotices(people, onPerson = ::open)
                        }
                        val selfName = me?.let { listOfNotNull(it.name, codes[it.id]).joinToString(" · ") }
                        DirectoryRow(me, "我", selfName ?: if (people.isEmpty()) "新建我的名片" else "选择我的名片", !busy, me?.id in avatars) {
                            focus.clearFocus()
                            if (me != null) open(me.id) else if (people.isEmpty()) onNewSelf() else bindSelf = true
                        }
        })
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ColumnScope.DirectoryList(
    data:DirectoryData,scroll:LazyListState,searching:Boolean,busy:Boolean,onQuery:(String)->Unit,
    onNew:(()->Unit)?,open:(String)->Unit,selected:Set<String>?=null,multiple:Boolean=false,
    intro:(@Composable (Set<String>)->Unit)?=null,emptyAction:(@Composable ()->Unit)?=null,
) {
    val app=LocalContext.current.applicationContext
    val focus=LocalFocusManager.current
    val codes=data.codes
    val avatars by remember(app){LocalStore.get(app).personAvatars().ids().map{it.toSet()}}
        .collectAsStateWithLifecycle(emptySet())
    val groups = remember(data.rows, data.initials) { data.rows.groupBy { data.initials.getValue(it.id) } }
    val offsets = remember(groups, searching) { directoryOffsets(groups.mapValues { it.value.size }, !searching) }
    val visibleKeys = remember(scroll) {
        derivedStateOf(structuralEqualityPolicy()) { scroll.layoutInfo.visibleItemsInfo.mapTo(HashSet()) { it.key } }
    }
    Row(Modifier.weight(1f).fillMaxWidth()) {
        // Keep one leading item so changes to frequent contacts never shift group offsets.
        LazyColumn(Modifier.weight(1f).fillMaxHeight(), state = scroll, contentPadding = PaddingValues(bottom = 16.dp)) {
            if (!searching) item(key = "directory-intro") {
                // A zero-height intro is skipped by LazyColumn before correction counts arrive.
                // Keep its key visible so async contacts expand at the top without jumping a scrolled list.
                Column(Modifier.fillMaxWidth().heightIn(min = 1.dp)) {
                    intro?.invoke(avatars)
                    if(data.frequent.isNotEmpty())FrequentContacts(data.frequent,codes,!busy,avatars,selected,open)
                }
            }
            if (groups.isEmpty()) item(key = "empty") {
                if(emptyAction!=null)emptyAction() else
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (searching) "没有符合搜索条件的人物" else "还没有其他人物",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (searching) TextButton(onClick = { focus.clearFocus(); onQuery("") }) { Text("清空搜索") }
                    else if(onNew!=null) TextButton(enabled = !busy, onClick = onNew) { Text("新建人物") }
                }
            }
            groups.forEach { (letter, entries) ->
                stickyHeader(key = "letter/" + letter) {
                    Text(letter, Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                        .padding(start = 21.dp, top = 6.dp, bottom = 4.dp).semantics { heading() },
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
                items(entries, key = { "person/" + it.id }, contentType = { "person" }) { person ->
                    val visible by remember(visibleKeys, person.id) { derivedStateOf { "person/" + person.id in visibleKeys.value } }
                    val label = listOfNotNull(codes[person.id], personDetailRole(person).ifBlank { null }).joinToString(" · ")
                    DirectoryRow(person, person.name, label, !busy, visible && person.id in avatars,
                        selected?.contains(person.id),multiple) { open(person.id) }
                }
            }
        }
        if (groups.size > 1) DirectoryIndex(offsets, scroll)
    }
}
