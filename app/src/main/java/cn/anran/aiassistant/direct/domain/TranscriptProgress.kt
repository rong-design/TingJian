package cn.anran.aiassistant.direct.domain

internal data class TranscriptProgress(
    val text: String, val fraction: Float? = null, val indeterminate: Boolean = false, val blocked: Boolean = false,
)

/** Byte progress is for the current upload only. Cloud ASR exposes states, not a percentage. */
internal fun transcriptProgress(
    state: ImportProcessingSnapshot, upload: Float? = null, offline: Boolean = false, queue: Boolean = false,
): TranscriptProgress? {
    val count = if (state.total > 1) " · 已完成 ${state.completed}/${state.total} 段" else ""
    val ratio = if (state.total > 1 && state.completed > 0) state.completed.toFloat() / state.total else null
    fun blocked(label: String) = TranscriptProgress(label + count, ratio, blocked = true)
    when (state.phase) {
        ImportPhase.DONE -> return if (queue) TranscriptProgress("转写完成") else null
        ImportPhase.HISTORICAL -> return if (queue) TranscriptProgress("已保存到历史") else null
        ImportPhase.EMPTY -> return TranscriptProgress("转写完成，未识别到文字")
        ImportPhase.AUTHORIZATION -> return blocked("转写需要授权")
        ImportPhase.CONFIGURATION -> return blocked("请核对转写配置")
        ImportPhase.PARTIAL, ImportPhase.REVIEW -> return blocked("转写中断")
        else -> Unit
    }
    if (offline) return TranscriptProgress("等待网络恢复" + count, ratio)
    if (upload != null && upload.isFinite() && state.uploading != null) {
        val part = if (state.total > 1) " · 第 ${state.uploading} 段" else ""
        val value = upload.coerceIn(0f, 1f)
        return TranscriptProgress("正在上传$part ${(value * 100).toInt()}%", value)
    }
    val label = when (state.active) {
        "UPLOADING" -> "正在上传"
        "SUBMITTING" -> "正在提交转写"
        "UNKNOWN_SUBMISSION" -> "正在核对提交结果"
        "RUNNING" -> when (state.poll) {
            "20000002" -> "云端排队中"
            "20000001" -> "正在转写"
            else -> "等待转写结果"
        }
        "QUEUED" -> "等待转写"
        "PREPARING" -> "正在准备音频"
        else -> "等待转写结果"
    }
    return TranscriptProgress(label + count, ratio, indeterminate = ratio == null)
}
