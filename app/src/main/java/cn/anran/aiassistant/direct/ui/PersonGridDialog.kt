package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.identity.*

@Composable internal fun PersonGridDialog(
    people: List<Person>, selected: Set<String>, onDismiss: () -> Unit, onConfirm: (Set<String>) -> Unit,
    multiple: Boolean = false, title: String = "选择人物", hint: String = "", allowEmpty: Boolean = false, fixedSelf:Boolean=false,
) {
    var query by remember { mutableStateOf("") }
    Dialog(onDismissRequest=onDismiss,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(12.dp)
            .widthIn(max=560.dp).fillMaxWidth().fillMaxHeight(.94f),shape=MaterialTheme.shapes.extraLarge) {
            PersonGridContent(people, selected, onDismiss, onConfirm, query, { query = it }, multiple, title, hint, allowEmpty, fixedSelf=fixedSelf)
        }
    }
}

@Composable internal fun PersonGridContent(
    people: List<Person>, selected: Set<String>, onDismiss: () -> Unit, onConfirm: (Set<String>) -> Unit,
    query: String, onQuery: (String) -> Unit, multiple: Boolean = false, title: String = "搜索人物",
    hint: String = "", allowEmpty: Boolean = false, onCreate: ((String) -> Unit)? = null, fixedSelf:Boolean=false,
) {
    val context = LocalContext.current
    val generation = remember { context.getSharedPreferences("settings",0).getLong("generation",0) }
    var draft by remember { mutableStateOf(selected to selected) }
    val displayed = if (multiple) SessionParticipants.mergeSelection(selected,draft.first,draft.second) else selected
    fun edit(ids:Set<String>) { draft = selected to ids }
    val data = rememberDirectory(people,query)
    val active = remember(people) { people.asSequence().filter { !it.deleted && it.mergedInto == null }.associateBy { it.id } }
    val valid = remember(displayed,active) { displayed.intersect(active.keys) }
    val focus=LocalFocusManager.current
    val searching=query.isNotBlank()
    val main=remember { LazyListState() }
    val results=rememberLazyListState()
    LaunchedEffect(query){ if(searching)results.scrollToItem(0) }
    fun confirm(ids: Set<String>) {
        if (context.getSharedPreferences("settings",0).getLong("generation",0)!=generation) { onDismiss(); return }
        // The embedded registration picker only previews a choice until the sample is saved.
        if (onCreate == null) PersonUsage.record(context,generation,if(multiple) ids-selected else ids)
        onConfirm(ids)
    }
    fun choose(id:String){
        if(id !in active)return
        focus.clearFocus()
        if(!multiple)confirm(setOf(id))
        else edit(if(id in valid)valid-id else valid+id)
    }
    Column(Modifier.fillMaxSize().padding(vertical=6.dp)){
        Row(Modifier.fillMaxWidth().padding(end=8.dp),verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=onDismiss){Icon(Icons.AutoMirrored.Outlined.ArrowBack,"返回")}
            Text(if(onCreate==null)title else "选择人物",Modifier.weight(1f),
                style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(onCreate!=null)TextButton(onClick={onCreate(query.trim())}){
                Icon(Icons.Outlined.Add,null); Text("新建")
            }else if(!multiple && allowEmpty)TextButton(onClick={confirm(emptySet())}){Text("不限人物")}
        }
        Row(Modifier.fillMaxWidth().padding(horizontal=12.dp)){DirectorySearch(query,onQuery)}
        if(hint.isNotBlank())Text(hint,Modifier.padding(horizontal=16.dp,vertical=4.dp),style=MaterialTheme.typography.bodySmall)
        if(multiple && (fixedSelf || valid.isNotEmpty())){
            LazyRow(contentPadding=PaddingValues(horizontal=12.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                if(fixedSelf)item(key="fixed"){SuggestionChip(onClick={},enabled=false,label={Text("我 · 固定")})}
                items(valid.toList(),key={"selected/"+it}){id->
                    val name=active.getValue(id).name
                    InputChip(selected=true,onClick={edit(valid-id)},label={
                        Text(listOfNotNull(name,data.codes[id]).joinToString(" · "),maxLines=1)
                    },trailingIcon={Icon(JournalIcons["X"],"移除"+name,Modifier.size(16.dp))})
                }
            }
        }
        if(data.loaded){
            DirectoryList(data,if(searching)results else main,searching,false,onQuery,null,::choose,
                selected=valid,multiple=multiple,emptyAction={
                    Column(Modifier.fillMaxWidth().padding(16.dp),horizontalAlignment=Alignment.CenterHorizontally){
                        Text(if(searching)"没有匹配的人物" else "暂无可选人物")
                        if(onCreate!=null && query.trim().length in 1..40)
                            TextButton(onClick={onCreate(query.trim())}){Text("使用该姓名新建")}
                    }
                })
        }else Box(Modifier.weight(1f).fillMaxWidth()){LinearProgressIndicator(Modifier.fillMaxWidth())}
        if(multiple){
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically){
                Text("已选 "+(valid.size+if(fixedSelf)1 else 0)+" 人",Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                if(allowEmpty) TextButton(onClick={edit(emptySet())},enabled=valid.isNotEmpty()){Text("清空")}
                Button(onClick={confirm(valid)},enabled=data.loaded && (valid.isNotEmpty()||allowEmpty)){Text("确定")}
            }
        }
    }
}

@Composable internal fun PersonChoiceButton(
    people:List<Person>, selected:Person?, enabled:Boolean, label:String="选择人物", onSelect:(Person)->Unit,
) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick={open=true},enabled=enabled) {
        Text(selected?.let { personChoiceLabel(it,people)+" · 更换" } ?: label)
    }
    if(open) PersonGridDialog(people,setOfNotNull(selected?.id),onDismiss={open=false},onConfirm={ ids ->
        open=false
        people.firstOrNull { it.id in ids }?.let(onSelect)
    },title=label)
}
