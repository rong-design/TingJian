package cn.anran.aiassistant.direct.sheets

import android.content.Context
import cn.anran.aiassistant.direct.phonesync.PhoneHold
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.diagnostics.BackgroundLog
import cn.anran.aiassistant.direct.diagnostics.DiagnosticPolicy
import cn.anran.aiassistant.direct.publication.InboxContent
import org.json.JSONArray
import org.json.JSONObject

/** No WorkManager wake-up, claim, migration, decryption of outbox bodies or network probe. */
internal object SheetDiagnostics {
    private val legacy = mapOf(
        "Google Sheets 已上传并核验" to "VERIFIED", "更正待同步" to "EDIT_PENDING",
        "正在核对 Google Sheets" to "CHECKING", "正在上传 Google Sheets" to "UPLOADING",
        "等待会话结束" to "WAIT_CAPTURE", "等待转写完成" to "WAIT_TRANSCRIPT", "等待纪要就绪" to "WAIT_MINUTES",
        "未同步 ·" to "OUTSIDE_SCOPE", "Google 请求额度" to "QUOTA",
        "Google 登录" to "AUTH","Google 未允许" to "FORBIDDEN","未找到目标表格" to "NOT_FOUND",
        "Google 未接受" to "REJECTED","Google 服务暂时" to "SERVER","无法解析 Google" to "DNS",
        "连接 Google 服务超时" to "TIMEOUT","Google 证书" to "CERTIFICATE","与 Google 的安全" to "TLS",
        "无法连接 Google" to "CONNECT","与 Google 服务" to "CONNECTION_LOST",
        "无法打开本地" to "LOCAL_FILE","无法读取或使用 Google" to "LOCAL_AUTH",
        "同步数据格式" to "FORMAT","已保存上传进度" to "YIELD","同步授权已变更" to "REVOKED",
        "会话内容已变化" to "SOURCE_CHANGED","收件箱表头" to "HEADER_CONFLICT",
        "表格内容与上传记录" to "READBACK_CONFLICT","单次上传内容" to "TOO_LARGE",
        "收件箱行数" to "ROW_LIMIT","无法读写本地上传" to "LOCAL_RECEIPT","Google 数据传输" to "IO_UNSPECIFIED"
    )
    internal fun status(text:String?)=if(text==null)"NO_REPORT" else
        PhoneHold.entries.firstOrNull{it.message==text}?.let{"PHONE_"+it.name}
            ?: legacy.entries.firstOrNull{text.startsWith(it.key)}?.value ?: "UNKNOWN"

    // Table markers, not the limited display list. Pivot on the first ':' only, IDs may contain ':'.
    internal const val SQL="""WITH entries AS (
      SELECT substr(id,?) AS rest,value FROM local_meta WHERE id>=? AND id<?
    ), keyed AS (
      SELECT substr(rest,1,instr(rest,':')-1) AS kind,substr(rest,instr(rest,':')+1) AS logical,value FROM entries
    ) SELECT logical,MAX(CASE WHEN kind='dirty' THEN value END),MAX(kind='blocked'),MAX(kind='seen'),
       MAX(CASE WHEN kind='trace' THEN value END)
       FROM keyed WHERE kind IN ('dirty','blocked','seen','trace')
       AND NOT EXISTS(SELECT 1 FROM local_meta gone WHERE gone.id=?||keyed.logical) GROUP BY logical"""

