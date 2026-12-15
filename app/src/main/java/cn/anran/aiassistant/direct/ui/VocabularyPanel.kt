package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.strategy.*

@Composable internal fun ActiveProjectField(logical:String?,generation:Long,compact:Boolean=false,inSheet:Boolean=false) = key(logical,generation) {
    if(logical==null){
        val selection by VocabularySources.pending.collectAsState()
        ProjectField(if(selection.first==generation)selection.second else emptySet(),compact,inSheet){
            VocabularySources.selectNext(generation,it)
        }
    }else{
        val repo=rememberProjectRepository(generation)
        val writes=rememberProjectWrites(logical)
        val links by projectData(repo,logical){forConversation(logical)}
        val before=links?.getOrNull()?.filter{it.included}?.map{it.projectId}?.toSet()
        if(before!=null)ProjectField(before,compact,inSheet){ after->
            val changes=changedChecks(before,after)
            if(changes.isNotEmpty())writes.save({repo.associate(logical,changes)}){}
        }
        if(writes.error||links?.isFailure==true)Text("请重新打开录制设置核对项目",color=MaterialTheme.colorScheme.error)
    }
}


@Composable internal fun VocabularyPanel(generation:Long,route:String) {
    when(route){
        "filterWordsM"->VocabularyPermissions(generation)
        "emphasisM"->AnalysisPreferences(generation)
        else->PersonalWords(generation,route=="vocabM")
    }
}

@Composable private fun VocabularyGrant(
    id:String,title:String,summary:String,writes:ProjectWrites,generation:Long,icon:ImageVector?=null,available:Boolean=true,
){
    val c=LocalContext.current.applicationContext
    conversationPreferences("vocab:")
    val change:(Boolean)->Unit={on->writes.save({VocabularySources.configure(c,generation,id,on)}){}}
    val checked=VocabularySources.enabled(c,id)
    if(icon!=null)SettingsToggle(title,summary,checked,icon,!writes.busy&&available,change)
    else SettingsToggle(title,summary,checked,!writes.busy&&available,change)
}

@Composable internal fun IndustryGrant(generation:Long){
    val c=LocalContext.current.applicationContext
    val writes=rememberProjectWrites(generation)
    conversationPreferences("vocab:")
    VocabularyGrant("industry","使用行业参考词",if(VocabularySources.enabled(c,"enabled"))"" else "开启识别辅助后生效",
        writes,generation,JournalIcons["BriefcaseBusiness"])
    if(writes.error)SettingNote("行业设置未保存，请重试。")
}

@Composable private fun VocabularyPermissions(generation:Long){
    val nav=LocalSettingsNav.current
    val c=LocalContext.current.applicationContext
    conversationPreferences("vocab:")
    val on=VocabularySources.enabled(c,"enabled")
    val writes=rememberProjectWrites(generation)
    VocabularyGrant("enabled","辅助语音识别","向豆包提供常用词和下方选中的相关词语。",writes,generation,JournalIcons["AudioLines"])
    SettingGroup("允许作为识别提示"){
        VocabularyGrant("people","已选人物与公司","姓名、明确的别名和公司名称。",writes,generation)
        VocabularyGrant("project","本场关联的项目","项目名、代号和项目词。",writes,generation)
        VocabularyGrant("library","已同意使用的资料库","与本场人物或项目有关的名称、品牌和型号。",writes,generation)
        VocabularyGrant("industry","行业参考词","仅使用所选行业中已启用的词语。",writes,generation)
    }
    SettingNote(if(on)"只发送相关的少量词语，不发送完整资料或个人备注。名单不会因此改变。"
        else "识别辅助已关闭。可以先选择来源，开启后才会发送。")
    SettingRow("离线资料库",icon=settingsIcon("libsM")){nav.open("libsM")}
    SettingRow("行业参考词",icon=settingsIcon("industryM")){nav.open("industryM")}
    PreviewVocabulary()
    if(writes.busy)LinearProgressIndicator(Modifier.fillMaxWidth())
    if(writes.error)SettingNote("来源设置未保存，请重试。")
}

@Composable private fun PreviewVocabulary(){
    var preview by remember{mutableStateOf(false)}
    SettingRow("预览候选词与来源",icon=JournalIcons["ScanText"]){preview=true}
    if(preview){
        val revision by StrategyRepository.get(LocalContext.current).revisions.collectAsStateWithLifecycle()
        RecognitionPreview(revision){preview=false}
    }
}

