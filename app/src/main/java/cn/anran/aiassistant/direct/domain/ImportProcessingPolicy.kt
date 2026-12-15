package cn.anran.aiassistant.direct.domain

import cn.anran.aiassistant.direct.cloud.FileJobResume
import cn.anran.aiassistant.direct.cloud.ArkFailurePolicy
import cn.anran.aiassistant.direct.data.CloudJob
import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange

internal enum class ImportStage(val label: String) {
    TRANSCRIPT("转写"), PEOPLE("人物识别"), MINUTES("纪要"), TASKS("待办"), CHAPTERS("章节"), MAP("导图"),
}

internal enum class ImportPhase(val label: String) {
    WAITING("等待处理"), RUNNING("处理中"), QUERYING("查询已提交的请求"),
    AUTHORIZATION("缺少授权"), CONFIGURATION("配置待核对"), BUDGET("额度待核对"),
    REVIEW("需要核对"), PARTIAL("部分完成"), DONE("已完成"), EMPTY("未找到内容"),
    NO_SAMPLES("无可用声纹"), DEFERRED("已暂缓"), HISTORICAL("已恢复的历史"), ON_DEMAND("按需生成"),
}

internal data class ImportStageStatus(val phase: ImportPhase, val detail: String? = null)
internal data class ImportProcessingNotice(val text: String, val running: Boolean = false)

internal fun importProcessingNotice(stages: Map<ImportStage, ImportStageStatus>): ImportProcessingNotice? {
    val priority = listOf(ImportStage.TRANSCRIPT, ImportStage.MINUTES, ImportStage.PEOPLE,
        ImportStage.TASKS, ImportStage.CHAPTERS, ImportStage.MAP)
    for (stage in priority) {
        val status = stages[stage] ?: continue
        when (val phase = status.phase) {
            ImportPhase.WAITING, ImportPhase.RUNNING, ImportPhase.QUERYING ->
                if (stage == ImportStage.TRANSCRIPT && phase == ImportPhase.WAITING && status.detail != null)
                    return ImportProcessingNotice(status.detail)
                else return ImportProcessingNotice("${stage.label}尚未完成，可稍后回到此会话查看。", running = true)
            ImportPhase.AUTHORIZATION, ImportPhase.CONFIGURATION, ImportPhase.BUDGET,
            ImportPhase.REVIEW, ImportPhase.PARTIAL, ImportPhase.DEFERRED ->
                return ImportProcessingNotice("${stage.label} · ${phase.label}" + status.detail?.let { "。$it" }.orEmpty())
            ImportPhase.EMPTY -> if (stage == ImportStage.TRANSCRIPT)
                return ImportProcessingNotice("转写已结束，未识别到可用文字。")
            else -> Unit
        }
    }
    return null
}
internal data class ImportFileEvidence(val job: CloudJob, val returned: Boolean, val carriedVoice: Boolean) {
    val canWake get() = job.kind=="BACKFILL_ASR" && job.state=="QUEUED" && job.attempts==0 && job.requestId==null
    val hasResult get() = job.requestId != null && (returned || (job.state == "SUCCEEDED" && job.errorCode == null))
    val terminal get() = job.state in setOf("SUCCEEDED", "FINISHED_WITH_ERROR", "CANCELLED", "NEEDS_REVIEW")
    val interval get() = SampleRange(job.startSample, job.endSample)
}

internal object ImportProcessingPolicy {
    private val authorization = ImportStageStatus(ImportPhase.AUTHORIZATION)
    private val configuration = ImportStageStatus(ImportPhase.CONFIGURATION)
    private val waiting = ImportStageStatus(ImportPhase.WAITING)
    private val running = ImportStageStatus(ImportPhase.RUNNING)
    private val querying = ImportStageStatus(ImportPhase.QUERYING)
    private val review = ImportStageStatus(ImportPhase.REVIEW)
    private val noSamples = ImportStageStatus(ImportPhase.NO_SAMPLES, "没有符合当前授权和名单的声纹，发言人仍可用编号显示。")

    data class Permission(val authorized: Boolean, val configured: Boolean)

    private fun List<ImportFileEvidence>.active(): ImportStageStatus? = when {
        any { it.job.state in setOf("RUNNING", "UNKNOWN_SUBMISSION", "SUBMITTING") && it.job.requestId != null } -> querying
        any { it.job.state in setOf("PREPARING", "UPLOADING", "RESULT_SAVED") } -> running
        else -> null
    }

    private fun List<ImportFileEvidence>.blocked(permission: Permission): ImportStageStatus? = when {
        !permission.authorized -> authorization
        !permission.configured -> configuration
        any { it.job.state in setOf("WAITING_CONFIG", "WAITING_CLEANUP_CONFIG", "WAITING_STORAGE") && !it.hasResult } -> configuration
        any { it.job.state == "WAITING_AUTH" } -> authorization
        else -> null
    }