    fun snapshot(app:Context,store:LocalStore,generation:Long,salt:String,logical:String?,
                 work:BackgroundLog,emit:(String,JSONObject)->Unit):JSONObject {
        val report=JSONObject().put("scope",if(logical==null)"ALL" else "SESSION")
            .put("unavailable",false).put("truncated",false).put("attempts_retained_per_task",4)
            .put("events_retained_per_attempt",SheetJournal.MAX_EVENTS)
        val grant=try{SheetsAccess(app).libraryGrant()}catch(_:Exception){
            return report.put("unavailable",true).put("connection","UNREADABLE")
        } ?: return report.put("connection","NOT_CONFIGURED")
        if(grant.optLong("generation",-1)!=generation || grant.optString("revision").isBlank())
            return report.put("unavailable",true).put("connection","STALE")
        val revision=grant.getString("revision")
        val state=app.getSharedPreferences("sheets_status",0)
        val prefix="sheets-outbox:$generation:$revision:"
        val now=System.currentTimeMillis()
        var total=0
        var missing=0
        val counts=JSONObject()
        val incomplete=JSONArray()
        val emitted=mutableSetOf<String>()
        val delivery=JSONArray()
        var dropped=0L
        var older=0L
        fun history(raw:String?):JSONArray {
            val rows=SheetJournal.read(raw)
            for(i in 0 until rows.length()){
                dropped+=rows.getJSONObject(i).optInt("dropped_events").coerceAtLeast(0)
            }
            older+=rows.optJSONObject(rows.length()-1)?.optInt("older_attempts")?.coerceAtLeast(0) ?: 0
            return rows
        }
        fun task(id:String,dirty:String?,blocked:Boolean,seen:Boolean,raw:String?){
            val ref=DiagnosticPolicy.alias(salt,"conversation:$id")
            val key=InboxContent.hash(id)+"."
            val row=JSONObject().put("conversation_ref",ref)
            try {
                val history=history(raw)
                val schedule=work.link(revision,id,ref)
                val due=dirty?.toLongOrNull() ?: 0L
                val queue=when{
                    blocked->"BLOCKED"
                    due>now->"DEFERRED"
                    dirty=="ready" || due>0 -> "READY"
                    dirty!=null->"CLAIMED_OR_INTERRUPTED"
                    seen->"SETTLED"
                    else->"NO_MARKER"
                }
                val reported=status(state.getString(key,null))
                row.put("queue",queue).put("seen",seen).put("last_report",reported)
                    .put("reported_at",state.getLong("reported:$key",0))
                    .put("verified_parts_last_report",state.getInt("verified:$key",-1))
                    .put("has_verified_version",state.contains("version:$key"))
                    .put("edit_pending_at",state.getLong("pending:$revision:$id",0).takeIf{it>=grant.optLong("authorized_at")} ?: 0)
                    .put("last_edit_confirmed_at",state.getLong("last-correction:$revision:$id",0))
                    .put("not_before",due).put("workers",schedule).put("attempts",history)
                    .put("evidence",when{history.length()>0->"ATTEMPT";raw!=null->"UNREADABLE"
                        reported!="NO_REPORT"->"STATUS_ONLY";else->"NO_ATTEMPT_RECORDED"})
                if(history.length()==0)missing++
                if(raw!=null && history.length()==0)report.put("unavailable",true)
                counts.put(queue,counts.optInt(queue)+1)
            }catch(_:Exception){row.put("unavailable",true);report.put("unavailable",true)}
            if(logical==null)emit("sheets_upload",row) else delivery.put(row)
            total++
        }
        try {
            report.put("connection",if(grant.optBoolean("enabled"))"ENABLED" else "PAUSED")
                .put("edit_interval_minutes",SheetsJobs.minutes(app))
                .put("quota_not_before",state.getLong(SheetsAccess.statusKey(revision,"retry_after"),0))
            if(logical!=null){
                val meta=store.maintenance()
                if(meta.value("deleted-logical:$generation:$logical")!=null)
                    return report.put("tasks",delivery).put("removed",true)
                task(logical,meta.value(prefix+"dirty:"+logical),meta.value(prefix+"blocked:"+logical)!=null,
                    meta.value(prefix+"seen:"+logical)!=null,meta.value(prefix+"trace:"+logical))
                report.put("tasks",delivery)
            }else{
                val db=store.openHelper.readableDatabase
                db.query(SQL,arrayOf(prefix.length+1,prefix,prefix.dropLast(1)+";","deleted-logical:$generation:")).use { c ->
                    while(c.moveToNext()){
                        val id=c.getString(0)
                        emitted.add(id)
                        task(id,c.getString(1),c.getInt(2)>0,c.getInt(3)>0,c.getString(4))
                    }
                }
                // Include previous builds' retained statuses even if their markers were already removed.
                db.query("""SELECT DISTINCT COALESCE(NULLIF(logicalId,''),id) FROM recordings r
                    WHERE NOT EXISTS(SELECT 1 FROM local_meta m WHERE m.id=?||COALESCE(NULLIF(r.logicalId,''),r.id))""",
                    arrayOf("deleted-logical:$generation:")).use { c ->
                    while(c.moveToNext()){
                        val id=c.getString(0)
                        if(id !in emitted && state.contains(InboxContent.hash(id)+"."))task(id,null,false,false,null)
                    }
                }
            }
        }catch(_:android.database.SQLException){incomplete.put("upload_queue")}
         catch(_:ClassCastException){incomplete.put("status")}
        if(logical==null){
            try{
                report.put("last_probe",history(state.getString(SheetsAccess.statusKey(revision,"probe"),null)))
                val lib=SheetsLibrary.prefs(app)
                val books=lib.getStringSet("books",emptySet()).orEmpty()
                report.put("library_count",books.size)
                for(book in books){
                    val row=JSONObject().put("library_ref",DiagnosticPolicy.alias(salt,"library:$book"))
                    try{
                        row.put("synced_at",lib.getLong("synced:$book",0)).put("checked_at",lib.getLong("checked:$book",0))
                            .put("blocked",lib.getBoolean("blocked:$book",false)).put("unavailable",lib.getBoolean("unavailable:$book",false))
                            .put("refresh_marked",lib.contains("loading:$book")).put("has_error",lib.contains("error:$book"))
                            .put("attempts",history(lib.getString("trace:$book",null)))
                    }catch(_:ClassCastException){row.put("status_unreadable",true);incomplete.put("library_status")}
                    emit("sheets_library",row)
                }
            }catch(_:ClassCastException){incomplete.put("library_selection")}
        }
        if(incomplete.length()>0)report.put("unavailable",true)
        return report.put("failed_modules",incomplete).put("truncated",older>0||dropped>0)
            .put("older_attempts",older).put("dropped_events",dropped).put("queue_counts",counts).put("upload_tasks",total)
            .put("without_attempt_details",missing)
    }
}