/** Disabled focus entries stay in the profile and out of the arrays consumed by live and meeting analysis. */
internal fun changeProfileFocus(profile:JSONObject,topic:String,enabled:Boolean):JSONObject{
    val active=StrategyRepository.strings(profile.getJSONArray("focus"))
    val paused=StrategyRepository.strings(profile.optJSONArray("pausedFocus"))
    require(topic in active || topic in paused)
    val after=if(enabled)(active+topic).distinct() else active.filterNot{it==topic}
    val hidden=if(enabled)paused.filterNot{it==topic} else (paused+topic).distinct()
    require(after.size<=30&&hidden.size<=30)
    return JSONObject(profile.toString()).put("focus",JSONArray(after)).put("pausedFocus",JSONArray(hidden))
}

@Composable private fun AnalysisPreferences(generation:Long){
    val nav=LocalSettingsNav.current
    val c=LocalContext.current.applicationContext
    val repo=remember(c){StrategyRepository.get(c)}
    val revision by repo.revisions.collectAsStateWithLifecycle()
    val snapshot=remember(revision){repo.selection()}
    val profile=remember(revision){repo.profiles().firstOrNull{it.getString("id")==snapshot.getString("mainScene")}}
    val writes=rememberProjectWrites(generation)
    conversationPreferences("vocab:","cloud_ai")
    SettingGroup("关注的内容"){
        if(profile!=null){
            val active=StrategyRepository.strings(profile.getJSONArray("focus"))
            val paused=StrategyRepository.strings(profile.optJSONArray("pausedFocus"))
            val topics=(active+paused).distinct()
            if(topics.isEmpty())SettingNote("当前场景还没有设置关注内容。")
            topics.forEach{topic->
                SettingsToggle(topic,"",topic in active,enabled=!writes.busy){enabled->
                    writes.save({repo.saveProfile(changeProfileFocus(profile,topic,enabled),revision)}){}
                }
            }
            SettingRow("编辑场景重点",profile.getString("name"),JournalIcons["Pencil"]){nav.open("sceneM")}
        }
    }
    if(snapshot.optBoolean("smartScene"))SettingNote("实时分析会随话题自动调整。上方偏好用于会后整理，手动选择场景后也用于实时分析。")
    else SettingNote("会按所选场景整理。录音中也可以临时指定本场关注的内容。")
    SettingGroup("历史依据"){
        VocabularyGrant("memory","跨会话提醒","开启后可从项目对话中对照有原话依据的条件变化，需要文字分析权限。",writes,generation)
        VocabularyGrant("cross","跨项目引用","提醒会标明来源项目。关闭跨会话提醒也会关闭这一项。",writes,generation,
            available=VocabularySources.reminders(c))
    }
    SettingRow("文字分析",icon=JournalIcons["Cloud"]){nav.open("textM")}
    SettingRow("提醒规则",icon=settingsIcon("rulesM")){nav.open("rulesM")}
    SettingNote("有足够依据时才会提示。待办仍由你确认。")
    if(writes.error)SettingNote("偏好未保存，请核对当前场景或重试。")
}

