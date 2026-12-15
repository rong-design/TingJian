package cn.anran.aiassistant.direct.diagnostics

/** In-memory, same-process monotonic age. This measures WSS open, never ASR end-to-end latency. */
data class ConnectionMeasure(val durationMs:Long,val wallAt:Long,val elapsedAt:Long,val generation:Long)
object ConnectionMeasurePolicy {
 const val VALID_MS=300000L
 fun visible(sample:ConnectionMeasure?,now:Long,generation:Long):Boolean = sample!=null&&sample.durationMs>=0&&sample.wallAt>=0&&sample.elapsedAt>=0&&sample.generation==generation&&now>=sample.elapsedAt&&now-sample.elapsedAt<VALID_MS
 fun age(sample:ConnectionMeasure?,now:Long,generation:Long):Long? = sample?.takeIf{it.generation==generation&&it.elapsedAt>=0&&now>=it.elapsedAt}?.let{now-it.elapsedAt}
}
