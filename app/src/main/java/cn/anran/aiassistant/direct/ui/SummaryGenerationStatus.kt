package cn.anran.aiassistant.direct.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import cn.anran.aiassistant.direct.sheets.LibraryAccess
import cn.anran.aiassistant.direct.sheets.LibraryNotice
import cn.anran.aiassistant.direct.sheets.LibraryUse
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.cloud.ArkFailurePolicy
import cn.anran.aiassistant.direct.summary.SummarySubmission
import cn.anran.aiassistant.direct.summary.SummaryRequestBudget
import cn.anran.aiassistant.direct.summary.SummaryRetryRefusal
import cn.anran.aiassistant.direct.summary.SummaryOutput
import cn.anran.aiassistant.direct.summary.SummaryOutputIssue
import cn.anran.aiassistant.direct.summary.SummaryTransport
import org.json.JSONObject

@Composable
internal fun rememberSummaryHistoryGrant(generation: Long): String? {
    val context = LocalContext.current
    val visibility by LibraryAccess.visibility.collectAsState()
    return remember(context, visibility, generation) {
        LibraryContext.grantRevision(context, LibraryUse.SUMMARY)
    }
}

internal fun summaryRetryMessage(reason: SummaryRetryRefusal): String = when (reason) {
    SummaryRetryRefusal.STATE_CHANGED -> "任务状态刚有变化，请按页面当前状态操作。"
    SummaryRetryRefusal.AUTHORIZATION_CHANGED -> "当前资料空间或云端授权有变化，请核对纪要授权后继续。"
    SummaryRetryRefusal.SOURCE_CHANGED -> "部分转写或已授权资料已更新，可以用当前内容重新生成。"
    SummaryRetryRefusal.RULES_CHANGED -> "行业、场景或规则已更新，可以按当前设置重新生成。"
    SummaryRetryRefusal.MODEL_CHANGED -> "原来的会后模型或凭据已变更，可以使用当前模型重新生成。"
}

internal fun summaryActivityMessage(state: String?, error: String?): String? = when (state) {
    "QUEUED" -> "纪要已排队，可稍后回来查看。"
    "RUNNING" -> "正在整理纪要，可稍后回来查看。"
    "WAITING_ACTIVE" -> when (SummarySubmission.baseError(error)) {
        SummarySubmission.CAPTURE_BUSY -> "录音结束后会继续整理纪要。"
        SummarySubmission.TRANSCRIPT_PENDING -> "转写补齐后会继续整理纪要。"
        SummarySubmission.AIRTABLE_CONTEXT_PENDING -> "纪要等待本机资料核对。"
        else -> "纪要暂在等待继续整理。"
    }
    else -> null
}

