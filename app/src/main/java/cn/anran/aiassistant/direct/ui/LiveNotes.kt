package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.sheets.LibraryCitations
import cn.anran.aiassistant.direct.strategy.LivePoint
import cn.anran.aiassistant.direct.strategy.StrategyRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class NotePage(val title:String){ ALERTS("提示"), POINTS("重点"), MARKS("标记") }

internal fun activeLiveAlerts(alerts:List<RuleAlert>,logical:String?,generation:Long,revision:Long,now:Long)=
    alerts.filter{it.logicalId==logical&&it.generation==generation&&it.configRevision==revision&&it.state=="ACTIVE"&&now<it.expiresAt}
        .sortedWith(compareByDescending<RuleAlert>{when(it.level){"URGENT"->3;"IMPORTANT"->2;else->1}}.thenByDescending{it.createdAt})

@Composable internal fun LiveNotes(
    logical:String,generation:Long,revision:Long,segments:List<Recording>,paused:Boolean,
    reminders:List<RuleAlert>,points:List<LivePoint>,latest:LivePoint?,project:LiveProjectCard?,
    onDismiss:(RuleAlert)->Unit,onSource:(String,String)->Unit,onPoint:(LivePoint)->Unit,onRules:()->Unit,
){
    val context=LocalContext.current
    val bookmarks by remember(logical,generation){LocalStore.get(context).bookmarks().observe(logical)}.collectAsStateWithLifecycle(emptyList())
    var page by remember(logical,generation){mutableStateOf<NotePage?>(null)}
    var later by rememberSaveable(logical,generation){mutableStateOf<String?>(null)}
    var tucked by rememberSaveable(logical,generation){mutableStateOf<String?>(null)}
    var tuckedProject by remember(logical,generation){mutableStateOf<Any?>(null)}
    val alert=reminders.firstOrNull()
    val first=project?.takeIf{it.id!=tuckedProject&&alert?.level!="URGENT"}
    val message=first?.title?:when{
        alert==null->""
        alert.id==tucked->"已收起 · 查看提示"
        alert.id==later->"这条提示已留到稍后查看"
        else->alert.text
    }
    val scheme=MaterialTheme.colorScheme
    val warm=if(LocalDarkAppearance.current)Color(0xffe5b689)else Color(0xff86552e)
    val paper=if(LocalDarkAppearance.current)Color(0xff2a2d33)else Color(0xfff7f3ee)
    Column(Modifier.fillMaxSize()){
        HorizontalDivider(color=scheme.outlineVariant)
        Spacer(Modifier.height(7.dp))
        Row(Modifier.weight(1f).fillMaxWidth().background(paper,RoundedCornerShape(14.dp)),
            verticalAlignment=Alignment.CenterVertically){
            Row(Modifier.weight(1f).fillMaxHeight().then(first?.visible?:Modifier)
                .clickable(role=Role.Button,onClickLabel="本场提示全文"){page=NotePage.ALERTS}.padding(horizontal=8.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                Icon(JournalIcons["Lightbulb"],null,Modifier.size(16.dp),tint=warm)
                Text("提示",style=MaterialTheme.typography.labelMedium.copy(fontWeight=FontWeight.SemiBold),color=warm,maxLines=1)
                Text(message,Modifier.weight(1f).then(confirmedMotion(first?.id?:alert?.id,220)),
                    maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
            }
            if(first!=null||alert!=null&&alert.id!=tucked)IconButton(onClick={
                if(first!=null)tuckedProject=first.id else tucked=alert?.id
            }){Icon(JournalIcons["X"],"仅收起当前提示",Modifier.size(17.dp),tint=warm)}
        }
        Row(Modifier.weight(1f).fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
            Row(Modifier.weight(1f).fillMaxHeight().clickable(role=Role.Button,onClickLabel="查看重点与依据"){page=NotePage.POINTS}
                .padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)){
                Icon(JournalIcons["NotebookPen"],null,Modifier.size(16.dp),tint=scheme.onPrimaryContainer)
                Text("重点",style=MaterialTheme.typography.labelMedium.copy(fontWeight=FontWeight.SemiBold),color=scheme.onPrimaryContainer,maxLines=1)
                if(points.isNotEmpty())Text(points.size.toString(),
                    Modifier.background(scheme.primaryContainer,RoundedCornerShape(6.dp)).padding(horizontal=4.dp,vertical=1.dp),
                    style=MaterialTheme.typography.labelSmall.copy(fontSize=11.sp),color=scheme.onPrimaryContainer,maxLines=1)
                Text(latest?.text.orEmpty(),Modifier.weight(1f).then(confirmedMotion(latest?.run?.id,220)),maxLines=1,
                    overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                Icon(JournalIcons["ChevronRight"],null,Modifier.size(15.dp),tint=scheme.onPrimaryContainer)
            }
            FilledTonalButton(onClick={page=NotePage.MARKS},contentPadding=PaddingValues(horizontal=8.dp,vertical=5.dp),
                shape=RoundedCornerShape(12.dp),modifier=Modifier.defaultMinSize(minWidth=48.dp,minHeight=34.dp),
                colors=ButtonDefaults.filledTonalButtonColors(containerColor=scheme.primaryContainer,contentColor=scheme.onPrimaryContainer)){
                Icon(JournalIcons["Bookmark"],"本场标记",Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(bookmarks.size.toString(),style=MaterialTheme.typography.labelMedium)
            }
        }
    }
    val current=page?:return
    WorkbenchBottomPanel("本场记录",onClose={page=null}){
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
            for(item in NotePage.entries)FilterChip(current==item,{page=item},label={
                val count=when(item){
                    NotePage.ALERTS->reminders.size+if(project==null)0 else 1
                    NotePage.POINTS->points.size
                    NotePage.MARKS->bookmarks.size
                }
                Text(item.title+" "+count)
            })
        }
        key(current){
            when(current){
                NotePage.ALERTS->{
                    project?.details?.invoke()
                    var rules by remember(revision){mutableStateOf<Map<String,String>>(emptyMap())}
                    LaunchedEffect(revision){
                        rules=withContext(Dispatchers.IO){
                            runCatching{StrategyRepository.get(context).rules().associate{it.id to it.name}}.getOrDefault(emptyMap())
                        }
                    }
                    if(reminders.isEmpty()&&project==null)SettingNote("暂时没有需要留意的事。有重要提醒时会显示在这里。")
                    for(row in reminders)key(row.id){
                        val citation=row.id.startsWith(LibraryCitations.PREFIX)
                        val ai=row.ruleId=="AI_PROPOSAL"
                        val title=if(citation)"资料库核对" else if(ai)"分析建议" else rules[row.ruleId]?:"规则提醒"
                        Text(title+" · "+when(row.level){"URGENT"->"紧急";"IMPORTANT"->"重要";else->"普通"},
                            style=MaterialTheme.typography.labelMedium,color=warm)
                        Text(row.text)
                        if(!ai&&row.evidence.isNotBlank())Text(row.evidence,style=MaterialTheme.typography.bodySmall)
                        ActionRow{
                            if(!ai)TextButton(onClick={page=null;onSource(row.recordingId,row.sourceId)}){Text("查看原话")}
                            if(ai)TextButton(onClick={tucked=null;later=if(later==row.id)null else row.id;page=null}){
                                Text(if(later==row.id)"恢复显示" else "稍后看")
                            }
                            TextButton(onClick={if(citation)LibraryCitations.dismiss(row.id)else onDismiss(row)}){Text("隐藏这条提醒")}
                        }
                        HorizontalDivider()
                    }
                    SettingRow("提醒规则",icon=JournalIcons["BellRing"]){page=null;onRules()}
                }
                NotePage.POINTS->{
                    SessionFocusAction(logical)
                    if(points.isEmpty())SettingNote("暂时没有可核对的重点。可以先指定本场想关注的内容。")
                    for(p in points)key(p.topic){
                        Text(p.text)
                        TextButton(onClick={onPoint(p)}){Text("核对原话依据")}
                        HorizontalDivider()
                    }
                }
                NotePage.MARKS->LiveBookmarks(logical,generation,segments,paused,inlineList=true){page=null}
            }
        }
    }
}
