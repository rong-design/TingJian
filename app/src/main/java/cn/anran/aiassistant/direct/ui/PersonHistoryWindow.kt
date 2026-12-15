package cn.anran.aiassistant.direct.ui

import cn.anran.aiassistant.direct.data.HistoryGroup
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** SQL provides ordered candidates. Only the current transcript attribution qualifies a conversation. */
internal suspend fun personHistoryWindow(
    wanted: Int,
    initial: List<HistoryGroup>,
    readPrefix: suspend (Int) -> List<HistoryGroup>,
    matches: (String) -> Boolean,
): List<HistoryGroup> {
    require(wanted > 0)
    var width = wanted
    var candidates = initial
    val reviewed = mutableMapOf<String, Boolean>()
    while (true) {
        val visible = mutableListOf<HistoryGroup>()
        for (row in candidates) {
            currentCoroutineContext().ensureActive()
            if (reviewed.getOrPut(row.logicalId) { matches(row.logicalId) }) {
                visible.add(row)
                if (visible.size == wanted) return visible
            }
        }
        if (candidates.size < width || width == Int.MAX_VALUE) return visible
        width = (width * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        candidates = readPrefix(width)
    }
}
