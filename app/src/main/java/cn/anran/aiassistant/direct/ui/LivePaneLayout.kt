package cn.anran.aiassistant.direct.ui

import kotlin.math.roundToInt

internal const val LIVE_PANE_HEADER_DP = 48
internal const val LIVE_STATUS_INSET_DP = 16
internal const val LIVE_STATUS_SPACING_DP = 12

internal data class LivePaneLayout(
    val split: Boolean,
    val gapPx: Int,
    val transcriptPx: Int,
    val reminderPx: Int,
    val pointsPx: Int,
    val showStatusInset: Boolean,
    val compactPoints: Boolean,
)

internal fun livePaneLayout(widthPx: Int, heightPx: Int, density: Float, fontScale: Float, statusTitleLinePx: Int): LivePaneLayout {
    fun px(dp: Float) = (dp * density).roundToInt()

    val header = px(LIVE_PANE_HEADER_DP.toFloat())
    val preferredPane = header + px(22 * fontScale + 8)
    val split = widthPx >= px(440f) && heightPx < px(360f) ||
        widthPx >= px(300f) && heightPx < 3 * preferredPane
    val stackedPanes = if (split) 2 else 3
    // Allocate viewport space before restoring decorative gaps in shorter windows.
    val gap = minOf(px(8f), (heightPx - stackedPanes * preferredPane).coerceAtLeast(0) / (stackedPanes - 1))
    val available = heightPx - gap * (stackedPanes - 1)
    val (transcript, reminder, points) = if (split) {
        Triple(heightPx, (available + 1) / 2, available / 2)
    } else {
        val minimum = minOf(preferredPane, available / 3)
        val reminder = (heightPx * 0.22f).roundToInt().coerceIn(minimum, available - 2 * minimum)
        val points = (heightPx * 0.18f).roundToInt().coerceIn(minimum, available - reminder - minimum)
        Triple(available - reminder - points, reminder, points)
    }
    val statusInset = px(LIVE_STATUS_INSET_DP.toFloat()) + px(LIVE_STATUS_SPACING_DP.toFloat())
    return LivePaneLayout(
        split, gap, transcript, reminder, points,
        showStatusInset = transcript - header >= statusInset + statusTitleLinePx,
        compactPoints = points - header < maxOf(header, px(22 * fontScale + 8)),
    )
}