internal fun summaryReviewMessage(
    state: String?, error: String?, policy: String? = null, historyGrant: String? = null,
    approvedOnClick: Int? = null,
): String? = when (state) {
    "STALE" -> if (SummarySubmission.baseError(error) == SummarySubmission.AIRTABLE_CONTEXT_CHANGED)
        (historyReviewReason(error, policy, historyGrant) ?: "本次整理需要重新核对来源。") +
            " 可按当前授权重新生成。" else null
    "QUEUED", "RUNNING", "WAITING_ACTIVE" -> if (SummarySubmission.baseError(error) == SummarySubmission.AIRTABLE_CONTEXT_PENDING)
        (historyReviewReason(error, policy, historyGrant) ?: "本次整理暂在等待核对来源。") +
            if (SummarySubmission.canSkipWaitingHistory(state, error)) " 点「重新生成」可按本场转写整理。" else " 将继续核对。" else null
    "NEEDS_REVIEW" -> when (error) {
        ArkFailurePolicy.USAGE_LIMIT -> "本次整理未完成。当前方舟模型或接入点已达到用量上限。可核对额度，或更换有额度的模型后重新生成纪要。"
        "ARK_HTTP_429_NO_AUTORETRY" -> "本次整理未完成。云服务限制了本次请求，请先核对模型用量和服务状态。"
        SummaryOutput.LEGACY_REJECTED -> "上次纪要未通过原话核对，可以重新生成。"
        SummaryTransport.TRUNCATED_OUTPUT -> "云端返回的这批内容被截断。已保存完成的分批，可以重新生成。"
        SummaryTransport.INCOMPLETE_OUTPUT, SummaryTransport.OUTPUT_NOT_JSON ->
            "云端没有完整返回这批纪要。已保存完成的分批，可以重新生成。"
        SummaryTransport.INVALID_ENVELOPE -> "上次返回的纪要无法读取，可以重新生成。"
        else -> if (SummaryOutputIssue.of(error) != null) "上次纪要未通过核对，可以重新生成。"
            else "这次纪要未完成。"
    }
    "UNKNOWN" -> when (error) {
        "SUMMARY_RESULT_DISCARDED_AFTER_CHANGE" -> "请求发出后授权或原话发生变化，未保留结果。重新生成可能再次计费。"
        SummaryTransport.WAIT_TIMEOUT -> "等待云端返回超时。重新生成可能再次使用云端额度。"
        SummaryTransport.WAIT_INTERRUPTED -> "这批已发出，等待回复时连接中断。重新生成可能再次使用云端额度。"
        SummaryTransport.SEND_INTERRUPTED -> "发送这批时连接中断，云端是否收到尚未确认。重新生成可能再次使用云端额度。"
        SummaryTransport.LOCAL_AFTER_REPLY -> "已收到云端回复，手机未能完成处理。重新生成可能再次使用云端额度。"
        SummaryTransport.BODY_TIMEOUT, SummaryTransport.BODY_INTERRUPTED ->
            "接收纪要时连接中断。重新生成可能再次使用云端额度。"
        SummaryTransport.BEFORE_REQUEST -> "发送前连接中断，可以重新生成。"
        else -> "上次请求的结果尚未确认。重新生成可能再次使用云端额度。"
    }
    "WAITING_BUDGET" -> summaryBudgetMessage(error, approvedOnClick)
    "WAITING_CONFIG" -> if (error == SummarySubmission.MODEL_CONFIGURATION_REQUIRED)
        "原会后模型配置已变化，重新生成时将使用当前可用配置。"
    else "本次整理已暂停，请核对模型配置。"
    "PAUSED" -> "这次纪要已暂停。"
    else -> null
}

internal fun summaryPlanHistoryMessage(plan: String, policy: String, historyGrant: String?): String? {
    if (runCatching { JSONObject(plan).optBoolean(SummarySubmission.WITHOUT_AIRTABLE) }.getOrDefault(false))
        return "本次按会话内容整理。"
    val notice = LibraryNotice.fromPlan(plan, historyGrant) ?: return null
    if (notice.state == LibraryNotice.State.NO_MATCH) return "未匹配到历史资料，纪要使用本场转写。"
    val bound = runCatching { JSONObject(policy).has(LibraryContext.LOCAL_KEY) }.getOrDefault(false)
    return notice.message() + if (!notice.state.result && !bound) " 纪要按本场转写继续整理。" else ""
}

private fun summaryBudgetMessage(error: String?, approvedOnClick: Int?): String {
    val (used, _, needed) = SummaryRequestBudget.pause(error)
        ?: return "这次纪要已暂停，重新生成可能使用额外额度。"
    if (used + needed > SummaryRequestBudget.MAX_LIMIT)
        return "剩余的生成步骤超过单场处理上限。已有分批结果已保存。"
    if (approvedOnClick != null)
        return "重新生成最多可再使用 ${approvedOnClick - used} 次云端请求。"
    return "重新生成会继续这场纪要，并使用额外的云端额度。"
}

private fun historyReviewReason(error: String?, policy: String?, historyGrant: String?): String? {
    val reason = SummarySubmission.contextReason(error) ?: return null
    if (policy == null || historyGrant.isNullOrBlank()) return null
    val boundGrant = runCatching { JSONObject(policy).optString(LibraryContext.LOCAL_GRANT) }.getOrNull()
    return reason.takeIf { boundGrant == historyGrant }?.let { LibraryNotice(it).message() }
}

internal fun emptySummaryTasksMessage(state: String?): String? = when (state) {
    "COMPLETE" -> "本次会话暂无待办。"
    "RESTORED_HISTORY" -> "已恢复历史纪要，当前没有可核实的待办候选。"
    null -> "尚未生成待办候选。"
    "STALE", "SUPERSEDED", "RESTORED_UNCONFIRMED", "RESTORED_INVALID_HISTORY" -> "当前版本尚无可用的待办结果。"
    else -> null
}
