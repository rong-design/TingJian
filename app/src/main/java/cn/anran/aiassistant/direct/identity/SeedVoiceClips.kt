package cn.anran.aiassistant.direct.identity

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.anran.aiassistant.direct.capture.LocalPlayback
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.maintenance.BackupPolicy
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Base64
import java.util.UUID

/** APK assets are immutable. Join to surviving registration rows, never recreate a deleted row.
 * A restored clip is a separate local-only record; it cannot become a registration or an upload.
 */
internal object SeedVoiceClips {
    private const val INDEX="cloudtest-voice.json"
    private const val PART=96*1024
    private val changes=MutableStateFlow(0L)
    val revision:StateFlow<Long> get()=changes
    private fun generations(app:Context)=app.getSharedPreferences("settings",0).getLong("generation",0L)
    private fun restoredKey(g:Long,id:String)="preset-clip:$g:$id"
    private fun audioKey(g:Long,id:String)="preset-wave:$g:$id:"
    private data class Entry(val clip:SeedClip,val restored:Boolean)
    private fun catalog(app:Context):List<SeedClip> {
        val stream=try { app.assets.open(INDEX) } catch(_:FileNotFoundException){ return emptyList() }
        return stream.bufferedReader().use { SeedClip.index(it.readText()) }
    }

    private fun restored(store:LocalStore,g:Long):List<SeedClip> {
        val dao=store.maintenance()
        val prefix=restoredKey(g,"")
        val keys=dao.operationalKeys(prefix,prefix.dropLast(1)+";",prefix)
        require(keys.size<=66)
        return if(keys.isEmpty())emptyList() else dao.values(keys).map {
            val clip=SeedClip.parse(JSONObject(it.value))
            require(it.id==restoredKey(g,clip.id))
            clip
        }
    }

    private fun usable(store:LocalStore,g:Long,entry:Entry,owner:Person?):Boolean {
        val c=entry.clip
        if(owner==null || owner.id!=c.person || owner.deleted || store.voices().sample(c.id)!=null)return false
        if(entry.restored){
            // Restore intentionally disables cloud consent. A local preview does not grant it.
            val row=store.maintenance().value(restoredKey(g,c.id)) ?: return false
            return SeedClip.parse(JSONObject(row))==c
        }
        if(owner.revokedAt!=null || owner.consentAt!=c.consentAt || owner.consentVersion!=c.version)return false
        val row=store.maintenance().value(CloudTestSeed.key(c.id)) ?: return false
        return c.matches(JSONObject(row),g)
    }

    private fun entries(app:Context,store:LocalStore,g:Long,ids:Set<String>?):List<Entry> {
        check(generations(app)==g)
        val people=store.voices().allPeople().associateBy { it.id }
        val local=restored(store,g)
        // No asset dependency after restore, including when using an APK without presets.
        val bundled=if(store.maintenance().value("cloudtest-seed-v1")=="1")catalog(app) else emptyList()
        val migrated=store.maintenance().value("cloudtest-seed-v1")=="1"
        val localIds=local.mapTo(hashSetOf()){it.id}
        val clips=(local.map { Entry(it,!migrated) }+bundled.filterNot{it.id in localIds}.map { Entry(it,false) }).filter { entry ->
            val person=entry.clip.person
            (ids==null || person in ids) && usable(store,g,entry,people[person])
        }
        check(clips.distinctBy{it.clip.id}.size==clips.size && clips.size<=66)
        check(generations(app)==g)
        return clips
    }

    fun list(context:Context,store:LocalStore,generation:Long,memberIds:Set<String>):List<VoiceSample> =
        OperationGate.shared {
            entries(context,store,generation,memberIds).map { it.clip.asSample(generation,it.restored) }
        }

    private fun resolve(app:Context,store:LocalStore,sample:VoiceSample):Entry =
        entries(app,store,sample.generation,setOf(sample.personId)).single {
            it.clip.asSample(sample.generation,it.restored)==sample
        }

    private fun checked(input:InputStream,clip:SeedClip):ByteArray=input.use { stream ->
        val bytes=ByteArray(clip.size)
        try{
            java.io.DataInputStream(stream).readFully(bytes)
            require(stream.read()==-1)
            clip.checkAudio(bytes)
            bytes
        }catch(t:Throwable){bytes.fill(0);throw t}
    }

