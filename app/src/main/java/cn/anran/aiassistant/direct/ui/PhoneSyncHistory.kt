package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cn.anran.aiassistant.direct.phonesync.*
import kotlinx.coroutines.*
import java.time.*

private val ranges=linkedMapOf(7 to "最近 7 天",30 to "最近 30 天",-1 to "自选日期",0 to "全部历史")

private fun durationText(ms:Long):String {
    val seconds=ms/1000
    return buildString{
        if(seconds>=3600)append("${seconds/3600} 小时 ")
        if(seconds>=60)append("${seconds/60%60} 分 ")
        append("${seconds%60} 秒")
    }
}

@Composable internal fun PhoneHistory(route:String,cfg:SyncConfig){
    val app=LocalContext.current.applicationContext
    val nav=LocalSettingsNav.current
    val scope=rememberCoroutineScope()
    val draft=LocalSyncDraft.current
    var busy by remember{mutableStateOf(false)}
    var selecting by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    val ready=cfg.enabled&&cfg.folders.isNotEmpty()
    val range=ranges.getValue(draft.range)
    if(route=="olderM"){
        SettingHero("找回过去的录音","保留原来的对话时间","补录旧对话",Icons.Outlined.DateRange,landscape=true)
        SettingRow("时间范围",range,Icons.Outlined.DateRange,enabled=!busy){selecting=true}
        if(selecting)SyncOption("时间范围",ranges,draft.range,{selecting=false}){draft.range=it;error=""}
        if(draft.range<0){
            ChoiceDateField("从",draft.from,{draft.from=it;error=""},enabled=!busy)
            ChoiceDateField("到",draft.until,{draft.until=it;error=""},enabled=!busy)
        }
        SettingRow("来源与时长","沿用当前规则",JournalIcons["ListFilter"],enabled=!busy){nav.open("sourceM")}
        if(!cfg.enabled)SettingHint("同步已暂停","请先开启「同步新增录音」，再检查历史录音。",JournalIcons["RefreshCw"],true){nav.open("syncM")}
        else if(!ready)SettingHint("还没有录音目录","选择需要检查的文件夹",Icons.Outlined.Folder,true){nav.open("folderM")}
        SettingNote("先在手机上筛选，核对后再导入。已导入的录音会自动跳过。")
        if(error.isNotEmpty())SettingHint("没有完成检查",error,Icons.Outlined.Info,true)
        SettingButton(if(busy)"正在核对录音和重复文件…" else "查看符合条件的录音",Icons.Outlined.Search,true,ready&&!busy){
            busy=true
            error=""
            scope.launch{
                try{
                    val zone=ZoneId.systemDefault()
                    val today=LocalDate.now(zone)
                    val interval=runCatching{
                        val from=when{
                            draft.range==0->0L
                            draft.range>0->today.minusDays(draft.range.toLong()-1).midnight(zone)
                            else->LocalDate.parse(draft.from).midnight(zone)
                        }
                        val until=when{
                            draft.range==0->Long.MAX_VALUE
                            draft.range<0->LocalDate.parse(draft.until).plusDays(1).midnight(zone)
                            else->System.currentTimeMillis()+1
                        }
                        require(from>=0 && until>from)
                        from to until
                    }.getOrNull()
                    if(interval==null){error="请选好起止日期，结束日期不能早于开始日期。";return@launch}
                    val preview=PhoneScan.preview(app,interval.first,interval.second)
                    check(cfg.revision==preview.revision && cfg.generation==preview.generation)
                    draft.preview=preview
                    nav.open("checkM")
                }catch(c:CancellationException){throw c}
                catch(_:Exception){error="请核对录音目录和读取权限，再重新检查。"}
                finally{busy=false}
            }
        }
        return
    }

    val preview=draft.preview
    DisposableEffect(Unit){onDispose{draft.preview=null}}
    if(preview==null || preview.revision!=cfg.revision || preview.generation!=cfg.generation || !ready){
        SettingHint("请重新检查录音","清单或设置已变化。重新选择日期后再核对。",Icons.Outlined.Info,true){nav.open("olderM")}
        return
    }
    var limit by remember{mutableIntStateOf(30)}
    val heading=if(draft.range<0)"${draft.from} 至 ${draft.until}" else range
    SettingGroup(heading){
        SettingRow("可导入","${preview.eligible} 条",detail="共发现 ${preview.found} 条")
        SettingRow("预计转写时长",durationText(preview.durationMs))
        SettingRow("未纳入本批","${preview.duplicate+preview.filtered+preview.review} 条",
            detail="重复 ${preview.duplicate} 条 · 已过滤 ${preview.filtered} 条 · 待确认 ${preview.review} 条")
    }
    if(preview.eligible>0)SettingGroup("本次录音"){
        preview.choices.take(limit).forEach{entry->
            SettingRow(entry.file.name,durationText(entry.durationMs),
                if(entry.source=="PHONE")Icons.Outlined.Phone else JournalIcons["FileAudio"],
                detail=callSources[entry.source].orEmpty())
        }
        if(limit<preview.eligible)SettingRow("查看更多",enabled=!busy){limit+=30}
    }else SettingNote("当前范围内没有需要导入的录音。")
    if(draft.range==0)SettingNote("全部历史也包含按文件修改时间估算日期的录音。")
    if(preview.eligible>0){
        SettingNote("确认后，录音将临时上传并交给豆包转写，可能产生费用。"+
            if(preview.sheets)"按现有 Google Sheets 授权，同步转写文字、已有纪要和已确认人物的基础资料，不上传录音文件到表格。"
            else "本批不会向 Google Sheets 上传文字。")
        if(error.isNotEmpty())SettingHint("未能确认导入",error,Icons.Outlined.Info,true)
        SettingButton(if(busy)"正在安排导入…" else "确认导入 ${preview.eligible} 条",JournalIcons["FolderInput"],true,!busy&&error.isEmpty()){
            busy=true
            scope.launch{
                try{
                    PhoneScan.confirm(app,preview,preview.sheets)
                    draft.queued=true
                    draft.preview=null
                    nav.open("logsM")
                }catch(c:CancellationException){throw c}
                catch(_:Exception){error="录音清单或授权可能有变化，请返回重新检查。"}
                finally{busy=false}
            }
        }
    }
    SettingRow("重选范围",enabled=!busy){nav.back()}
}

