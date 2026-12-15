package cn.anran.aiassistant.direct.maintenance

import android.content.Context
import cn.anran.aiassistant.direct.data.LocalStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/** Logical sizes in the app's private directory. Never traverse selected SAF trees or follow links. */
internal object StorageUsage {
    data class Breakdown(
        val bytes: Long, val originals: Long, val voices: Long, val transcripts: Long,
        val summaries: Long, val remaining: Long, val partial: Boolean,
    )

    internal data class Database(val voice:Long, val text:Long, val analysis:Long)

    // Estimate only selected SQLite payloads. Return aggregate byte counts, never load text/avatars in Kotlin.
    internal val queries = listOf(
        listOf("voice_samples" to "id personId recordingId alias pcmHash quality state providerId voiceConfigId",
            "voice_groups" to "id alias voiceConfigId providerId state", "local_meta" to "value"),
        listOf("utterances" to "rawText overrideText sourceSpeaker", "transcript_revisions" to "text",
            "conversation_edits" to "beforeValue afterValue", "session_metadata" to "title labels notes",
            "people" to "name notes aliases company position profession", "person_details" to "phone gender",
            "person_avatars" to "jpegBase64", "person_contexts" to "fields"),
        listOf("analysis_runs" to "sources result", "analysis_search" to "text",
            "logical_summary_requests" to "input output", "conversation_mind_maps" to "document",
            "user_tasks" to "title notes quote"),
    ).map { group ->
        group.joinToString(" + ",prefix="SELECT ") { (table,columns) ->
            val size = columns.split(" ").joinToString("+") { "IFNULL(length(CAST($it AS BLOB)),0)" }
            val where = if (table=="local_meta") " WHERE id GLOB 'live-enrollment-clip:*' OR id GLOB 'preset-wave:*' OR id GLOB 'preset-clip:*'" else ""
            "(SELECT IFNULL(SUM($size),0) FROM $table$where)"
        }
    }

    /** Count real files once, including independent voice WAVs. References into an original add no bytes. */
    internal fun measure(root:File, audio:File, database:File, voiceFiles:Set<String>, payload:Database,
                         check:()->Unit = {}):Breakdown {
        val dbFiles=setOf(database,File(database.path+"-wal"),File(database.path+"-shm"))
        var all=0L
        var original=0L
        var samples=0L
        var sqlite=0L
        var partial=false
        val dirs=ArrayDeque<File>()
        dirs.add(root)
        while(dirs.isNotEmpty()){
            check()
            val dir=dirs.removeLast()
            val entries=dir.listFiles()
            if(entries==null){ partial=true;continue }
            for(file in entries){
                check()
                val attr=try{
                    Files.readAttributes(file.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
                }catch(_:java.io.IOException){partial=true;continue}
                when {
                    attr.isSymbolicLink->continue
                    attr.isDirectory->dirs.add(file)
                    attr.isRegularFile->{
                        val size=attr.size()
                        all+=size
                        when {
                            file in dbFiles->sqlite+=size
                            file.parentFile==audio && file.path in voiceFiles -> samples+=size
                            file.parentFile==audio && file.extension.equals("wav",true) -> original+=size
                        }
                    }
                }
            }
        }
        val logical=payload.voice+payload.text+payload.analysis
        // A WAL checkpoint or database change during the scan must not make the chart exceed 100%.
        val estimate=if(logical<=sqlite)payload else Database(0,0,0)
        return Breakdown(all,original,samples+estimate.voice,estimate.text,estimate.analysis,
            all-original-samples-estimate.voice-estimate.text-estimate.analysis,partial || logical>sqlite)
    }

    suspend fun read(app:Context,generation:Long):Breakdown {
        val owner=currentCoroutineContext()
        val prefs=app.getSharedPreferences("settings",0)
        val epoch=OperationGate.epoch.get()
        fun checkOwner(){
            owner.ensureActive()
            check(!OperationGate.busy && OperationGate.epoch.get()==epoch)
        }
        fun current(){checkOwner();check(prefs.getLong("generation",0L)==generation)}
        val (paths,payload)=OperationGate.shared {
            current()
            val db=LocalStore.get(app).openHelper.readableDatabase
            val voices=mutableSetOf<String>()
            db.query("SELECT path FROM recordings WHERE endReason GLOB 'VOICE_SAMPLE*'").use {
                while(it.moveToNext())voices.add(it.getString(0))
            }
            val counts=queries.map { sql ->
                current()
                db.query(sql).use { check(it.moveToFirst());it.getLong(0) }
            }
            voices to Database(counts[0],counts[1],counts[2])
        }
        current()
        val result=measure(app.dataDir,File(app.filesDir,"audio"),app.getDatabasePath("direct.db"),
            paths,payload,::checkOwner)
        current()
        return result
    }
}
