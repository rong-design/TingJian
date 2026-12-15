package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange

internal data class RecoveryRanges(val ranges:List<SampleRange>,val reservedCount:Int)

/** Review the retained tail. Earlier timing gaps between settled turns may be ordinary silence. */
object RecoveryBackfillPolicy {
 internal fun remaining(recording:String,generation:Long,samples:Long,settledEnd:Long,jobs:List<CloudJob>):RecoveryRanges {
  require(samples>0&&generation>=0&&settledEnd in 0..samples){"RECOVERY_ASR_AUDIO_RANGE_CHANGED"}
  require(jobs.size<=1000){"RECOVERY_ASR_RANGE_CAPACITY_REQUIRES_REVIEW"}
  require(jobs.all{it.recordingId==recording&&it.generation==generation&&it.kind=="BACKFILL_ASR"&&it.startSample in 0..it.endSample&&it.endSample<=samples}){"RECOVERY_ASR_TASK_SCOPE_CHANGED"}
  // Failed, unknown and restored attempts still reserve the range. No old job is reactivated here.
  val reserved=jobs.filter{it.startSample<it.endSample&&it.endSample>settledEnd}
  val ranges=Coverage.missing(SampleRange(settledEnd,samples),reserved.map{SampleRange(it.startSample,it.endSample)})
  require(jobs.size+ranges.size<=1000){"RECOVERY_ASR_RANGE_CAPACITY_REQUIRES_REVIEW"}
  return RecoveryRanges(ranges,reserved.size)
 }
}
