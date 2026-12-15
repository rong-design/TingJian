package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*
import java.util.Calendar

@Composable internal fun MemoryMine(scene: Int) {
    val nav = LocalSettingsNav.current
    val deck = LocalDeck.current
    val view = deck?.feed?.state?.collectAsStateWithLifecycle()?.value
    var start by remember(deck) { mutableStateOf<Long?>(null) }
    LaunchedEffect(deck) {
        if (deck != null) start = withContext(Dispatchers.IO) { runCatching { deck.feed.repo.oldest() }.getOrNull() }
    }
    Row(Modifier.fillMaxWidth().padding(vertical=16.dp), verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(56.dp).background(MaterialTheme.colorScheme.primaryContainer,CircleShape),
            contentAlignment=Alignment.Center){
            Text("我",fontSize=21.sp,color=MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)){
            Text("我的听见",fontSize=21.sp,lineHeight=29.sp,fontWeight=FontWeight.SemiBold)
            start?.let { Text("从 " + memoryTime(it, "yyyy 年 M 月 d 日") + " 开始",fontSize=13.sp,
                lineHeight=20.sp,color=MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        val time=scene.takeIf{it in 0..3} ?: hourScene(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
        IconButton({nav.open("lookM")}) {
            Icon(JournalIcons[listOf("Sunrise","Sun","Sunset","MoonStar")[time]],"外观与动效",Modifier.size(21.dp))
        }
    }
    val story=view?.stories?.firstOrNull()
    if(deck!=null && view!=null && story!=null){
        if(view.prefs.show) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                Text("后来",Modifier.weight(1f),fontWeight=FontWeight.Medium,fontSize=17.sp)
                TextButton({deck.open(MemoryPage.STORIES)}){
                    Text("全部")
                    Icon(JournalIcons["ChevronRight"],null,Modifier.size(15.dp))
                }
            }
            Surface({deck.open(MemoryPage.STORY,story=story.id)},Modifier.fillMaxWidth().padding(bottom=9.dp),
                shape=RoundedCornerShape(19.dp),color=memoryPaper){
                Box(Modifier.heightIn(min=102.dp)){
                    Box(Modifier.matchParentSize()){
                        MemoryArt(story.art,Modifier.fillMaxWidth(.43f).fillMaxHeight())
                        Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                            0f to memoryPaper.copy(alpha=.06f),.25f to memoryPaper.copy(alpha=.12f),.43f to memoryPaper)))
                    }
                    Row(Modifier.fillMaxWidth().align(Alignment.Center).padding(end=13.dp,top=14.dp,bottom=14.dp),
                        verticalAlignment=Alignment.CenterVertically){
                        Spacer(Modifier.weight(.37f))
                        Column(Modifier.weight(.63f),verticalArrangement=Arrangement.spacedBy(5.dp)){
                            Text(story.title.ifBlank{"后来"},fontFamily=FontFamily.Serif,
                                fontSize=18.sp,lineHeight=26.sp,maxLines=2,overflow=TextOverflow.Ellipsis)
                            val name=story.quotes.firstOrNull()?.let{view.resolved[it]?.name}
                            Text(listOfNotNull(name,"${story.quotes.size} 句珍藏").joinToString(" · "),
                                color=MaterialTheme.colorScheme.onSurfaceVariant,fontSize=13.sp,lineHeight=20.sp)
                        }
                        Icon(JournalIcons["ChevronRight"],null,Modifier.size(15.dp))
                    }
                }
            }
        }else SettingRow("全部后来","${view.stories.size} 段",JournalIcons["BookHeart"]){deck.open(MemoryPage.STORIES)}
    }
    SettingRow("珍藏的声音",view?.let{"${it.lines.size} 句"}?:"读取中",JournalIcons["Heart"],enabled=view!=null){
        if(deck!=null){deck.filter=null;deck.open(MemoryPage.ALBUM)}
    }
    SettingRow("回顾偏好",view?.let{if(it.prefs.show)"已开启" else "已关闭"}.orEmpty(),settingsIcon("recallM")){
        nav.open("recallM")
    }
}

@Composable internal fun MemorySetting(route:String){
    val deck=LocalDeck.current
    val view=deck?.feed?.state?.collectAsStateWithLifecycle()?.value
    if(deck==null||view==null){
        var slow by remember { mutableStateOf(false) }
        LaunchedEffect(Unit){delay(1800);slow=true}
        SettingNote(if(slow)"暂时读不到回忆，正在重试。可以先返回，稍后再来。" else "正在读取回忆…")
        return
    }
    if(route=="alertM")MemoryNotes(deck,view) else RecallOptions(deck,view,true)
    if(deck.routes.isEmpty()&&deck.error.isNotEmpty())SettingNote(deck.error)
}

@Composable internal fun RecallOptions(deck:MemoryDeck,view:MemoryView,full:Boolean){
    val nav=LocalSettingsNav.current
    val prefs=view.prefs
    fun save(p:MemoryPrefs)=deck.change(view,view.book.copy(prefs=p)){}
    if(full)SettingHero("留给下一次见面","由你挑选想再看到的原话","回顾偏好",JournalIcons["BookHeart"],warm=true,landscape=true)
    SettingsToggle("主动展示珍藏","在首页、人物和我的显示你选的内容",prefs.show,JournalIcons["Heart"],!deck.busy){
        save(prefs.copy(show=it,independentCues=prefs.remindersEnabled,cues=prefs.remindersEnabled))
    }
    SettingsToggle("见面时提醒我","",prefs.remindersEnabled,JournalIcons["Bookmark"],!deck.busy){save(prefs.reminders(it))}
    SettingsToggle("见面时先隐藏原话和留言","点开后查看",prefs.privateCue,JournalIcons["EyeOff"],!deck.busy){
        save(prefs.copy(privateCue=it))
    }
    SettingGroup("整理回忆"){
        SettingRow("见面留言","${view.book.cues.size} 条",JournalIcons["MessageCircle"]){
            if(full)nav.open("alertM") else deck.open(MemoryPage.NOTES)
        }
        SettingRow("我的珍藏","${view.lines.size} 句",JournalIcons["Heart"]){deck.filter=null;deck.open(MemoryPage.ALBUM)}
        SettingRow("全部后来","${view.stories.size} 段",JournalIcons["BookOpen"]){deck.open(MemoryPage.STORIES)}
        SettingRow("已收起的回顾",icon=JournalIcons["EyeOff"]){deck.open(MemoryPage.HIDDEN)}
    }
    SettingNote("关闭主动展示后仍可手动翻阅，见面提醒单独设置。私人留言保存在本机和加密备份里。")
}
