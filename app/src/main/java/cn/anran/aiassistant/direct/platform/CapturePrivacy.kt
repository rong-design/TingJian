package cn.anran.aiassistant.direct.platform

import android.content.Context

internal enum class InstallationPrivacyChoice { UNSEEN, DEFERRED, ACCEPTED }
internal enum class CapturePrivacyStep { DISCLOSE, REQUEST_MICROPHONE, START }

internal object CapturePrivacy {
    private const val preferences = "installation_privacy"
    private const val notice = "notice_v1"

    fun choice(context: Context): InstallationPrivacyChoice = when (context.getSharedPreferences(preferences, 0).getString(notice, null)) {
        "accepted" -> InstallationPrivacyChoice.ACCEPTED
        "deferred" -> InstallationPrivacyChoice.DEFERRED
        else -> InstallationPrivacyChoice.UNSEEN
    }

    fun saveChoice(context: Context, accepted: Boolean): Boolean = context.getSharedPreferences(preferences, 0)
        .edit().putString(notice, if (accepted) "accepted" else "deferred").commit()

    fun showOnLaunch(choice: InstallationPrivacyChoice) = choice == InstallationPrivacyChoice.UNSEEN

    fun requiresMicrophone(action: String) = action in setOf("LISTEN", "DIRECT", "RESUME",
        cn.anran.aiassistant.direct.capture.CaptureService.WAKE_STANDBY_ACTION) || action.startsWith("ENROLL:")

    fun next(choice: InstallationPrivacyChoice, microphoneGranted: Boolean): CapturePrivacyStep = when {
        choice != InstallationPrivacyChoice.ACCEPTED -> CapturePrivacyStep.DISCLOSE
        !microphoneGranted -> CapturePrivacyStep.REQUEST_MICROPHONE
        else -> CapturePrivacyStep.START
    }
}

internal data class PendingCapturePermission(
    val action: String, val generation: Long, val epoch: Long, val standbyToken: String? = null, val participant: String? = null,
) {
    fun canContinue(currentGeneration: Long, currentEpoch: Long, available: Boolean) =
        available && generation == currentGeneration && epoch == currentEpoch
}

internal sealed interface MicrophonePermissionRequest {
    data object PermissionOnly : MicrophonePermissionRequest
    data class Capture(val pending: PendingCapturePermission) : MicrophonePermissionRequest
    data object StartAgain : MicrophonePermissionRequest

    fun afterLeavingActivity(): MicrophonePermissionRequest = if (this is Capture) StartAgain else this
}
