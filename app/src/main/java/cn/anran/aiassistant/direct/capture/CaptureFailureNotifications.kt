package cn.anran.aiassistant.direct.capture

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import cn.anran.aiassistant.direct.MainActivity
import cn.anran.aiassistant.direct.R
import cn.anran.aiassistant.direct.maintenance.OperationGate

internal enum class CaptureNoticeTarget { LISTENING, RECORDING }

internal object CaptureFailureNoticePolicy {
    // A resumed input has not yet delivered a frame, even if the previous input ran for hours.
    // Record a separate failed attempt without replacing the user's existing PAUSED interval.
    fun blockedStart(action: String?, reason: String, hadAudio: Boolean): Boolean =
        reason == "CALL_OCCUPIED" && (action == "RESUME" ||
            !hadAudio && action in setOf("DIRECT", "LISTEN", CaptureService.WAKE_STANDBY_ACTION))

    fun target(mode: String, conversation: Boolean, listening: Boolean, recovering: Boolean, hadAudio: Boolean): CaptureNoticeTarget? {
        if (!hadAudio) return null
        return when (mode) {
            "MONITORING", "WAKE_STANDBY" -> CaptureNoticeTarget.LISTENING
            "ACTIVE", "ENROLLING" -> CaptureNoticeTarget.RECORDING
            "PREPARING", "CALL_WAITING", "OUTPUT_ISOLATED", "OUTPUT_STOPPING" -> continuing(conversation, listening)
            "AUDIO_INTERRUPTED" -> if (recovering) continuing(conversation, listening) else null
            else -> null
        }
    }

    fun shouldAlert(reason: String, userEnding: Boolean): Boolean =
        !userEnding || reason in setOf("AUDIO_SEAL_FAILED", "AUDIO_INDEX_FAILED", "MIC_STOP_PENDING")

    private fun continuing(conversation: Boolean, listening: Boolean) = when {
        conversation -> CaptureNoticeTarget.RECORDING
        listening -> CaptureNoticeTarget.LISTENING
        else -> null
    }
}

internal object CaptureFailureNotifications {
    internal const val CHANNEL = "capture_failure"
    private const val ID = 4318
    private const val PERMISSION_PROMPTED = "notification_permission_prompted"
    private const val ENABLED = "guard_enabled"
    private val slot = GuardSlot()
    private val mutableLive = kotlinx.coroutines.flow.MutableStateFlow<GuardNotice?>(null)
    val live: kotlinx.coroutines.flow.StateFlow<GuardNotice?> get() = mutableLive
    private var displayed: GuardNotice? = null
    private var lastAlerted: Pair<String, String>? = null
    private fun prefs(context: Context) = context.getSharedPreferences("capture_notices", Context.MODE_PRIVATE)

    enum class Permission { OFF, REQUIRED, BLOCKED, CHANNEL_BLOCKED, READY }

    fun status(context: Context): Permission {
        if (!prefs(context).getBoolean(ENABLED, true)) return Permission.OFF
        if (!allowed(context)) return Permission.REQUIRED
        val manager = context.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return Permission.BLOCKED
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE)
            return Permission.CHANNEL_BLOCKED
        return Permission.READY
    }

    fun enable(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(ENABLED, enabled).apply()
        deliver(context)
    }

    fun requestPermissionOnce(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33 || allowed(context) || !prefs(context).getBoolean(ENABLED, true) ||
            prefs(context).getBoolean(PERMISSION_PROMPTED, false)) return false
        return prefs(context).edit().putBoolean(PERMISSION_PROMPTED, true).commit()
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    // No Android notification calls on the audio thread. Only the latest transition is delivered.
    @Synchronized
    fun waiting(owner: String, gap: cn.anran.aiassistant.direct.data.CaptureGap, event: String): Boolean {
        val title = when (RecordingGuardPolicy.scope(gap)) {
            GuardScope.RECORDING -> "录音已中断"
            GuardScope.LISTENING -> "监听暂时受阻"
            GuardScope.START -> "录音尚未开始"
        }
        val message = when (gap.reason) {
            "CALL_OCCUPIED" -> "通话占用麦克风，正在等待恢复。"
            "SYSTEM_SILENCED" -> "系统已将麦克风静音，正在等待麦克风可用。"
            else -> "录音输入已中断，正在尝试恢复。"
        }
        return update(GuardNotice(owner, gap.generation, OperationGate.epoch.get(), event, gap.id, title, message))
    }

    @Synchronized
    fun remember(owner: String, view: CaptureView, target: CaptureNoticeTarget, audioNeedsRecovery: Boolean,
                 generation: Long, event: String, blockedStart: Boolean) {
        val title = when {
            audioNeedsRecovery -> "录音需要恢复"
            blockedStart -> "麦克风被占用，未能开始采集"
            target == CaptureNoticeTarget.RECORDING -> "录音已中断"
            else -> "监听已停止"
        }
        update(GuardNotice(owner, generation, OperationGate.epoch.get(), event, null, title, checkNotNull(view.error), view))
    }

    private fun update(notice: GuardNotice): Boolean {
        if (!slot.offer(notice, CaptureStatus.service.get())) return false
        mutableLive.value = slot.current
        return true
    }

    @Synchronized
    fun close(owner: String, gap: String): Boolean {
        if (!slot.close(owner, gap)) return false
        mutableLive.value = null
        return true
    }

    @Synchronized
    fun recovered(owner: String): Boolean {
        if (!slot.recovered(owner, CaptureStatus.service.get())) return false
        mutableLive.value = null
        return true
    }

    /** Main thread: on a transition, after notification permission is granted, or when returning from Settings. */
    @SuppressLint("MissingPermission")
    fun deliver(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        val notice = slot.current
        val generation = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getLong("generation", 0)
        if (notice == null || OperationGate.busy ||
            !notice.current(CaptureStatus.service.get(), CaptureStatus.state.value, OperationGate.epoch.get(), generation) ||
            status(context) != Permission.READY) {
            manager.cancel(ID)
            displayed = null
            return
        }
        if (displayed == notice) return
        val open = Intent(context, MainActivity::class.java).putExtra("open_recording_guard", true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(context, ID, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "监听与录音故障", NotificationManager.IMPORTANCE_DEFAULT))
        val key = notice.owner to notice.event
        val update = lastAlerted == key
        val redacted = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_tingjian_notification)
            .setContentTitle("听见").setContentText("解锁后查看提醒").build()
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_tingjian_notification).setContentTitle(notice.title).setContentText(notice.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(notice.message))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(redacted)
            .setContentIntent(tap).setAutoCancel(true).setOnlyAlertOnce(update).setSilent(update).build()
        if (slot.current !== notice) return
        manager.notify(ID, notification)
        displayed = notice
        lastAlerted = key
    }
}
