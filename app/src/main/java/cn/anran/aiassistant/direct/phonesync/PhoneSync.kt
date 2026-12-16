package cn.anran.aiassistant.direct.phonesync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.ContactsContract.PhoneLookup
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.domain.SessionInfo
import cn.anran.aiassistant.direct.identity.SessionParticipants
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.maintenance.OperationGate
import org.json.JSONArray
import org.json.JSONObject

internal enum class PhoneHold(val note:String) {
    DISABLED("通话录音同步已关闭"), GENERATION("此录音不在当前数据范围内"),
    SOURCE("这类录音来源已关闭"), SHEETS_SCOPE("此录音未授权同步到 Google Sheets"),
    CLOUD("请检查云端录音处理授权"), FOLDER("原录音目录已移除"),
    FOLDER_PERMISSION("请在通话录音中重新授权原目录"), WIFI("等待连接 Wi-Fi"),
    CONTACT("已排除此联系人"), CATEGORY("已排除此类录音"), DURATION("未达到录音时长要求"),
    CHANGED("录音规则已更新，等待重新核对"), INVALID("录音来源信息不完整"),
    REVIEW("请在通话录音中核对来源、联系人及通讯录权限");
    val message get()="暂未同步 · "+note
}

internal object PhoneSync {
    private const val KEY="phone_sync_v1"
    private fun prefs(c:Context)=c.getSharedPreferences("settings",0)
    private fun JSONArray.strings()=(0 until length()).map{getString(it)}.toSet()
    internal fun decode(raw:String,g:Long):SyncConfig {
        val j=JSONObject(raw)
        if(j.getLong("g")!=g)return SyncConfig(generation=g)
        val rows=j.getJSONArray("folders")
        val folders=(0 until rows.length()).map { i ->
            val f=rows.getJSONObject(i)
            SyncFolder(f.getString("id"),f.getString("uri"),f.getString("kind"),f.getLong("at"))
        }
        // Before the fourth rule, preferences stored all three values even if never edited.
        // Only replace the old defaults once. A prior all-named exclusion must still cover profiles.
        val legacy=!j.has("matched")
        val defaults=SyncConfig()
        fun threshold(key:String,old:Int,now:Int):Int {
            val saved=j.getInt(key)
            return if(legacy && saved==old)now else saved
        }
        val named=threshold("named",10,defaults.named)
        return SyncConfig(enabled=j.getBoolean("on"),generation=g,revision=j.getLong("rev"),folders=folders,
            sheets=j.getBoolean("sheets"),wifi=j.getBoolean("wifi"),sources=j.getJSONArray("sources").strings(),
            contacts=j.getBoolean("contacts"),timed=j.getBoolean("timed"),named=named,
            unknown=threshold("unknown",120,defaults.unknown),recorder=threshold("recorder",0,defaults.recorder),
            blockedIds=j.getJSONArray("ids").strings(),blockedNumbers=j.getJSONArray("numbers").strings(),
            blockedNames=j.getJSONArray("names").strings(),
            matched=if(!legacy)j.getInt("matched") else if(named<0)-1 else defaults.matched)
    }
    internal fun encode(v:SyncConfig)=JSONObject().put("g",v.generation).put("on",v.enabled).put("rev",v.revision)
        .put("folders",JSONArray(v.folders.map{JSONObject().put("id",it.id).put("kind",it.kind).put("uri",it.uri).put("at",it.addedAt)}))
        .put("sheets",v.sheets).put("wifi",v.wifi).put("sources",JSONArray(v.sources)).put("contacts",v.contacts)
        .put("timed",v.timed).put("matched",v.matched).put("named",v.named).put("unknown",v.unknown).put("recorder",v.recorder)
        .put("ids",JSONArray(v.blockedIds)).put("numbers",JSONArray(v.blockedNumbers)).put("names",JSONArray(v.blockedNames)).toString()

