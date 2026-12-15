package cn.anran.aiassistant.direct.summary

import android.content.Context
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.FileJobResume
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.SummaryFileSource
import cn.anran.aiassistant.direct.data.SummaryPhysicalSource

internal object SummarySourceGate {
 fun waitingForSources(
  physical:List<SummaryPhysicalSource>, locallyPending:Set<String>, files:List<SummaryFileSource>, canStartFileAsr:Boolean,
 ):Boolean=physical.any{it.endedAt==null||it.id in locallyPending||(it.tail!=null&&canStartFileAsr)}||files.any{file->
  when(file.state){
   "SUBMITTING","UNKNOWN_SUBMISSION","RUNNING"->!file.requestId.isNullOrBlank()
   "QUEUED","PREPARING","UPLOADING"->canStartFileAsr
   "CLEANUP_PENDING"->canStartFileAsr&&file.requestId==null&&file.errorCode==FileJobResume.PERMISSION_CHANGED
   else->false
  }
 }

 fun waiting(context:Context,store:LocalStore,logical:String,generation:Long,requireAllImports:Boolean=true):Boolean{
  val dao=store.summaries()
  val physical=dao.physicalSources(logical,generation)
  val settings=context.getSharedPreferences("settings",0)
  val eligible=settings.getBoolean("cloud_asr",false)&&settings.getBoolean("cloud_storage",false)
  val pending=DirectSpeech.get(context).pendingTranscriptRecordings(includeStalled=eligible)
  return waitingForSources(physical,pending,dao.activeFileSources(logical,generation),eligible)||
   requireAllImports&&cn.anran.aiassistant.direct.domain.ImportProcessingRepository.incomplete(store,logical,generation)
 }

 fun waitingForRecording(context:Context,store:LocalStore,recording:String,generation:Long):Boolean{
  val dao=store.summaries()
  val physical=dao.physicalSource(recording,generation)?:return false
  val settings=context.getSharedPreferences("settings",0)
  val eligible=settings.getBoolean("cloud_asr",false)&&settings.getBoolean("cloud_storage",false)
  val pending=DirectSpeech.get(context).pendingTranscriptRecordings(includeStalled=eligible)
  return waitingForSources(listOf(physical),pending,dao.activeFileSourcesForRecording(recording,generation),eligible)
 }
}

internal class SummarySourcesPending:IllegalStateException("SUMMARY_TRANSCRIPT_PENDING")
