package cn.anran.aiassistant.direct.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*

internal data class TitleAction(val icon:ImageVector,val description:String,val invoke:()->Unit)
internal val LocalTitleAction=staticCompositionLocalOf<MutableState<TitleAction?>?> { null }

@Composable internal fun SettingAction(icon:ImageVector,description:String,onClick:()->Unit){
    val slot=LocalTitleAction.current ?: return
    val action by rememberUpdatedState(onClick)
    DisposableEffect(slot,icon,description) {
        val item=TitleAction(icon.journal(),description){action()}
        slot.value=item
        onDispose { if(slot.value===item)slot.value=null }
    }
}

internal val calmText:Color @Composable get()=if(LocalDarkAppearance.current) Color(0xff91cbbd) else Color(0xff357368)
private val iconMap=mapOf("Add" to "Plus","Refresh" to "RefreshCw","Info" to "Info",
    "ExpandMore" to "ChevronDown","ChevronRight" to "ChevronRight","Search" to "Search",
    "Folder" to "Folder","FolderOpen" to "Folder","People" to "UsersRound","Person" to "UserRound",
    "PersonOutline" to "UserRound","PersonAdd" to "UserRoundPlus","Edit" to "Pencil","LocationOn" to "MapPin",
    "Mic" to "Mic","GraphicEq" to "AudioLines","Check" to "Check","Storage" to "HardDrive",
    "History" to "History","Tune" to "SlidersHorizontal","Schedule" to "Clock","Notifications" to "Bell",
    "Cake" to "Cake","CalendarMonth" to "CalendarDays","Cloud" to "Cloud","CloudUpload" to "CloudUpload",
    "Delete" to "Trash2","Headphones" to "Headphones","Lock" to "LockKeyhole","Wifi" to "Wifi",
    "VisibilityOff" to "EyeOff","NotificationsOff" to "BellOff","FavoriteBorder" to "Heart",
    "AutoStories" to "BookOpen","BookmarkBorder" to "Bookmark","Close" to "X","ContentCut" to "Scissors",
    "List" to "List","Message" to "MessageSquareText","BusinessCenter" to "BriefcaseBusiness","Layers" to "Layers",
    "CheckCircleOutline" to "CircleCheck","FlashOn" to "Activity","DateRange" to "CalendarDays",
    "Shield" to "ShieldCheck","HealthAndSafety" to "ShieldCheck","Call" to "Phone","Phone" to "Phone",
    "VolumeUp" to "AudioLines","Map" to "Map","MoreHoriz" to "Ellipsis","TableChart" to "Table2")
internal fun ImageVector.journal(): ImageVector = if(!name.contains('.'))this else
    iconMap[name.substringAfterLast('.')]?.let(JournalIcons::get) ?: this

@Composable private fun Modifier.rowLine():Modifier {
    val line=MaterialTheme.colorScheme.outlineVariant
    return drawBehind { drawLine(line,Offset(0f,size.height-0.5f),Offset(size.width,size.height-0.5f),1.dp.toPx()) }
}

