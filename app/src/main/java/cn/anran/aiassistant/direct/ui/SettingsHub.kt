package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.util.Calendar

private val settingsRows = linkedMapOf(
    "录音与资料" to listOf("guardM","spaceM","syncM","backupM"),
    "对话与提醒" to listOf("recordM","finishM","wordM","rulesM"),
    "日程" to listOf("taskcalM","birthM"),
    "服务与外观" to listOf("modelM","sheetsM","lookM","costM")
)
private val searchHints = mapOf(
    "spaceM" to "清理 音频 空间 删除 录音", "recordM" to "设备 蓝牙 麦克风 感知 小听 前滚 耳机 反馈",
    "syncM" to "电话 微信 QQ 录音机", "modelM" to "云端 模型 豆包 语音 授权 API",
    "backupM" to "恢复 清除 加密 旧安装包", "sheetsM" to "表格 同步 谷歌 google 授权",
    "libsM" to "知识库 工作表", "wordM" to "关键词 热词", "lookM" to "颜色 深色 动画 减少动态 夜间 暗色",
    "costM" to "费用 预算 诊断 日志", "guardM" to "中断 麦克风 占用", "finishM" to "标题 纪要 待办 章节 导图",
    "testM" to "全部诊断 单场诊断 脱敏诊断 应用日志",
    "recallM" to "珍藏 后来 回忆 见面留言", "locM" to "地名 坐标 定位", "mapsM" to "标注 地名",
    "voiceM" to "登记 人物 样本", "alertM" to "下次见面", "advM" to "密钥 接口", "olderM" to "历史录音 补录 导入前核对"
)

internal fun findSettings(input:String):List<String>{
    val words=input.trim().split(Regex("\\s+"))
    // An import review requires a preview batch. Start at its date picker.
    val candidates=(settingsRows.values.flatten()+SettingsTitles.keys).distinct()
    return candidates.filterNot { it in setOf("me","mainSearchM","checkM") }.filter { id ->
        val searchable=SettingsTitles.getValue(id)+" "+searchHints[id].orEmpty()
        words.all { searchable.contains(it,ignoreCase=true) }
    }
}

@Composable internal fun SettingsHub(motion:MotionPreference,appearance:AppearanceControl){
    val nav=LocalSettingsNav.current
    when(nav.route) {
        "lookM" -> AppearancePanel(motion,appearance)
        "mainSearchM" -> SettingsSearch()
        "recallM","alertM" -> MemorySetting(nav.route)
        else -> {
            SettingAction(JournalIcons["Search"],"查找设置"){nav.open("mainSearchM")}
            val scene=LocalContext.current.getSharedPreferences("appearance",0).getInt("scene",-1)
            MemoryMine(scene)
            settingsRows.forEach { (label,ids) ->
                SettingGroup(label) {
                    ids.forEach { id ->
                        val summary=when(id) {
                            in SyncRoutes -> syncBrief(id)
                            in PrivateRoutes -> privateBrief(id)
                            in RecordingRoutes -> conversationBrief(id)
                            else -> sceneNames.getOrNull(scene)?:"随时间变化"
                        }
                        SettingRow(SettingsTitles.getValue(id),summary,settingsIcon(id),
                            positive=summary in setOf("今日无中断","可用","已连接")){nav.open(id)}
                    }
                }
            }
        }
    }
}

@Composable private fun SettingsSearch(){
    val nav=LocalSettingsNav.current
    var query by rememberSaveable { mutableStateOf("") }
    JournalSearch(query,"搜索设置"){query=it}
    val results=remember(query){findSettings(query)}
    SettingGroup(if(query.isBlank())"常用设置" else "匹配的设置"){
        if(results.isEmpty())SettingNote("没有找到相关设置，试试其他关键词。")
        results.forEach { id -> SettingRow(SettingsTitles.getValue(id),icon=settingsIcon(id)){nav.open(id)} }
    }
}

@Composable internal fun JournalSearch(text:String,placeholder:String,onChange:(String)->Unit){
    TextField(text,onChange,Modifier.fillMaxWidth().padding(top=8.dp),singleLine=true,
        textStyle=MaterialTheme.typography.bodyLarge,
        shape=RoundedCornerShape(15.dp),
        leadingIcon={Icon(JournalIcons["Search"],null,Modifier.size(19.dp))},
        placeholder={Text(placeholder,style=MaterialTheme.typography.bodyMedium)},
        trailingIcon=if(text.isEmpty())null else ({IconButton({onChange("")}){Icon(JournalIcons["CircleX"],"清空输入",Modifier.size(19.dp))}}),
        colors=TextFieldDefaults.colors(
            focusedContainerColor=MaterialTheme.colorScheme.surfaceVariant,
            unfocusedContainerColor=MaterialTheme.colorScheme.surfaceVariant,
            focusedIndicatorColor=Color.Transparent,unfocusedIndicatorColor=Color.Transparent))
}

private val sceneNames=listOf("清晨","白天","黄昏","夜晚")
@Composable internal fun AppearancePanel(motion:MotionPreference,appearance:AppearanceControl){
    val prefs=LocalContext.current.getSharedPreferences("appearance",0)
    var scene by remember(prefs){mutableIntStateOf(prefs.getInt("scene",-1))}
    val index=scene.takeIf{it in sceneNames.indices} ?: hourScene(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
    fun change(i:Int){scene=i;prefs.edit().putInt("scene",i).apply()}
    val ink=MaterialTheme.colorScheme.primary
    SettingGroup("四时山水"){
        Column(Modifier.selectableGroup().padding(vertical=8.dp),verticalArrangement=Arrangement.spacedBy(10.dp)){
            repeat(2){row->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(11.dp)){
                    for(i in row*2..row*2+1){
                        val selected=i==index
                        val shape=RoundedCornerShape(15.dp)
                        Column(Modifier.weight(1f).clip(shape)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .then(if(selected)Modifier.border(2.dp,ink,shape) else Modifier)
                            .selectable(selected,role=Role.RadioButton){change(i)}){
                            ArtRegion(i,Modifier.fillMaxWidth().height(77.dp))
                            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp,vertical=7.dp),verticalAlignment=Alignment.CenterVertically){
                                Text(sceneNames[i],Modifier.weight(1f),fontSize=14.sp,lineHeight=21.sp)
                                if(selected)Icon(JournalIcons["Check"],"当前山水",Modifier.size(17.dp),tint=ink)
                            }
                        }
                    }
                }
            }
        }
        SettingsToggle("跟随当地时间","",scene==-1,JournalIcons["Clock3"]){change(if(it)-1 else index)}
    }
    SettingGroup("外观"){
        Row(Modifier.fillMaxWidth().padding(vertical=10.dp).clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant).padding(3.dp).selectableGroup()){
            listOf(Appearance.LIGHT_FIRST,Appearance.DARK_FIRST,Appearance.SYSTEM).forEach { item->
                val selected=item.dark==appearance.current.dark
                Box(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                    .background(if(selected)MaterialTheme.colorScheme.surface else Color.Transparent)
                    .selectable(selected,role=Role.RadioButton){appearance.select(item)}.heightIn(min=48.dp),
                    contentAlignment=Alignment.Center){
                    Text(item.label,fontSize=14.sp,lineHeight=21.sp,fontWeight=if(selected)FontWeight.Medium else FontWeight.Normal)
                }
            }
        }
        SettingsToggle("减少动态效果","",motion.reduced,JournalIcons["Wind"],onChange=motion.update)
        SettingNote("减少切换时的移动，保留保存和操作反馈。")
    }
}
