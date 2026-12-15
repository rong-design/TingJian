package cn.anran.aiassistant.direct.project

import android.content.Context
import androidx.work.*
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.strategy.VocabularySources
import java.util.concurrent.TimeUnit

/** Local matching runs even when generation of titles and summaries is disabled. */
class ProjectMatchWorker(context:Context,params:WorkerParameters):Worker(context,params){
    override fun doWork():Result {
        val logical=inputData.getString("logical")?:return Result.failure()
        val g=inputData.getLong("generation",-1L)
        val c=applicationContext
        if(isStopped||g!=VocabularySources.generation(c))return Result.success()
        val done=runCatching {
            OperationGate.shared {
                val idx=ProjectIndex(LocalStore.get(c).maintenance(),g)
                !idx.eligible(logical)||idx.projects().none{!it.archived}
            }||ProjectRepository(c,g).reconcile(logical)
        }.getOrDefault(false)
        return if(done||runAttemptCount>=6)Result.success() else Result.retry()
    }
    companion object {
        internal fun schedule(app:Context,logical:String,generation:Long){
            val job=OneTimeWorkRequestBuilder<ProjectMatchWorker>()
                .setInputData(workDataOf("logical" to logical,"generation" to generation))
                .setInitialDelay(12,TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR,20,TimeUnit.SECONDS).build()
            WorkManager.getInstance(app).enqueueUniqueWork("project-match:$generation:$logical",ExistingWorkPolicy.REPLACE,job)
        }
    }
}