@Composable private fun RowScope.SettingLabel(title:String,detail:String,lines:Int=Int.MAX_VALUE,danger:Boolean=false) {
    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)){
        Text(title,fontSize=16.sp,lineHeight=24.sp,color=if(danger)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        if(detail.isNotBlank()) Text(detail,fontSize=13.sp,lineHeight=20.sp,maxLines=lines,
            overflow=TextOverflow.Ellipsis,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable private fun LeadIcon(icon:ImageVector?,danger:Boolean=false){
    if(icon!=null)Box(Modifier.width(23.dp),contentAlignment=Alignment.Center) {
        Icon(icon.journal(),null,Modifier.size(20.dp),tint=if(danger)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onPrimaryContainer)
    }
}

@Composable internal fun SettingRow(title:String,value:String="",icon:ImageVector?=null,detail:String="",
    enabled:Boolean=true,positive:Boolean=false,danger:Boolean=false,onClick:(()->Unit)?=null) {
    val action=if(onClick==null)Modifier else Modifier.clickable(enabled,role=Role.Button,onClick=onClick)
    val color=if(positive)calmText else MaterialTheme.colorScheme.onSurfaceVariant
    val large=LocalDensity.current.fontScale>1.30f
    BoxWithConstraints(Modifier.fillMaxWidth().rowLine().then(action).graphicsLayer { alpha=if(enabled)1f else .60f }){
        val stack=large||maxWidth<286.dp
        val limit=maxWidth*.43f
        Row(Modifier.fillMaxWidth().heightIn(min=55.dp).padding(vertical=9.dp),
            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
            LeadIcon(icon,danger)
            if(stack&&value.isNotEmpty()) {
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)){
                    Text(title,style=MaterialTheme.typography.bodyLarge,color=if(danger)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    Text(value,style=MaterialTheme.typography.bodyMedium,color=color)
                    if(detail.isNotBlank())Text(detail,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }else SettingLabel(title,detail,danger=danger)
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)){
                if(value.isNotEmpty()&&!stack)Text(value,Modifier.widthIn(max=limit),color=color,fontSize=13.5.sp,
                    lineHeight=20.sp,textAlign=TextAlign.End)
                if(onClick!=null)Icon(JournalIcons["ChevronRight"],null,Modifier.size(14.dp),tint=MaterialTheme.colorScheme.outline)
            }
        }
    }
}

@Composable internal fun SettingGroup(title:String,action:(@Composable ()->Unit)?=null,
                                     content:@Composable ColumnScope.()->Unit){
    Column(Modifier.fillMaxWidth()) {
        if(title.isNotBlank()||action!=null)Row(Modifier.fillMaxWidth().padding(top=if(action==null)21.dp else 9.dp,bottom=3.dp),
            verticalAlignment=Alignment.CenterVertically) {
            Text(title,Modifier.weight(1f).semantics{heading()},fontSize=13.sp,lineHeight=21.sp,letterSpacing=.35.sp,
                color=MaterialTheme.colorScheme.onSurfaceVariant,fontWeight=FontWeight.Medium)
            action?.invoke()
        }
        content()
    }
}

@Composable internal fun SettingsSection(title:String,inset:Boolean=false,action:(@Composable ()->Unit)?=null,
                                         content:@Composable ColumnScope.()->Unit) {
    SettingGroup(title,action){
        if(inset)Column(Modifier.fillMaxWidth().padding(vertical=7.dp),verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
        else content()
    }
}
@Composable internal fun SettingsDivider() { HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant) }

@Composable internal fun SettingsEntry(title:String,summary:String="",icon:ImageVector?=null,summaryLines:Int=2,
                                      trailingIcon:ImageVector=Icons.Outlined.ChevronRight,onClick:(()->Unit)?=null){
    val action=if(onClick==null)Modifier else Modifier.clickable(role=Role.Button,onClick=onClick)
    Row(Modifier.fillMaxWidth().heightIn(min=55.dp).then(action).padding(vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        LeadIcon(icon)
        SettingLabel(title,summary,summaryLines)
        if(onClick!=null)Icon(trailingIcon.journal(),null,Modifier.size(17.dp),tint=MaterialTheme.colorScheme.outline)
    }
}

@Composable internal fun SettingsToggle(title:String,summary:String,checked:Boolean,enabled:Boolean=true,onChange:(Boolean)->Unit) =
    JournalToggle(title,summary,checked,null,enabled,onChange)
@Composable internal fun SettingsToggle(title:String,summary:String,checked:Boolean,icon:ImageVector,enabled:Boolean=true,onChange:(Boolean)->Unit) =
    JournalToggle(title,summary,checked,icon,enabled,onChange)

@Composable private fun JournalToggle(title:String,summary:String,checked:Boolean,icon:ImageVector?,enabled:Boolean,onChange:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=55.dp).rowLine()
        .toggleable(checked,enabled,role=Role.Switch,onValueChange=onChange)
        .graphicsLayer { alpha=if(enabled)1f else .60f }.padding(vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        LeadIcon(icon)
        SettingLabel(title,summary)
        val track=if(checked)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha=.33f)
        val toggled by animateFloatAsState(if(checked)1f else 0f,tween(if(LocalReducedMotion.current)0 else 180),label="开关")
        Box(Modifier.size(44.dp,26.dp).background(track,CircleShape).padding(3.dp)){
            Box(Modifier.offset { IntOffset((18.dp*toggled).roundToPx(),0) }.size(20.dp)
                .background(if(checked&&LocalDarkAppearance.current)MaterialTheme.colorScheme.background else Color.White,CircleShape))
        }
    }
}

@Composable internal fun SettingNote(text:String) {
    Text(text,Modifier.fillMaxWidth().padding(top=6.dp,bottom=12.dp),
        fontSize=13.sp,lineHeight=21.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable internal fun SettingHint(title:String,detail:String="",icon:ImageVector?=null,warm:Boolean=false,
                                    onClick:(()->Unit)?=null) {
    val scheme=MaterialTheme.colorScheme
    val fill=if(warm)scheme.tertiaryContainer else scheme.primaryContainer
    val ink=if(warm)scheme.tertiary else scheme.onPrimaryContainer
    Row(Modifier.fillMaxWidth().padding(vertical=7.dp).clip(MaterialTheme.shapes.medium).background(fill)
        .then(if(onClick==null)Modifier else Modifier.clickable(role=Role.Button,onClick=onClick))
        .heightIn(min=54.dp).padding(16.dp),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(12.dp)){
        if(icon!=null)Icon(icon.journal(),null,Modifier.size(22.dp),tint=ink)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){
            Text(title,fontSize=15.sp,lineHeight=23.sp,fontWeight=FontWeight.Medium,color=ink)
            if(detail.isNotBlank())Text(detail,fontSize=13.sp,lineHeight=20.sp,color=scheme.onSurfaceVariant)
        }
        if(onClick!=null)Icon(JournalIcons["ChevronRight"],null,Modifier.size(16.dp),tint=ink)
    }
}

@Composable internal fun SettingButton(title:String,icon:ImageVector?=null,primary:Boolean=false,enabled:Boolean=true,onClick:()->Unit) {
    val scheme=MaterialTheme.colorScheme
    val brush=if(primary&&!LocalDarkAppearance.current)Brush.horizontalGradient(listOf(Color(0xff193959),Color(0xff315d85)))
        else (if(primary)scheme.primary else scheme.primaryContainer).let{Brush.horizontalGradient(listOf(it,it))}
    val ink=if(primary)scheme.onPrimary else scheme.onPrimaryContainer
    Row(Modifier.fillMaxWidth().padding(top=12.dp,bottom=7.dp).graphicsLayer{alpha=if(enabled)1f else .50f}
        .clip(RoundedCornerShape(15.dp)).background(brush).clickable(enabled=enabled,role=Role.Button,onClick=onClick)
        .heightIn(min=49.dp).padding(10.dp),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
        verticalAlignment=Alignment.CenterVertically){
        if(icon!=null)Icon(icon.journal(),null,Modifier.size(19.dp),tint=ink)
        Text(title,color=ink,fontWeight=FontWeight.SemiBold,fontSize=15.sp,lineHeight=22.sp)
    }
}

@Composable internal fun SettingHero(title:String,detail:String="",eyebrow:String="",icon:ImageVector?=null,
    warm:Boolean=false,landscape:Boolean=false,onClick:(()->Unit)?=null) {
    val dark=LocalDarkAppearance.current
    val route=LocalSettingsNav.current.route
    val paper=when{
        warm&&dark->Color(0xff352e28)
        warm->Color(0xfff7f1e8)
        dark->Color(0xff1c2b3d)
        else->Color(0xffedf3fa)
    }
    val ink=MaterialTheme.colorScheme.onSurface
    val action=if(onClick==null)Modifier else Modifier.clickable(role=Role.Button,onClick=onClick)
    Box(Modifier.fillMaxWidth().padding(top=10.dp,bottom=3.dp).clip(RoundedCornerShape(20.dp))
        .background(paper).then(action).heightIn(min=137.dp),contentAlignment=Alignment.CenterStart) {
        if(landscape)Box(Modifier.matchParentSize()){
            val art=Modifier.fillMaxWidth(.69f).fillMaxHeight().align(Alignment.CenterEnd)
            when(route) {
                "finishM","locM","taskcalM" -> MemoryArt(1,art)
                "rulesM","birthM" -> MemoryArt(2,art)
                "backupM","recallM" -> MemoryArt(0,art)
                "syncM" -> ArtRegion(1,art)
                else -> ArtRegion(0,art)
            }
            Box(Modifier.matchParentSize().background(Brush.horizontalGradient(
                .32f to paper,.56f to paper.copy(alpha=.84f),1f to paper.copy(alpha=if(dark).48f else .07f))))
        }
        Column(Modifier.fillMaxWidth().padding(horizontal=17.dp,vertical=18.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)){
            if(eyebrow.isNotEmpty()||icon!=null)Row(verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(7.dp)){
                if(icon!=null)Icon(icon.journal(),null,Modifier.size(17.dp),tint=ink)
                if(eyebrow.isNotEmpty())Text(eyebrow,color=ink,fontSize=13.sp,lineHeight=20.sp)
            }
            Text(title,fontSize=22.sp,lineHeight=31.sp,color=ink,fontFamily=FontFamily.Serif,fontWeight=FontWeight.Medium)
            if(detail.isNotEmpty())Text(detail,Modifier.fillMaxWidth(if(landscape).82f else 1f),
                fontSize=13.sp,lineHeight=20.sp,color=ink.copy(alpha=.84f))
        }
    }
}
