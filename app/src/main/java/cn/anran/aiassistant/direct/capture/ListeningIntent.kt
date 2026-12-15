package cn.anran.aiassistant.direct.capture

/** Runtime-only capture intent. Starting a direct meeting does not enable automatic detection. */
class ListeningIntent {
    private enum class Mode { OFF, AUTOMATIC, WAKE_ONLY }
    @Volatile private var mode = Mode.OFF

    val automatic get() = mode == Mode.AUTOMATIC
    val wakeOnly get() = mode == Mode.WAKE_ONLY
    val keepsMicrophone get() = mode != Mode.OFF

    fun listen() { mode = Mode.AUTOMATIC }
    fun standby() { mode = Mode.WAKE_ONLY }
    fun stop() { mode = Mode.OFF }

    internal fun cannotContinueWithoutWake(conversationOpen: Boolean, failures: Int): Boolean =
        keepsMicrophone && !conversationOpen && failures >= 3

    fun afterConversation() = when (mode) {
        Mode.AUTOMATIC -> "MONITORING"
        Mode.WAKE_ONLY -> "WAKE_STANDBY"
        Mode.OFF -> "OFF"
    }

    fun afterOutput(mode: String, expired: Boolean) = when {
        mode == "ACTIVE" && !expired -> "ACTIVE"
        mode in setOf("ACTIVE", "MONITORING", "WAKE_STANDBY") -> afterConversation()
        else -> "OFF"
    }
}