    fun covered(required: List<SampleRange>, files: List<ImportFileEvidence>): Boolean {
        val results = files.filter { it.hasResult }.map { it.interval }
        return required.all { Coverage.missing(it, results).isEmpty() }
    }

    fun transcript(required: List<SampleRange>, files: List<ImportFileEvidence>, permission: Permission, textPresent: Boolean): ImportStageStatus {
        if (covered(required, files)) {
            return if (textPresent) ImportStageStatus(ImportPhase.DONE) else ImportStageStatus(ImportPhase.EMPTY, "转写处理已结束，未保存可识别文字。")
        }
        files.active()?.let { return it }
        files.blocked(permission)?.let { return it }
        if (files.any { it.canWake }) return ImportStageStatus(ImportPhase.WAITING, "已保存，正在排队，尚未提交转写。")
        if (files.any { !it.terminal }) return waiting
        if (files.any { it.hasResult }) return ImportStageStatus(ImportPhase.PARTIAL, "部分音频已有结果，其余范围需要核对。")
        return if (files.isEmpty()) waiting else review
    }

    fun aggregateTranscript(parts: List<ImportStageStatus>): ImportStageStatus {
        require(parts.isNotEmpty())
        if (parts.size == 1) return parts.single()
        val complete = parts.count { it.phase == ImportPhase.DONE || it.phase == ImportPhase.EMPTY }
        val priority = listOf(ImportPhase.AUTHORIZATION, ImportPhase.CONFIGURATION, ImportPhase.BUDGET,
            ImportPhase.REVIEW, ImportPhase.PARTIAL, ImportPhase.QUERYING, ImportPhase.RUNNING, ImportPhase.WAITING)
        val status = priority.firstNotNullOfOrNull { phase -> parts.firstOrNull { it.phase == phase } }
            ?: parts.firstOrNull { it.phase == ImportPhase.DONE } ?: parts.first()
        val detail = listOfNotNull("已处理 $complete/${parts.size} 段", status.detail).joinToString(" · ")
        return status.copy(detail = detail)
    }

    fun people(
        transcript: ImportStageStatus, combined: List<ImportFileEvidence>, separate: List<ImportFileEvidence>,
        permission: Permission, localIntent: String?, samplesAvailable: Boolean?,
    ): ImportStageStatus {
        val jobs = combined.filter { it.carriedVoice } + separate
        if (localIntent?.startsWith("held:") == true) {
            jobs.filter { it.job.requestId != null && !it.hasResult }.active()?.let { return it }
            return ImportStageStatus(ImportPhase.DEFERRED, "人物识别暂缓，其他结果可继续生成。")
        }
        jobs.active()?.let { return it }
        val completed = jobs.count { it.hasResult && it.carriedVoice }
        if (transcript.phase == ImportPhase.EMPTY && completed == 0) return ImportStageStatus(ImportPhase.EMPTY, "没有可用于人物识别的转写。")
        val outstanding = separate.filter { !it.hasResult && it.job.errorCode != FileJobResume.AUTOMATIC_VOICE_COVERED }
        outstanding.blocked(permission)?.let { if (completed == 0 || outstanding.isNotEmpty()) return it }
        if (outstanding.any { !it.terminal }) return waiting
        if (completed > 0) {
            val waitingForPlan = localIntent?.startsWith("pending:") == true && combined.any { it.hasResult && !it.carriedVoice }
            return if (waitingForPlan || outstanding.isNotEmpty() || transcript.phase !in setOf(ImportPhase.DONE, ImportPhase.EMPTY))
                ImportStageStatus(ImportPhase.PARTIAL, "已比对 $completed 个音频范围，其他范围尚在处理或需要核对。")
            else ImportStageStatus(ImportPhase.DONE, "已比对 $completed 个音频范围。未命中的发言仍可使用编号或人工纠正。")
        }
        if (samplesAvailable == false) return noSamples
        if (outstanding.isNotEmpty()) return review
        if (localIntent == null) return ImportStageStatus(ImportPhase.DEFERRED, "导入时未允许自动识别人物，可单独选择继续。")
        return if (transcript.phase in setOf(ImportPhase.DONE, ImportPhase.PARTIAL) && localIntent.startsWith("planned:")) {
            ImportStageStatus(ImportPhase.EMPTY, "已核对可用原话，尚无可采用的声纹匹配结果。")
        } else waiting
    }

    fun canResumePeople(
        people: ImportStageStatus, transcript: ImportStageStatus, localIntent: String?, samplesAvailable: Boolean?,
    ): Boolean {
        if (samplesAvailable != true || transcript.phase == ImportPhase.EMPTY) return false
        if (localIntent?.startsWith("held:") == true) return true
        return people.phase in setOf(ImportPhase.DEFERRED, ImportPhase.REVIEW) ||
            (people.phase == ImportPhase.PARTIAL && transcript.phase in setOf(ImportPhase.DONE, ImportPhase.PARTIAL) &&
                localIntent?.startsWith("pending:") != true)
    }

