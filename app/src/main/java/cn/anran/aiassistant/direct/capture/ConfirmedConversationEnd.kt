package cn.anran.aiassistant.direct.capture

/** A foreground action targets the service instance and the displayed conversation, if any. */
internal data class ConfirmedConversationEnd(val owner: String, val logicalId: String?) {
    fun matches(currentOwner: String?, currentLogicalId: String?): Boolean =
        owner == currentOwner && logicalId == currentLogicalId
}

internal fun CaptureView.waitForEndedOutput(message: String): CaptureView =
    copy(mode = "OUTPUT_STOPPING", logicalId = null, warning = message)