    private fun read(app:Context,store:LocalStore,g:Long,e:Entry):ByteArray {
        val c=e.clip
        if(!e.restored && store.maintenance().value(restoredKey(g,c.id))==null)return checked(app.assets.open("cloudtest-voice/"+c.id+".wav"),c)
        val bytes=ByteArray(c.size)
        try{
            val prefix=audioKey(g,c.id)
            for(offset in bytes.indices step PART){
                val raw=checkNotNull(store.maintenance().value(prefix+(offset/PART)))
                val part=Base64.getDecoder().decode(raw)
                try{
                    require(part.size==minOf(PART,bytes.size-offset))
                    part.copyInto(bytes,offset)
                }finally{part.fill(0)}
            }
            c.checkAudio(bytes)
            return bytes
        }catch(t:Throwable){bytes.fill(0);throw t}
    }

    fun audition(context:Context,sample:VoiceSample):File=OperationGate.shared {
        val store=LocalStore.get(context)
        val entry=resolve(context,store,sample)
        val clip=read(context,store,sample.generation,entry)
        val target=File(context.cacheDir,"voice-audition/"+sample.id+"-"+UUID.randomUUID()+".wav")
        try{
            store.runInTransaction {
                check(generations(context)==sample.generation &&
                    usable(store,sample.generation,entry,store.voices().person(sample.personId)))
                target.parentFile!!.mkdirs()
                Files.newOutputStream(target.toPath(),java.nio.file.StandardOpenOption.CREATE_NEW).use{it.write(clip)}
            }
            target
        }catch(error:Throwable){target.delete();throw error}
        finally{clip.fill(0)}
    }

    private fun forget(store:LocalStore,g:Long,id:String,restored:Boolean) {
        val meta=store.maintenance()
        if(!restored)meta.remove(CloudTestSeed.key(id))
        if(meta.value(restoredKey(g,id))!=null){
            meta.remove(restoredKey(g,id))
            val prefix=audioKey(g,id)
            meta.removeOperationalRange(prefix,prefix.dropLast(1)+";")
        }
    }

    // The previous APK is the only original source after an in-place upgrade.
    // Authenticate its entire byte stream before opening any ZIP entries.
    private fun staging(app:Context)=File(app.cacheDir,"legacy-audio-import")

    fun discardInterruptedImports(app:Context) {
        val directory=staging(app)
        if(!Files.isDirectory(directory.toPath(),LinkOption.NOFOLLOW_LINKS))return
        directory.listFiles()?.filter { it.name.startsWith("audio-source-") && it.name.endsWith(".tmp") }
            ?.forEach { if(Files.isRegularFile(it.toPath(),LinkOption.NOFOLLOW_LINKS))it.delete() }
    }

    internal data class Missing(val generation:Long,val id:String,val owner:String,val snapshot:String)

    fun missing(app:Context,store:LocalStore,g:Long,owners:Set<String>?=null):List<Missing>{
        val active=CloudTestSeed.registrations(store,g)
        if(active.isEmpty())return emptyList()
        val people=store.voices().allPeople().associateBy{it.id}
        val saved=entries(app,store,g,owners).mapTo(hashSetOf()){it.clip.id}
        return active.mapNotNull { row ->
            val p=people[row.optString("personId")] ?: return@mapNotNull null
            val id=row.getString("sampleId")
            if((owners==null||p.id in owners) && !p.deleted && p.revokedAt==null &&
                p.consentAt==row.optLong("consentAt") && p.consentVersion==row.optInt("consentVersion") &&
                id !in saved && store.voices().sample(id)==null) Missing(g,id,p.id,row.toString()) else null
        }
    }

    fun missingCount(app:Context,store:LocalStore,g:Long)=missing(app,store,g).size

    fun disable(app:Context,registration:Missing)=OperationGate.shared {
        val store=LocalStore.get(app)
        val g=registration.generation
        val change:()->Unit={
            store.runInTransaction {
                check(generations(app)==g && registration in missing(app,store,g,setOf(registration.owner)))
                forget(store,g,registration.id,false)
            }
        }
        if(!DirectSpeech.get(app).removeIdlePreset(change))throw RemovalBusy()
        CloudTestSeed.refreshLocal(store,g)
        cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(app)
        changes.update { it+1 }
    }

