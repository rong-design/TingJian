package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.capture.ImportStatus
import cn.anran.aiassistant.direct.maintenance.CleanupTask
import cn.anran.aiassistant.direct.phonesync.ScanEntry
import cn.anran.aiassistant.direct.phonesync.ScanPhase
import cn.anran.aiassistant.direct.phonesync.ScanPolicy
import cn.anran.aiassistant.direct.phonesync.callSources
import org.json.JSONObject

/** Never pass a persisted row, error string, path, source hash or service identifier to the sink. */
internal object OperationalLogFields {
    private val threshold = Regex("不足 [0-9]{1,8} 秒")
    private val calendarCodes = setOf("CALENDAR_PERMISSION", "CALENDAR_TARGET_UNAVAILABLE", "CALENDAR_MARKER_CONFLICT",
        "CALENDAR_CLEANUP_PENDING", "CALENDAR_REMINDERS_UNSUPPORTED", "CALENDAR_IO")
    private val outcomes = setOf("SAVED", "DUPLICATE", "FILTERED", "REVIEW", "CHANGED", "CANCELLED", "FAILED")
    private val cleanupKinds = setOf("VOICE", "OBJECT", "FILE_REQUEST", "GROUP_UNKNOWN")

    fun reason(value: String?): String = when (value) {
        null, "" -> "NONE"
        "目录授权已失效，请重新选择目录", "无法读取共享音频，请重新分享或从历史导入" -> "READ_PERMISSION"
        "目录不存在或已移动，请重新选择" -> "DIRECTORY_MISSING"
        "文件应用响应超时，请稍后重试", "文件应用暂未响应，请稍后重新导入" -> "PROVIDER_TIMEOUT"
        "目录尚未完整加载，稍后重试", "目录中的文件信息不完整", "目录中的文件标识不完整" -> "LIST_INCOMPLETE"
        "目录正在变化，稍后重试" -> "LIST_CHANGED"
        "存储暂不可用，请检查目录", "暂时无法读取目录或保存进度，稍后重试" -> "DIRECTORY_IO"
        "未找到文件，请核对目录后重试", "原文件已失效或接收不完整，请重新选择" -> "SOURCE_UNAVAILABLE"
        "单个文件最大支持 1 GiB", "单个源文件最大支持 1 GiB" -> "SIZE_LIMIT"
        "文件仍在写入或缺少大小、修改时间", "文件仍在变化，请稍后重试", "文件仍在变化，请等待录音结束" -> "UNSTABLE"
        "无法确认完整音轨和时长，请核对文件", "无法确认录音时长" -> "INCOMPLETE_TRACK"
        "设置已变更，请重新预扫历史录音", "请通过同步历史录音重新预扫", "自动同步曾暂停，请通过同步历史录音确认",
        "来源发生变化，请重新预扫", "文件已变化，请重新预扫" -> "NEW_PREVIEW_REQUIRED"
        "文件已变化，请重新核对筛选条件", "同步设置或授权已变更，请重新检查", "同步范围已变更",
        "同步范围已变更，请核对后重试" -> "SCOPE_CHANGED"
        "录音时间不在已确认范围内，请重新预扫", "录音时间无法确认或不在本次同步范围内" -> "OUTSIDE_RANGE"
        "请核对云转写与临时存储授权" -> "CLOUD_AUTHORIZATION"
        ScanPolicy.CONFIRM_ESTIMATE -> "TIME_ESTIMATED"
        "请确认录音来源", "文件名前缀与来源不一致，请手动核对", "请使用独立录音机目录" -> "SOURCE_AMBIGUOUS"
        "该来源已关闭" -> "SOURCE_DISABLED"
        "已排除的联系人" -> "CONTACT_EXCLUDED"
        "号码与姓名指向不同人物", "匹配到多个联系人", "录音名称中有多个号码" -> "CONTACT_AMBIGUOUS"
        "请核对通讯录权限或同号联系人" -> "CONTACT_CHECK"
        "已排除此类录音" -> "CATEGORY_EXCLUDED"
        "实际录音时长未达到同步条件" -> "TOO_SHORT"
        "已申请重新检查" -> "RETRY_REQUESTED"
        "可能已导入，请先核对历史记录" -> "POSSIBLE_DUPLICATE"
        "已导入，无需重复转写", "这批文件已提交，请到历史查看" -> "DUPLICATE"
        "曾删除或取消，需手动导入", "该文件的历史记录已删除", "记录已移除" -> "REMOVED"
        "相同内容正在保存，请稍后再试" -> "SAVE_IN_PROGRESS"
        "已取消" -> "CANCELLED"
        "本机空间不足，请释放空间后重新导入" -> "LOW_STORAGE"
        "此文件超过取样时长限制" -> "DURATION_LIMIT"
        "文件中没有可导入的音轨" -> "NO_AUDIO"
        "此文件不是支持的音频或 MP4" -> "UNSUPPORTED_FORMAT"
        "设备无法解码文件中的音轨" -> "DECODE"
        "音轨时间异常，无法可靠定位原音" -> "TIMELINE"
        "文件与导入回执不一致，请核对原文件", "已保存记录与原导入回执不一致" -> "RECEIPT_MISMATCH"
        "数据空间正在变更，音频未导入" -> "MAINTENANCE"
        "导入尚未完成，请稍后重试" -> "INCOMPLETE"
        else -> if (threshold.matches(value)) "TOO_SHORT" else "OTHER"
    }

