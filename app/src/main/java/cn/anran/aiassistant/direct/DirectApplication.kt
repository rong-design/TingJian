package cn.anran.aiassistant.direct
import android.app.Application
import cn.anran.aiassistant.direct.export.ConversationExportSave
import cn.anran.aiassistant.direct.identity.LiveEnrollmentClips
import cn.anran.aiassistant.direct.maintenance.*
/** WorkManager may start the process before any Activity. Honor durable maintenance first. */
class DirectApplication:Application(){override fun onCreate(){super.onCreate();runCatching{cn.anran.aiassistant.direct.diagnostics.DiagnosticArchive.clearOld(cacheDir)};cn.anran.aiassistant.direct.diagnostics.ProcessDiagnostics.install(this);OperationGate.startupBarrier.set(MaintenanceLedger.pending(this));ConversationExportSave.discardPreviousProcessFiles(this);runCatching{LiveEnrollmentClips.beginProcess(this)};runCatching{cn.anran.aiassistant.direct.identity.SeedVoiceClips.discardInterruptedImports(this)};if(!OperationGate.startupBarrier.get()&&!cn.anran.aiassistant.direct.identity.CloudTestSeed.needsChoice(this)){
 cn.anran.aiassistant.direct.identity.CloudTestSeed.start(this)
 cn.anran.aiassistant.direct.capture.CaptureRecovery.initialize(this)
 cn.anran.aiassistant.direct.capture.AudioImportWork.resumeAsync(this)
 cn.anran.aiassistant.direct.phonesync.PhoneScan.refresh(this)
 runCatching{AudioRetention.schedule(this)}
}}}
