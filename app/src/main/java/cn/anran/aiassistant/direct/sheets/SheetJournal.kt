package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.phonesync.PhoneHold
import org.json.JSONArray
import org.json.JSONObject

internal enum class SheetStage {
    QUEUE, SOURCE, LOCK, RECEIPT, PREPARE, RECOVER_VERSION, RECOVER_PARTS,
    PREFLIGHT, INITIALIZE, PUBLISH, SAVE_RECEIPT, COMPLETE, LIBRARY, PROBE
}

internal enum class SheetOutcome {
    STARTED, VERIFIED, NO_CHANGE, WAIT_CAPTURE, WAIT_TRANSCRIPT, WAIT_MINUTES, OUTSIDE_SCOPE,
    PHONE_PAUSED, WIFI_ONLY, BUSY, PAUSED, DEFERRED, RETRY, STOPPED, SKIPPED, QUOTA_HOLD,
    REJECTED, MAINTENANCE, INTERRUPTED, FAILURE, TIMED_OUT, NO_TRANSCRIPT
}

/** Only numeric fields and enums survive either boundary, even if stored data is damaged. */
internal object SheetJournal {
    private val numbers = setOf("started_at","at","attempt","wait_ms","next_allowed_at","parts_verified",
        "parts_total","http","elapsed_ms","retry_after_seconds","dropped_events","older_attempts","version")
    private val flags = setOf("manual","tls_retry","has_receipt","write_pending","version_verified","quota")
    private val enums = mapOf(
        "phone_hold" to PhoneHold.entries.map { it.name }.toSet(),
        "stage" to SheetStage.entries.map { it.name }.toSet(),
        "result" to SheetOutcome.entries.map { it.name }.toSet(),
        "op" to SheetWireOperation.entries.map { it.name }.toSet(),
        "status" to SheetWireStatus.entries.map { it.name }.toSet(),
        "error" to SheetFailureCode.entries.map { it.name }.toSet()
    )
    private fun clean(row: JSONObject) = JSONObject().apply {
        for (key in row.keys()) {
            val v = row.opt(key)
            when {
                key in numbers && v is Number -> put(key, v.toLong().coerceAtLeast(0))
                key in flags && v is Boolean -> put(key, v)
                v is String && enums[key]?.contains(v)==true -> put(key,v)
            }
        }
    }
    private fun sanitized(entry: JSONObject) = clean(entry).apply {
        val items = entry.optJSONArray("events")
        if (items!=null) put("events", JSONArray().also { list ->
            for (i in 0 until minOf(items.length(),MAX_EVENTS)) items.optJSONObject(i)?.let { list.put(clean(it)) }
        })
    }
    const val MAX_EVENTS = 20
    private const val ATTEMPTS = 4
    fun read(raw:String?):JSONArray {
        val result=JSONArray()
        if (raw==null) return result
        return runCatching {
            val rows=JSONArray(raw)
            for (i in 0 until minOf(rows.length(),ATTEMPTS)) rows.optJSONObject(i)?.let{result.put(sanitized(it))}
            result
        }.getOrDefault(JSONArray())
    }
    fun key(g:Long,revision:String,logical:String)="sheets-outbox:$g:$revision:trace:$logical"
    fun append(raw:String?,row:JSONObject,replaceStart:Boolean):String {
        val old=read(raw)
        val out=JSONArray()
        val last=old.optJSONObject(old.length()-1)
        val count=if (replaceStart && last?.optString("result")=="STARTED" &&
            last.optLong("started_at")==row.optLong("started_at")) old.length()-1 else old.length()
        for(i in maxOf(0,count-ATTEMPTS+1) until count) out.put(old.get(i))
        val omitted=(last?.optLong("older_attempts") ?: 0).coerceIn(0L,Int.MAX_VALUE.toLong()) +
            if(count>=ATTEMPTS)1 else 0
        return out.put(sanitized(row).put("older_attempts",omitted)).toString()
    }
}

/** One upload attempt, independent of the success receipt. No credentials, URLs, payloads or exception messages. */
internal class SheetAttempt(attempt:Int,manual:Boolean) {
    var stage=SheetStage.QUEUE
    private val row=JSONObject().put("started_at",System.currentTimeMillis()).put("attempt",attempt)
        .put("manual",manual).put("version",1)
    private val events=mutableListOf<JSONObject>()
    private var dropped=0
    private var save:((String)->Unit)?=null
    private var previous:String?=null
    private var first=true

    fun attach(store:LocalStore,generation:Long,revision:String,logical:String,valid:()->Boolean) {
        runCatching {
            val meta=store.maintenance()
            val id=SheetJournal.key(generation,revision,logical)
            previous=meta.value(id)
            save={ value ->
                // Serialize against removal. Never recreate a queue entry or use the trace to decide a retry.
                cn.anran.aiassistant.direct.maintenance.OperationGate.tryShared { synchronized(SheetsAccess.mutations) {
                    if(valid() && store.business().hasGroup(logical)>0)meta.put(LocalMeta(id,value))
                }}
            }
            record(SheetOutcome.STARTED)
        }
    }
    // Persist a boundary before a potentially long remote operation. An unfinished attempt is
    // evidence of the last observed stage only, never a reason to repeat the write.
    fun checkpoint(next:SheetStage) {
        stage=next
        if(save!=null)record(SheetOutcome.STARTED)
    }
    fun waitMillis(elapsed:Long){row.put("wait_ms",elapsed)}
    fun phoneHold(reason:PhoneHold) { row.put("phone_hold",reason.name) }
    fun receipt(present:Boolean,pending:Boolean,verified:Boolean){
        row.put("has_receipt",present).put("write_pending",pending).put("version_verified",verified)
    }
    fun progress(done:Int,total:Int){row.put("parts_verified",done).put("parts_total",total)}
    fun network(event:SheetWireEvent) {
        val item=JSONObject().put("at",System.currentTimeMillis()).put("stage",stage.name)
            .put("op",event.operation.name).put("status",event.status.name)
            .put("error",event.code).put("http",event.http).put("quota",event.quota)
            .put("elapsed_ms",event.elapsedMs).put("tls_retry",event.tlsRetry)
            .put("retry_after_seconds",event.retryAfterSeconds)
        if(events.size==SheetJournal.MAX_EVENTS){
            val i=events.indexOfFirst{it.optString("status")=="OK"}
            events.removeAt(if(i<0)0 else i)
            dropped++
        }
        events.add(item)
    }
    fun record(outcome:SheetOutcome,error:Throwable?=null,due:Long=0) {
        runCatching {
            row.put("at",System.currentTimeMillis()).put("result",outcome.name).put("stage",stage.name)
                .put("events",JSONArray(events)).put("dropped_events",dropped)
            if(error!=null)row.put("error",sheetFailureCode(error))
            if(due>0)row.put("next_allowed_at",due)
            val value=SheetJournal.append(previous,row,!first)
            save?.invoke(value)
            first=false
            previous=value
        }
    }
    fun standalone(outcome:SheetOutcome,error:Throwable?=null):String {
        record(outcome,error)
        return previous ?: "[]"
    }
}