    private val loading=MutableStateFlow(false)
    val importing:StateFlow<Boolean> get()=loading
    fun importPrevious(context:Context,input:InputStream,g:Long):Int {
        check(loading.compareAndSet(false,true))
        return try { importChecked(context,input,g) } finally { loading.value=false }
    }

    private fun importChecked(context:Context,input:InputStream,g:Long):Int {
        val app=context.applicationContext
        val folder=staging(app)
        folder.mkdirs()
        check(Files.isDirectory(folder.toPath(), LinkOption.NOFOLLOW_LINKS))
        val path=File.createTempFile("audio-source-",".tmp",folder)
        try{
            val digest=java.security.MessageDigest.getInstance("SHA-256")
            val buffer=ByteArray(65536)
            var size=0L
            path.outputStream().use { out->
                while(true){
                    val count=input.read(buffer)
                    if(count<0)break
                    size+=count
                    require(count>0 && size<=287886149L)
                    digest.update(buffer,0,count)
                    out.write(buffer,0,count)
                }
            }
            val hash=digest.digest().joinToString(""){"%02x".format(it)}
            require(hash in setOf(
                "adc35b42c98c4e06b7f7989c557fa966c342935ff98695d9c7df933c2dc9edd6",
                "e1af3374d1e32c00870a211b3c67e61e238a15302a6c9ac918317ec413671556"))
            return OperationGate.shared{
                val store=LocalStore.get(app)
                check(generations(app)==g && store.maintenance().value("cloudtest-seed-v1")=="1")
                java.util.zip.ZipFile(path).use { zip->
                    val clips=zip.getInputStream(zip.getEntry("assets/"+INDEX)).bufferedReader().use{SeedClip.index(it.readText())}
                    var added=0
                    for(clip in clips){
                        val meta=store.maintenance()
                        val key=restoredKey(g,clip.id)
                        if(meta.value(key)!=null)continue
                        val bytes=checked(zip.getInputStream(zip.getEntry("assets/cloudtest-voice/"+clip.id+".wav")),clip)
                        try{
                            store.runInTransaction {
                                check(generations(app)==g)
                                if(meta.value(key)!=null || !usable(store,g,Entry(clip,false),store.voices().person(clip.person)))return@runInTransaction
                                for(offset in bytes.indices step PART){
                                    val block=bytes.copyOfRange(offset,minOf(bytes.size,offset+PART))
                                    val encoded=Base64.getEncoder().encodeToString(block)
                                    block.fill(0)
                                    meta.put(cn.anran.aiassistant.direct.data.LocalMeta(audioKey(g,clip.id)+(offset/PART),encoded))
                                }
                                meta.put(cn.anran.aiassistant.direct.data.LocalMeta(key,clip.json().toString()))
                                added++
                            }
                        }finally{bytes.fill(0)}
                    }
                    added
                }
            }
        }finally{path.delete();changes.update { it+1 }}
    }

    class RemovalBusy:IllegalStateException()
    fun remove(context:Context,sample:VoiceSample)=OperationGate.shared {
        val store=LocalStore.get(context)
        val entry=resolve(context,store,sample)
        val removeRow:()->Unit={
            store.runInTransaction {
                check(generations(context)==sample.generation &&
                    usable(store,sample.generation,entry,store.voices().person(sample.personId)))
                forget(store,sample.generation,sample.id,entry.restored)
            }
        }
        if(entry.restored)removeRow() else {
            if(!DirectSpeech.get(context).removeIdlePreset(removeRow))throw RemovalBusy()
            CloudTestSeed.refreshLocal(store,sample.generation)
            cn.anran.aiassistant.direct.domain.PersonContextRepository.changed(context)
        }
        LocalPlayback.interrupt()
        VoiceIdentity.clearAuditions(context,sample.id)
        changes.update { it+1 }
    }