    fun scan(row: ScanEntry, revision: Long, enabled: Boolean): JSONObject {
        val expired = row.history && row.revision != revision && row.phase.retryable
        return JSONObject().put("state", if (expired) "HISTORY" else row.phase.name)
            .put("source", row.source.takeIf { it in callSources } ?: "UNKNOWN")
            .put("observed_at", row.observedAt).put("updated_at", row.updatedAt)
            .put("attempts", row.attempts).put("history", row.history)
            .put("pending", row.pending).put("retryable", enabled && !expired && row.phase.retryable)
            .put("next_check_at", row.nextCheck.takeIf { enabled && it > 0 })
            .put("reason", if (expired) "NEW_PREVIEW_REQUIRED" else reason(row.notice))
    }

    // Same retention as AudioImportBatch.list, without URI decoding, migration, cleanup or a write transaction.
    fun imported(row: JSONObject, now: Long, generation: Long, id: String, exists: (String) -> Boolean): JSONObject? {
        val status = ImportStatus.valueOf(row.optString("status", "QUEUED"))
        val finished = row.optLong("finished")
        val outcome = row.optString("outcome").takeIf { it.isNotBlank() }
        val sync = row.optJSONObject("sync")
        if (sync != null && sync.optLong("generation", -1) != generation) return null
        val duplicate = row.optString("duplicateOf").takeIf { it.isNotBlank() }
        if (!status.pending && !(status == ImportStatus.FAILED && outcome == null)) {
            if (finished < now - 86_400_000L || duplicate != null && !exists(duplicate) ||
                status == ImportStatus.SAVED && !exists(id)) return null
        }
        return JSONObject().put("state", status.name).put("pending", status.pending)
            .put("finished_at", finished.takeIf { it > 0 })
            .put("outcome", outcome?.let { it.takeIf(outcomes::contains) ?: "OTHER" })
            .put("reason", reason(row.optString("error")))
    }

    fun calendarProblem(value: String?) = if (value.isNullOrEmpty()) "NONE" else value.takeIf { it in calendarCodes } ?: "OTHER"

    fun cleanup(row: JSONObject): JSONObject {
        val state = row.optString("state").takeIf { it in CleanupTask.states } ?: "OTHER"
        val kind = row.optJSONObject("reference")?.optString("kind")?.takeIf { it in cleanupKinds } ?: "OTHER"
        return JSONObject().put("kind", kind).put("state", state).put("attempts", row.getInt("attempts"))
            .put("authorized_at", row.getLong("authorizedAt")).put("next_at", row.getLong("nextAt"))
            .put("reason", AppLogValues.failure(row.optString("code")))
    }
}
