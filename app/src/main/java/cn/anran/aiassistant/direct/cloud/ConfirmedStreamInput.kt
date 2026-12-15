package cn.anran.aiassistant.direct.cloud

import cn.anran.aiassistant.direct.data.Coverage
import cn.anran.aiassistant.direct.data.SampleRange

/** One physical recording, shared only by its own streams on LocalStore.writes.
 * A process exit loses pending confirmations and thus keeps the original.
 */
internal class ConfirmedStreamInput {
    private var spans = emptyList<SampleRange>()
    private var prefix = 0L

    fun advance(start: Long, end: Long, sent: Long, closed: Boolean): Long? {
        if (!closed || start < 0 || end <= start || sent != end - start) return null
        spans = Coverage.merge(spans + SampleRange(start, end))
        val contiguous = spans.firstOrNull()?.takeIf { it.start == 0L }?.end ?: return null
        if (contiguous <= prefix) return null
        prefix = contiguous
        return contiguous
    }
}
