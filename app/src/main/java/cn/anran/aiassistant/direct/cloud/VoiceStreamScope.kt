package cn.anran.aiassistant.direct.cloud

/** Mutations take the transport lock. Candidate writers can read the version without that lock. */
internal class VoiceStreamScope {
    @Volatile private var version = 0L
    @Volatile private var changes = 0
    val changing: Boolean get() = changes != 0

    fun permit(voiceEnabled: Boolean): Long? {
        check(!changing)
        return if (voiceEnabled) version else null
    }

    fun beginChange() {
        version = Math.addExact(version, 1)
        changes++
    }

    fun endChange() {
        check(changes > 0)
        changes--
    }

    fun allows(permit: Long?): Boolean = permit == null || (!changing && permit == version)
}