    /** Called from the owning person's revoke transaction. No provider delete operation is created. */
    fun revoke(app:Context,store:LocalStore,g:Long,people:Set<String>){
        val registered=CloudTestSeed.registrations(store,g).filter { it.optString("personId") in people }
        val saved=restored(store,g).filter { it.person in people }
        registered.forEach {
            val id=it.getString("sampleId")
            forget(store,g,id,false)
            VoiceIdentity.clearAuditions(app,id)
        }
        saved.forEach {
            forget(store,g,it.id,true)
            VoiceIdentity.clearAuditions(app,it.id)
        }
        if(registered.isNotEmpty() || saved.isNotEmpty())changes.update { it+1 }
    }

    fun export(app:Context,store:LocalStore,generation:Long,folder:File,add:(String,File)->Unit) {
        val available=entries(app,store,generation,null)
        if(available.isEmpty())return
        val index=BackupPolicy.PRESET_INDEX
        val target=BackupPolicy.child(folder,index)
        target.writeText(SeedClip.portable(available.map{it.clip},generation))
        add(index,target)
        for(entry in available){
            val name=BackupPolicy.PRESET_PREFIX+entry.clip.id+".wav"
            val output=BackupPolicy.child(folder,name)
            output.parentFile!!.mkdirs()
            val wav=read(app,store,generation,entry)
            try{output.writeBytes(wav)}finally{wav.fill(0)}
            add(name,output)
        }
    }

    /** Staging and commit run inside the existing verified restore transactions. The local
     * chunk size stays well below CursorWindow limits, including when a clip exceeds 1 MiB. */
    fun stage(database:SQLiteDatabase,folder:File,names:Set<String>,origin:Long,generation:Long,cancelled:()->Boolean){
        val waves=names.filter { it.startsWith(BackupPolicy.PRESET_PREFIX) }.toSet()
        val index=BackupPolicy.PRESET_INDEX
        if(index !in names){require(waves.isEmpty());return}
        require(generation>=0 && origin>=0)
        val manifest=BackupPolicy.child(folder,index)
        require(manifest.length() in 1L..262144L)
        val clips=SeedClip.index(manifest.readText(),origin)
        require(waves==clips.map { BackupPolicy.PRESET_PREFIX+it.id+".wav" }.toSet())
        database.execSQL("CREATE TABLE seed_voice_restore (id TEXT NOT NULL PRIMARY KEY,value TEXT NOT NULL)")
        fun insert(id:String,value:String){
            database.execSQL("INSERT INTO seed_voice_restore(id,value) VALUES(?,?)",arrayOf(id,value))
        }
        for(c in clips){
            if(cancelled())throw java.util.concurrent.CancellationException()
            database.rawQuery("SELECT 1 FROM people WHERE id=? AND deleted=0 AND NOT EXISTS "+
                "(SELECT 1 FROM voice_samples WHERE id=?)",arrayOf(c.person,c.id)).use { require(it.moveToFirst()) }
            val file=BackupPolicy.child(folder,BackupPolicy.PRESET_PREFIX+c.id+".wav")
            require(file.length()==c.size.toLong() && Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))
            val bytes=checked(file.inputStream(),c)
            try{
                insert(restoredKey(generation,c.id),c.json().toString())
                for(offset in bytes.indices step PART){
                    val part=bytes.copyOfRange(offset,minOf(offset+PART,bytes.size))
                    try{insert(audioKey(generation,c.id)+(offset/PART),Base64.getEncoder().encodeToString(part))}
                    finally{part.fill(0)}
                }
            }finally{bytes.fill(0)}
        }
    }

    fun commit(source:SQLiteDatabase,destination:SupportSQLiteDatabase,generation:Long){
        // Restore into an empty store can inherit an old installation marker, never cloud consent.
        destination.execSQL("DELETE FROM local_meta WHERE id='cloudtest-seed-v1'")
        source.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='seed_voice_restore'",null)
            .use{if(!it.moveToFirst())return}
        val keys=Regex("(?:preset-clip:$generation:[a-f0-9-]{36}|preset-wave:$generation:[a-f0-9-]{36}:[0-9])")
        source.rawQuery("SELECT id,value FROM seed_voice_restore ORDER BY id",null).use { cursor ->
            while(cursor.moveToNext()){
                val key=cursor.getString(0)
                require(keys.matches(key))
                destination.execSQL("INSERT INTO local_meta(id,value) VALUES(?,?)",arrayOf(key,cursor.getString(1)))
            }
        }
    }
}
