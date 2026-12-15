package cn.anran.aiassistant.direct.capture

import java.util.Locale

internal fun recordingTime(seconds: Long): String {
    val elapsed = seconds.coerceAtLeast(0)
    return if (elapsed >= 3600) {
        String.format(Locale.ROOT, "%d:%02d:%02d", elapsed / 3600, elapsed / 60 % 60, elapsed % 60)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", elapsed / 60, elapsed % 60)
    }
}