internal fun WordBook.replacePersonalWord(previous:String?,next:String,use:Boolean):WordBook{
    require(previous==null||previous in words)
    val existing=if(previous!=null)words-previous else words
    val updated=SessionVocabulary.add(existing,next)
    require(updated.size>existing.size){"DUPLICATE"}
    val word=updated.last()
    val ordered=if(previous==null)updated else words.map{if(it==previous)word else it}
    val off=if(previous==null)disabled else disabled-previous
    return copy(words=ordered,disabled=if(use)off-word else off+word)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun PersonalWords(generation:Long,all:Boolean){
    val nav=LocalSettingsNav.current
    val c=LocalContext.current.applicationContext
    val repo=rememberProjectRepository(generation)
    val writes=rememberProjectWrites(generation)
    var attempt by remember{mutableIntStateOf(0)}
    val result by projectData(repo,attempt){VocabularySources.book(c,generation,null)}
    val book=result?.getOrNull()
    var editing by remember{mutableStateOf<String?>(null)}
    var query by rememberSaveable{mutableStateOf("")}
    conversationPreferences("vocab:")
    val on=VocabularySources.enabled(c,"enabled")
    if(all)SettingAction(JournalIcons["Plus"],"添加常用词"){if(book!=null)editing=""}
    if(!all){
        val strategies=remember(c){StrategyRepository.get(c)}
        val revision by strategies.revisions.collectAsStateWithLifecycle()
        val industry=remember(revision){
            val ids=StrategyRepository.strings(strategies.selection().optJSONArray("industries"))
            strategies.profiles().filter{it.getString("id") in ids}.joinToString("、"){it.getString("name")}.ifBlank{"通用"}
        }
        SettingGroup("我的词汇"){
            SettingRow("常用词",book?.let{"${it.words.size} 个"}?:if(result==null)"读取中" else "读取失败",JournalIcons["BookText"]){nav.open("vocabM")}
            SettingRow("词汇来源",if(on)"按来源选择" else "识别辅助已关",JournalIcons["Layers"]){nav.open("filterWordsM")}
            SettingRow("行业参考词",industry,JournalIcons["BriefcaseBusiness"]){nav.open("industryM")}
        }
    }
    when{
        result==null->SettingNote("正在读取常用词…")
        book==null->SettingHint("常用词暂时无法读取","点这里重试",warm=true){attempt++}
        all->{
            OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,placeholder={Text("搜索常用词")},
                leadingIcon={Icon(JournalIcons["Search"],null)})
            val matches=book.words.filter{it.contains(query.trim(),ignoreCase=true)}
            if(matches.isEmpty())SettingNote(if(query.isBlank())"还没有常用词。可以添加人名、产品名或型号。" else "没有匹配的词，试试其他写法。")
            matches.forEach{word->
                val status=when{
                    word in book.disabled->"已停用"
                    !PersonalVocabulary.valid(word)->"仅保存在本机"
                    else->"个人添加"
                }
                SettingRow(word,status,JournalIcons["BookOpen"]){editing=word}
            }
            SettingRow("添加常用词",icon=JournalIcons["Plus"]){editing=""}
        }
        else->SettingGroup("识别时优先参考"){
            val words=remember(book){book.words.filter{it !in book.disabled&&PersonalVocabulary.valid(it)}}
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(2.dp)){
                words.take(8).forEach{word->
                    FilledTonalButton(onClick={editing=word},shape=RoundedCornerShape(14.dp),
                        colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.primaryContainer,contentColor=MaterialTheme.colorScheme.primary),
                        contentPadding=PaddingValues(horizontal=13.dp,vertical=7.dp)){Text(word,maxLines=2,overflow=TextOverflow.Ellipsis)}
                }
                if(words.size>8)TextButton(onClick={nav.open("vocabM")}){Text("全部 ${words.size} 个")}
                FilledTonalButton(onClick={editing=""},shape=RoundedCornerShape(14.dp),contentPadding=PaddingValues(horizontal=12.dp,vertical=7.dp)){
                    Icon(JournalIcons["Plus"],null,Modifier.size(16.dp));Text(" 添加")
                }
            }
            SettingNote(if(on)"帮助识别专有名词，不改写已经记下的原话。" else "词语先保存在本机。可在词汇来源里开启识别辅助。")
        }
    }
    if(!all)SettingGroup("相关设置"){
        for(id in listOf("emphasisM","rulesM","sceneM"))SettingRow(SettingsTitles.getValue(id),icon=settingsIcon(id)){nav.open(id)}
    }
    PreviewVocabulary()
    editing?.let{key->
        val original=key.takeIf{it.isNotBlank()}
        val snapshot=remember(key){book}
        if(snapshot==null||original!=null&&original !in snapshot.words)LaunchedEffect(key){editing=null}
        else{
            var draft by remember(key){mutableStateOf(key)}
            var enabled by remember(key){mutableStateOf(key !in snapshot.disabled)}
            var issue by remember(key){mutableStateOf("")}
            var removing by remember(key){mutableStateOf(false)}
            fun save(){
                val updated=if(removing)snapshot.copy(words=snapshot.words-key,disabled=snapshot.disabled-key)
                else runCatching{snapshot.replacePersonalWord(original,draft,enabled)}.getOrElse{
                    issue=if(it.message=="DUPLICATE")"常用词中已有这个词。" else "请输入有效词语，每个最多 64 个字符，最多 200 个词。"
                    return
                }
                writes.save({VocabularySources.save(c,generation,null,snapshot,updated)}){editing=null}
            }
            AlertDialog(onDismissRequest={if(!writes.busy)editing=null},title={Text(when{
                removing->"移除这个词？"
                original==null->"添加常用词"
                else->"编辑常用词"
            })},text={FormBody{
                if(removing)Text("「$key」将从个人词库移除，原有对话保持不变。")
                else{
                    OutlinedTextField(draft,{draft=it;issue=""},Modifier.fillMaxWidth(),label={Text("人名、产品或型号")},enabled=!writes.busy,singleLine=true)
                    SettingsToggle("用于识别提示","停用后，其他来源的同一个词也会停用。",enabled,enabled=!writes.busy){enabled=it}
                    if(draft.isNotBlank()&&!PersonalVocabulary.valid(draft))SettingNote("这个词不适合作为识别提示，保存后仅留在本机。")
                    if(original!=null)TextButton(onClick={removing=true},enabled=!writes.busy){Text("移除")}
                }
                if(issue.isNotBlank()||writes.error)Text(issue.ifBlank{"未能保存，请重新打开词库核对。"},color=MaterialTheme.colorScheme.error)
            }},confirmButton={TextButton(onClick={save()},enabled=!writes.busy&&(removing||draft.isNotBlank())){Text(if(removing)"移除" else "保存")}},
                dismissButton={TextButton(enabled=!writes.busy,onClick={if(removing)removing=false else editing=null}){Text("取消")}})
        }
    }
}

