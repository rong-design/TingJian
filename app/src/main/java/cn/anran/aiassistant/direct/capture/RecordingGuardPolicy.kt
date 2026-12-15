package cn.anran.aiassistant.direct.capture

import cn.anran.aiassistant.direct.data.CaptureGap

internal enum class GuardScope { RECORDING, LISTENING, START }

internal data class GuardTotals(
    val recordings: Int, val listening: Int, val starts: Int,
    val confirmedMs: Long?, val uncertain: Int
)

/** A gap describes the input BEFORE the interruption. A new recording after it cannot prove an earlier recording. */
internal object RecordingGuardPolicy {
    fun scope(gap: CaptureGap): GuardScope = when {
        gap.reason == "START_OCCUPIED" -> GuardScope.START
        gap.beforeRecordingId == null -> GuardScope.LISTENING
        gap.beforeSample == 0L && gap.reason in setOf("CALL_OCCUPIED", "SYSTEM_SILENCED", "INPUT_SWITCH") -> GuardScope.START
        else -> GuardScope.RECORDING
    }

    fun visible(gap: CaptureGap, generation: Long): Boolean =
        gap.generation == generation && gap.state != "RESTORED_HISTORY" &&
            gap.reason !in setOf("PAUSED", "OUTPUT_CUE", "LOCAL_OUTPUT", GapPolicy.IMPORTED_GAP)

    fun totals(rows: List<CaptureGap>, generation: Long): GuardTotals {
        var recorded = 0
        var listening = 0
        var starts = 0
        var unknown = 0
        var millis = 0L
        for (gap in rows) {
            if (!visible(gap, generation)) continue
            when (scope(gap)) {
                GuardScope.START -> starts++
                GuardScope.LISTENING -> listening++
                GuardScope.RECORDING -> {
                    recorded++
                    val duration = confirmed(gap)
                    if (duration == null || Long.MAX_VALUE - millis < duration) unknown++ else millis += duration
                }
            }
        }
        return GuardTotals(recorded, listening, starts, millis.takeUnless { recorded > 0 && recorded == unknown }, unknown)
    }

    fun confirmed(gap: CaptureGap): Long? {
        if (gap.certainty != "OBSERVED_BOUNDARIES" || gap.clockId == null ||
            gap.state !in setOf("RESUMED", "ABANDONED")) return null
        val start = gap.startElapsed ?: return null
        val end = gap.endElapsed ?: return null
        return gap.durationMs?.takeIf { start >= 0 && end >= start && it == end - start }
    }

    // An open journal entry may survive a process crash or a stopped service. Only a live wait ticks.
    fun waiting(gap: CaptureGap, liveId: String?, now: CaptureMoment): Long? {
        val start = gap.startElapsed ?: return null
        if (gap.id != liveId || gap.state != "OPEN" || gap.certainty != "OBSERVED_BOUNDARIES" ||
            gap.clockId != now.clock || start > now.elapsed) return null
        return now.elapsed - start
    }

    fun duration(ms: Long?): String = when {
        ms == null -> "时长未确认"
        ms == 0L -> "0 秒"
        ms < 1000 -> "不足 1 秒"
        ms < 60_000 -> "${ms / 1000} 秒"
        ms < 3_600_000 -> "${ms / 60_000} 分 ${ms / 1000 % 60} 秒"
        else -> "${ms / 3_600_000} 小时 ${ms / 60_000 % 60} 分 ${ms / 1000 % 60} 秒"
    }

    fun reason(code: String) = when (code) {
        "CALL_OCCUPIED", "START_OCCUPIED" -> "通话占用麦克风"
        "SYSTEM_SILENCED" -> "系统已将麦克风静音"
        "PERMISSION_LOST" -> "麦克风权限已关闭"
        "LOW_STORAGE" -> "本机存储空间不足"
        "MIC_STOP_PENDING" -> "麦克风未能及时释放"
        "INPUT_SWITCH" -> "录音设备切换中断"
        "INPUT_UNAVAILABLE" -> "录音设备不可用"
        "INPUT_REJECTED", "INPUT_ROUTE_MISMATCH" -> "无法使用所选麦克风"
        "PROCESS_INTERRUPTED" -> "应用运行中断"
        "SERVICE_STOPPED" -> "录音服务停止"
        "CAPTURE_STALL_UNCERTAIN" -> "麦克风持续没有返回完整声音"
        else -> "采集中断，具体原因未确认"
    }

    fun outcome(gap: CaptureGap, liveId: String?): String {
        val scope = scope(gap)
        return when {
            gap.id == liveId && gap.state == "OPEN" -> "正在等待恢复"
            gap.reason == "START_OCCUPIED" -> "未能开始采集"
            gap.state == "ABANDONED" -> "已结束，未恢复"
            gap.state != "RESUMED" -> "未确认恢复"
            scope == GuardScope.LISTENING -> "已恢复采集"
            scope == GuardScope.START -> "已开始采集"
            gap.beforeRecordingId == gap.afterRecordingId -> "已恢复录音"
            else -> "已恢复采集"
        }
    }
}

/** One slot is shared by recoverable and terminal alerts. Keep a stable event key through cause
 * refinement and a transition from recording to standby during the same call. */
internal data class GuardNotice(
    val owner: String, val generation: Long, val epoch: Long, val event: String, val gapId: String?,
    val title: String, val message: String, val failure: CaptureView? = null
) {
    fun current(service: String?, view: CaptureView, currentEpoch: Long, currentGeneration: Long): Boolean =
        epoch == currentEpoch && generation == currentGeneration &&
            if (failure != null) (service == null || service == owner) && view == failure else service == owner
}

internal class GuardSlot {
    @Volatile var current: GuardNotice? = null
        private set

    @Synchronized fun offer(notice: GuardNotice, service: String?): Boolean {
        if (service != notice.owner && (notice.failure == null || service != null)) return false
        if (current == notice) return false
        current = notice
        return true
    }

    @Synchronized fun close(owner: String, gapId: String): Boolean {
        val old = current ?: return false
        if (old.owner != owner || old.gapId != gapId || old.failure != null) return false
        current = null
        return true
    }

    @Synchronized fun recovered(owner: String, service: String?): Boolean {
        if (service != owner) return false
        current = null
        return true
    }
}