    fun config(context:Context):SyncConfig {
        val p=prefs(context)
        val g=p.getLong("generation",0)
        return p.getString(KEY,null)?.let{runCatching{decode(it,g)}.getOrNull()} ?: SyncConfig(generation=g)
    }
    @Synchronized fun save(c:Context,value:SyncConfig):SyncConfig = OperationGate.shared {
        val old=config(c)
        check(old.generation==value.generation && old.revision==value.revision)
        val fresh=value.enabled && !old.enabled
        val now=System.currentTimeMillis()
        val next=value.copy(revision=old.revision+1,folders=if(fresh)value.folders.map{it.copy(addedAt=now)} else value.folders)
        check(prefs(c).edit().putString(KEY,encode(next)).commit())
        old.folders.filter{f->next.folders.none{it.uri==f.uri}}.forEach { release(c,it.uri) }
        next
    }
    private fun release(c:Context,uri:String) {
        runCatching { c.contentResolver.releasePersistableUriPermission(Uri.parse(uri),Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    fun reset(c:Context) {
        config(c).folders.forEach{release(c,it.uri)}
        check(prefs(c).edit().remove(KEY).commit())
        LocalStore.get(c).maintenance().removeOperationalRange("phone-scan-v1:","phone-scan-v1;")
    }
    fun active(context:Context,config:SyncConfig,folder:SyncFolder)=config.enabled && folder in config.folders &&
        this.config(context)==config && !OperationGate.busy && granted(context,folder)
    fun ready(context:Context,config:SyncConfig,folder:SyncFolder)=active(context,config,folder) && cloud(context)
    fun sheetsEnabled(c:Context)=runCatching{cn.anran.aiassistant.direct.sheets.SheetsAccess(c).usable()!=null}.getOrDefault(false)
    fun cloud(c:Context)=prefs(c).run { getBoolean("cloud_storage",false) && getBoolean("cloud_asr",false) }
    fun granted(c:Context,f:SyncFolder)=runCatching {
        c.contentResolver.persistedUriPermissions.any{it.isReadPermission && it.uri.toString()==f.uri}
    }.getOrDefault(false)
    fun valid(context:Context,stamp:PhoneStamp):Boolean {
        val cfg=config(context)
        return cfg.enabled && cfg.generation==stamp.generation && cfg.revision==stamp.revision && stamp.source in cfg.sources &&
            cfg.folders.any{it.id==stamp.folder && granted(context,it)} && cloud(context)
    }
    private fun onWifi(c:Context)=runCatching{
        val cm=c.getSystemService(ConnectivityManager::class.java)
        cm?.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)==true
    }.getOrDefault(false)

    // Every HTTP request re-evaluates eligibility. Per-buffer checks must not query Room or contacts.
    fun chunkGuard(c:Context,store:LocalStore,logical:String):()->String? {
        val raw=store.maintenance().value(SessionInfo.key(logical))
        val info=raw?.let{JSONObject(it)}
        if(info?.optBoolean("autoSync")!=true)return {null}
        val original=prefs(c).getString(KEY,null)
        val cfg=config(c)
        val folder=cfg.folders.find{it.id==info.optString("syncFolder")}
        val hadContacts=c.checkSelfPermission(Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED
        return {
            when{
                folder==null || prefs(c).getString(KEY,null)!=original || !granted(c,folder) ||
                    cfg.contacts && hadContacts && c.checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED -> "PHONE_PAUSED"
                cfg.wifi && !onWifi(c) -> "PHONE_WIFI"
                else -> null
            }
        }
    }

    fun block(context:Context,store:LocalStore,recordingId:String):String? {
        val r=store.recordings().find(recordingId) ?: return "PHONE_PAUSED"
        if(r.endReason!="IMPORTED_AUDIO")return null
        return blocked(context,store,r.logicalId.ifBlank{r.id})
    }
    fun blocked(c:Context,store:LocalStore,logical:String,publishing:Boolean=false):String? =
        when(hold(c,store,logical,publishing)){
            null -> null
            PhoneHold.WIFI -> "PHONE_WIFI"
            else -> "PHONE_PAUSED"
        }

    fun hold(c:Context,store:LocalStore,logical:String,publishing:Boolean):PhoneHold? {
        val raw=store.maintenance().value(SessionInfo.key(logical)) ?: return null
        val info=runCatching{JSONObject(raw)}.getOrNull() ?: return PhoneHold.INVALID
        if(!info.optBoolean("autoSync"))return null
        val cfg=config(c)
        accessHold(info,cfg,publishing)?.let{return it}
        if(!cloud(c))return PhoneHold.CLOUD
        val folder=cfg.folders.singleOrNull{it.id==info.optString("syncFolder")} ?: return PhoneHold.FOLDER
        if(!granted(c,folder))return PhoneHold.FOLDER_PERMISSION
        if(cfg.wifi && !onWifi(c))return PhoneHold.WIFI
        val ms=store.business().conversationSegmentsNow(logical).sumOf{it.samples}/16
        val decision=classify(c,cfg,folder,info.optString("name"),ms,info.optString("mediaOrigin"),false)
        if(cfg!=config(c))return PhoneHold.CHANGED
        return decisionHold(decision,publishing)
    }

    // Only the numeric minimum is an intake filter. Re-check explicit denials on every publication,
    // including edits to a previously published conversation. Never relax audio or analysis dispatch.
    internal fun decisionHold(decision:SyncDecision,publishing:Boolean):PhoneHold? = when {
        decision.status=="OK" -> null
        decision.status!="FILTERED" -> PhoneHold.REVIEW
        else -> when(decision.restriction) {
            CallRestriction.DURATION -> if(publishing && decision.source in setOf("PHONE","WECHAT","QQ","OTHER"))
                null else PhoneHold.DURATION
            CallRestriction.SOURCE -> PhoneHold.SOURCE
            CallRestriction.CONTACT -> PhoneHold.CONTACT
            CallRestriction.CATEGORY -> PhoneHold.CATEGORY
            null -> PhoneHold.REVIEW
        }
    }
    internal fun accessHold(info:JSONObject,cfg:SyncConfig,publishing:Boolean):PhoneHold?=when{
        !cfg.enabled -> PhoneHold.DISABLED
        cfg.generation!=info.optLong("syncGeneration",-1) -> PhoneHold.GENERATION
        info.optString("mediaOrigin") !in cfg.sources -> PhoneHold.SOURCE
        publishing && (!info.optBoolean("syncSheets") || (!info.optBoolean("syncHistory") && !cfg.sheets)) -> PhoneHold.SHEETS_SCOPE
        else -> null
    }
    fun permits(info:JSONObject,cfg:SyncConfig,publishing:Boolean)=accessHold(info,cfg,publishing)==null

    private fun lookup(c:Context,number:String):Boolean? {
        if(c.checkSelfPermission(Manifest.permission.READ_CONTACTS)!=PackageManager.PERMISSION_GRANTED)return null
        return runCatching {
            val uri=Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI,Uri.encode(number))
            c.contentResolver.query(uri,arrayOf(PhoneLookup._ID,PhoneLookup.NUMBER,PhoneLookup.DISPLAY_NAME),null,null,null)?.use{ rows->
                val ids=mutableSetOf<Long>()
                while(rows.moveToNext()){
                    if(CallRules.phone(rows.getString(1).orEmpty())==number && CallRules.named(rows.getString(2).orEmpty()))ids+=rows.getLong(0)
                }
                when(ids.size){0->false;1->true;else->null}
            }
        }.getOrNull()
    }
    fun classify(context:Context,config:SyncConfig,folder:SyncFolder,name:String,durationMs:Long,
                 explicitSource:String?=null,withRoster:Boolean=true):SyncDecision {
        if(explicitSource=="RECORDER" || explicitSource==null && folder.kind=="RECORDER")
            return CallRules.decide(config,folder.kind,name,durationMs,emptyList(),explicitSource)
        val store=LocalStore.get(context)
        val phones=store.openHelper.readableDatabase.query("SELECT personId,phone FROM person_details WHERE phone IS NOT NULL").use{r->
            buildMap{while(r.moveToNext())put(r.getString(0),CallRules.phone(r.getString(1)))}
        }
        val all=store.voices().allPeople()
        val people=all.filter{!it.deleted && it.mergedInto==null}.map{
            CallPerson(it.id,CallRules.norm(it.name),it.aliases.lines().map(CallRules::norm).filter(String::isNotBlank),phones[it.id])
        }
        val parents=cn.anran.aiassistant.direct.domain.PersonRepository.parents(all)
        val excluded=config.blockedIds.map{cn.anran.aiassistant.direct.domain.PersonGraph.resolve(it,parents)}.toSet()
        val decision=CallRules.decide(config.copy(blockedIds=config.blockedIds+excluded),folder.kind,name,durationMs,people,explicitSource){lookup(context,it)}
        if(!withRoster || decision.status!="OK" || decision.people.isEmpty())return decision
        val selected=SessionParticipants.selected(context,decision.people)
        val roster=VoiceIdentity.roster(context,reportStatus=false,participants=selected).map{it.personId}.toSet()
        return decision.copy(people=decision.people.intersect(roster)-listOfNotNull(SessionParticipants.self(context)).toSet())
    }
}