@Composable private fun ToggleRow(title:String,detail:String,checked:Boolean,enabled:Boolean,change:(Boolean)->Unit){
    Row(Modifier.fillMaxWidth().padding(vertical=6.dp),verticalAlignment=Alignment.CenterVertically){
        Column(Modifier.weight(1f).padding(end=12.dp)){
            Text(title,style=MaterialTheme.typography.titleMedium)
            if(detail.isNotBlank())Text(detail,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked,change,enabled=enabled)
    }
}

@Composable internal fun ProjectTerms(projectId:String) {
    val c=LocalContext.current
    WordEditor(VocabularySources.generation(c),projectId)
}

@Composable private fun WordEditor(g:Long,p:String?)=key(g,p){
    val c=LocalContext.current.applicationContext
    val repo=rememberProjectRepository(g)
    val writes=rememberProjectWrites(p?:"personal")
    val state by projectData(repo,p?:"personal"){ VocabularySources.book(c,g,p) }
    val before=state?.getOrNull()
    var draft by remember{mutableStateOf("")}
    var error by remember{mutableStateOf<String?>(null)}
    if(before==null){
        if(state?.isFailure==true)Text("词库暂时无法读取，请重新打开。")
    }else{
        fun save(book:WordBook,clear:Boolean=false){
            writes.save({VocabularySources.save(c,g,p,before,book)}){error=null;if(clear)draft=""}
        }
        if(p!=null)ToggleRow("本项目提醒","沿用个人词库中的提醒权限",!before.muted,!writes.busy){save(before.copy(muted=!it))}
        Text(if(p==null)"我的常用词" else "项目词汇",style=MaterialTheme.typography.titleMedium)
        Row(verticalAlignment=Alignment.CenterVertically){
            OutlinedTextField(draft,{draft=it;error=null},Modifier.weight(1f),singleLine=true,
                enabled=!writes.busy,label={Text("专名、产品或型号")})
            TextButton(enabled=draft.isNotBlank()&&!writes.busy,onClick={
                val words=runCatching{SessionVocabulary.add(before.words,draft)}.getOrNull()
                when{
                    words==null->error="请检查词语格式、长度和数量（最多 200 个词）"
                    words==before.words->error="词库中已有该词"
                    else->save(before.copy(words=words),true)
                }
            }){Text("添加")}
        }
        if(error!=null||writes.error)Text(error?:"未能保存，请核对后重试",color=MaterialTheme.colorScheme.error)
        if(!VocabularySources.enabled(c,"enabled"))Text("尚未开启「辅助语音识别」，词汇仅保存在本机。",style=MaterialTheme.typography.bodySmall)
        before.words.forEach{word->
            key(word){
                Row(verticalAlignment=Alignment.CenterVertically){
                    Text(word,Modifier.weight(1f))
                    Switch(word !in before.disabled,{on->
                        save(before.copy(disabled=if(on)before.disabled-word else before.disabled+word))
                    },enabled=!writes.busy)
                    TextButton(onClick={save(before.copy(words=before.words-word,disabled=before.disabled-word))},enabled=!writes.busy){Text("移除")}
                }
            }
        }
    }
}