    fun plannedWithoutMatch(
        people: ImportStageStatus, transcript: ImportStageStatus, localIntent: String?,
        samplesAvailable: Boolean?, hasBackfillTarget: () -> Boolean,
    ): ImportStageStatus {
        if (people.phase != ImportPhase.EMPTY || transcript.phase != ImportPhase.DONE ||
            localIntent?.startsWith("planned:") != true || samplesAvailable != true || !hasBackfillTarget()
        ) return people
        return ImportStageStatus(ImportPhase.DEFERRED, "已有可用声纹，可以继续识别还未比对的发言。")
    }

    fun summary(
        transcript: ImportStageStatus, permission: Permission, pendingIntent: Boolean, jobState: String?,
        hasVerifiedResult: Boolean, hasContent: Boolean, jobError: String? = null,
    ): ImportStageStatus {
        if (hasVerifiedResult) return ImportStageStatus(if (hasContent) ImportPhase.DONE else ImportPhase.EMPTY)
        if (jobState == "NEEDS_REVIEW" && jobError == ArkFailurePolicy.USAGE_LIMIT) {
            return ImportStageStatus(ImportPhase.BUDGET, "当前方舟模型或接入点已达到用量上限。")
        }
        val blockedByTranscript = transcript.phase.takeIf {
            it in setOf(ImportPhase.AUTHORIZATION, ImportPhase.CONFIGURATION, ImportPhase.BUDGET, ImportPhase.REVIEW, ImportPhase.DEFERRED)
        }?.let { ImportStageStatus(it, "转写可用后才能生成纪要。") }
        return when (jobState) {
            "WAITING_BUDGET" -> ImportStageStatus(ImportPhase.BUDGET)
            "WAITING_CONFIG" -> configuration
            "NEEDS_REVIEW", "UNKNOWN", "STALE", "COMPLETE", "RESTORED_INVALID_HISTORY" -> review
            "RUNNING" -> running
            "QUEUED", "WAITING_ACTIVE" -> when {
                !permission.authorized -> authorization
                !permission.configured -> configuration
                else -> blockedByTranscript ?: waiting
            }
            else -> when {
                transcript.phase == ImportPhase.EMPTY -> ImportStageStatus(ImportPhase.EMPTY, "没有可供分析的转写。")
                !permission.authorized -> authorization
                !permission.configured -> configuration
                blockedByTranscript != null -> blockedByTranscript
                transcript.phase !in setOf(ImportPhase.DONE, ImportPhase.PARTIAL, ImportPhase.HISTORICAL) -> waiting
                jobState == "PAUSED" -> review
                !pendingIntent -> ImportStageStatus(ImportPhase.DEFERRED, "可从已保存的转写生成。")
                else -> waiting
            }
        }
    }

    fun summaryInput(transcript: ImportStageStatus, hasAnchoredText: Boolean, waitingForSources: Boolean): ImportStageStatus = when {
        hasAnchoredText && waitingForSources -> waiting
        hasAnchoredText && transcript.phase !in setOf(ImportPhase.DONE, ImportPhase.PARTIAL, ImportPhase.HISTORICAL) ->
            ImportStageStatus(ImportPhase.PARTIAL)
        !hasAnchoredText && transcript.phase == ImportPhase.DONE -> ImportStageStatus(ImportPhase.EMPTY)
        else -> transcript
    }

    fun withReadableOlderSummary(status: ImportStageStatus): ImportStageStatus =
        status.copy(detail = listOfNotNull(status.detail, "仍可查看已保存的纪要。").joinToString(" "))

    fun derived(summary: ImportStageStatus, present: Boolean, empty: String): ImportStageStatus = when {
        present -> ImportStageStatus(ImportPhase.DONE)
        summary.phase in setOf(ImportPhase.DONE, ImportPhase.EMPTY) -> ImportStageStatus(ImportPhase.EMPTY, empty)
        summary.phase == ImportPhase.HISTORICAL -> ImportStageStatus(ImportPhase.HISTORICAL)
        summary.phase in setOf(ImportPhase.WAITING, ImportPhase.RUNNING, ImportPhase.QUERYING) ->
            ImportStageStatus(ImportPhase.WAITING, "等待可用的会后分析结果。")
        else -> ImportStageStatus(summary.phase, "纪要可用后才能生成。")
    }

    fun onDemand(stage: ImportStage, generated: Boolean): ImportStageStatus =
        if (generated) ImportStageStatus(ImportPhase.DONE)
        else ImportStageStatus(ImportPhase.ON_DEMAND, "在「${stage.label}」中点击生成。")
}