@Composable internal fun PhoneRecords(status:SyncStatus,enabled:Boolean,onOpen:(String)->Unit,refresh:()->Unit){
    val app=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    val nav=LocalSettingsNav.current
    var filter by remember{mutableIntStateOf(0)}
    var target by remember{mutableStateOf<SyncRow?>(null)}
    var notice by remember{mutableStateOf("")}
    var busy by remember{mutableStateOf(false)}
    val rows=status.rows
    val filtered=rows.filter{it.state==ScanPhase.FILTERED.label}
    val imported=rows.filter{it.state==ScanPhase.SAVED.label}
    val shown=when(filter){1->imported;2->filtered;else->rows}
    ActionRow(Modifier.fillMaxWidth()){
        listOf("全部 ${rows.size}","已导入 ${imported.size}","已过滤 ${filtered.size}").forEachIndexed{i,label->
            FilterChip(selected=filter==i,onClick={filter=i},label={Text(label)})
        }
    }
    if(notice.isNotEmpty())SettingNote(notice)
    if(!enabled)SettingNote("同步已暂停。开启后可以重新核对录音。")
    if(status.errors.isNotEmpty())SettingHint("有目录暂时无法读取","查看原因并重新授权",JournalIcons["FolderLock"],true){nav.open("folderM")}
    if(shown.isEmpty())SettingNote(if(rows.isEmpty())"暂无同步记录。完成检查后，可在这里查看录音的处理情况。" else "还没有这类记录。")
    else{
        if(rows.size>=100)SettingNote("显示最近 100 条同步记录。")
        val zone=ZoneId.systemDefault()
        val groups=remember(shown,zone){shown.groupBy{Instant.ofEpochMilli(it.updatedAt).atZone(zone).toLocalDate()}}
        groups.forEach{(day,items)->
            SettingGroup(if(day==LocalDate.now())"今天" else "${day.year} 年 ${day.monthValue} 月 ${day.dayOfMonth} 日"){
                items.forEach{row->
                    val saved=row.state==ScanPhase.SAVED.label
                    val transcribed=saved && row.notice.startsWith("已转写")
                    val label=when{
                        transcribed->"已转写"
                        row.state==ScanPhase.WAIT.label->"等待录音完成"
                        row.state==ScanPhase.HISTORY.label->"待重新检查"
                        else->row.state
                    }
                    val detail=if(transcribed)row.notice.removePrefix("已转写 · ") else row.notice
                    SettingRow(row.name,label,when{
                        saved->Icons.Outlined.Check
                        row.state==ScanPhase.FILTERED.label->JournalIcons["ListFilter"]
                        else->Icons.Outlined.History
                    },detail=listOf(syncTime(row.updatedAt),detail).filter{it.isNotBlank()}.joinToString(" · "),positive=transcribed,enabled=!busy){
                        val id=row.logicalId
                        if(id!=null && !row.retryable)onOpen(id) else target=row
                    }
                }
            }
        }
    }
    fun retry(row:SyncRow,source:String?=null){
        target=null;busy=true
        scope.launch{
            try{
                PhoneScan.retry(app,row.key,source)
                notice="已安排重新检查。"
                refresh()
            }catch(c:CancellationException){throw c}
            catch(_:Exception){notice="记录或设置有变化，请重新检查历史录音。"}
            finally{busy=false}
        }
    }
    target?.let{row->
        SyncDialog(if(row.retryable)"重新核对" else "录音详情",{target=null}){
            Text(row.name)
            Text(row.notice.ifBlank{row.state})
            row.logicalId?.let{id->SettingRow("查看对话"){target=null;onOpen(id)}}
            if(row.retryable&&enabled&&row in rows){
                SettingRow("按当前规则重试"){retry(row)}
                if(row.state==ScanPhase.REVIEW.label){
                    SettingNote("来源不清楚时，可以指定来源再检查。现有排除规则仍然有效。")
                    callSources.forEach{(id,label)->SettingRow(label){retry(row,id)}}
                }
            }
            if(row.state==ScanPhase.HISTORY.label)SettingRow("重新检查历史录音"){target=null;nav.open("olderM")}
            if(row.state==ScanPhase.AUTH.label)SettingRow("查看语音授权"){target=null;nav.open("speechM")}
        }
    }
}
