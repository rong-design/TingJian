package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.capture.WaveHeader
import cn.anran.aiassistant.direct.cloud.VoiceJobs
import cn.anran.aiassistant.direct.cloud.personVocabularyTransaction
import cn.anran.aiassistant.direct.data.*
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred

/** Only one pending, app-local request. Permission callbacks cannot reopen an abandoned draft. */
internal class LocalVoiceCapture(val person:Person,val generation:Long) {
    val id = UUID.randomUUID().toString()
    val epoch = OperationGate.epoch.get()
    val result = CompletableDeferred<Pair<File,Long>>()
    val action get() = "ENROLL:preview:$id"
    private var sealed:File?=null
    @Synchronized fun deliver(file:File,samples:Long):Boolean {
        sealed=file
        return result.complete(file to samples)
    }
    fun valid(context:Context) = epoch==OperationGate.epoch.get() && !OperationGate.busy &&
        context.getSharedPreferences("settings",0).getLong("generation",0)==generation && result.isActive
    fun cancel() {
        synchronized(Companion){ if(pending===this) pending=null }
        synchronized(this){
            result.cancel()
            sealed?.delete()
            sealed=null
        }
    }
    companion object {
        private var pending:LocalVoiceCapture?=null
        @Synchronized fun open(person:Person,generation:Long):LocalVoiceCapture {
            pending?.cancel()
            return LocalVoiceCapture(person,generation).also{pending=it}
        }
        @Synchronized fun take(action:String):LocalVoiceCapture? =
            pending?.takeIf{it.action==action}?.also{pending=null}
    }
}

internal fun sampleWindow(start:String,end:String,total:Long):VoiceWindow? {
    val left=start.toDoubleOrNull() ?: return null
    val right=end.toDoubleOrNull() ?: return null
    if(!left.isFinite()||!right.isFinite()||left<0||right<=left||right>total/16000.0) return null
    val from=(left*16000).toLong()
    val to=(right*16000).toLong()
    return if(from>=0 && to<=total && to-from in 80000L..480000L) VoiceWindow(from,to) else null
}

internal fun readVoiceWindow(file:File,samples:Long,window:VoiceWindow):ByteArray {
    require(window.start>=0 && window.end<=samples && window.end-window.start in 80000L..480000L)
    return RandomAccessFile(file,"r").use { input ->
        require(input.length()==44+samples*2 && ByteArray(44).also(input::readFully).contentEquals(WaveHeader.bytes(samples*2)))
        input.seek(44+window.start*2)
        ByteArray(((window.end-window.start)*2).toInt()).also(input::readFully)
    }
}

/** Keep the reviewed interval only. Original history is re-read and checked when committing. */
internal class VoiceDraft(
    val person:Person, val generation:Long, val pcm:ByteArray, val source:Recording?=null,
    val start:Long=0, val live:Boolean=false,
) {
    val id=UUID.randomUUID().toString()
    private val epoch=OperationGate.epoch.get()
    val length=pcm.size/2L
    val quality=VoiceQualityPolicy.inspect(pcm)
    fun valid(context:Context,store:LocalStore):Boolean =
        context.getSharedPreferences("settings",0).getLong("generation",0)==generation &&
        epoch==OperationGate.epoch.get() && store.voices().person(person.id)==person &&
        !person.deleted && person.mergedInto==null && (source==null||store.recordings().find(source.id)==source)

    private fun write(target:File) {
        target.parentFile!!.mkdirs()
        check(target.createNewFile())
        try {
            RandomAccessFile(target,"rw").use { out ->
                out.write(WaveHeader.bytes(pcm.size.toLong()))
                out.write(pcm)
                out.fd.sync()
            }
        } catch(e:Throwable){target.delete();throw e}
    }

    fun audition(context:Context):File=OperationGate.shared {
        check(valid(context,LocalStore.get(context))&&VoiceQualityPolicy.inspect(pcm).pcmHash==quality.pcmHash)
        File(context.cacheDir,"voice-audition/$id-${UUID.randomUUID()}.wav").also(::write)
    }

    fun register(context:Context)=OperationGate.shared {
        val store=LocalStore.get(context)
        val dao=store.voices()
        check(valid(context,store)&&quality.eligible)
        if(source!=null){
            val current=VoiceIdentity.readPcm(context,source,start,start+length)
            try{check(current.contentEquals(pcm))}finally{current.fill(0)}
        }
        val now=System.currentTimeMillis()
        val recordingId=UUID.randomUUID().toString()
        val file=File(context.filesDir,"audio/$recordingId.wav")
        val row=source?:Recording(recordingId,now-length/16,now,file.absolutePath,length,
            endReason=if(live)"VOICE_SAMPLE_LIVE" else "VOICE_SAMPLE_FILE",logicalId=recordingId)
        var owned=false
        try {
            if(source==null){
                check(start==0L && context.filesDir.usableSpace>32L*1024*1024)
                write(file)
                owned=true
            }
            store.personVocabularyTransaction {
                check(valid(context,store) && VoiceQualityPolicy.inspect(pcm).pcmHash==quality.pcmHash)
                check(dao.duplicate(quality.pcmHash).isEmpty())
                if(source==null)store.recordings().insert(row)
                val owner=if(person.consentAt==null||person.revokedAt!=null)
                    VoiceIdentity.grantInTransaction(store,person,now) else person
                val sample=VoiceSample(id,owner.id,row.id,start,start+length,"aid_"+id.replace("-",""),generation,
                    owner.consentVersion,requireNotNull(owner.consentAt),quality=VoiceIdentity.qualityJson(quality).toString(),pcmHash=quality.pcmHash)
                dao.add(sample)
                VoiceIdentity.approveInTransaction(context,store,id)
            }
            owned=false
        } finally {
            if(owned && store.recordings().find(recordingId)==null)file.delete()
        }
        if(person.consentAt==null||person.revokedAt!=null)runCatching{PersonContextRepository.changed(context)}
        runCatching{VoiceJobs.schedule(context)}.isSuccess
    }
}
