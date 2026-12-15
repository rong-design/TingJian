package cn.anran.aiassistant.direct.sheets

import okhttp3.HttpUrl

/** Bound by encoded bytes, not Kotlin character counts. No cell values or personal labels go in a marker. */
internal object SheetBatches {
    const val MAX_BYTES = 1_800_000
    private const val MAX_RANGES = 80
    private const val MAX_URL = 7_680
    private const val MAX_GROUPS = 10

    fun ranges(id: String, requested: List<String>): Sequence<List<String>> = sequence {
        val base = HttpUrl.Builder().scheme("https").host("sheets.googleapis.com")
            .addPathSegments("v4/spreadsheets").addPathSegment(id).addPathSegment("values:batchGet").build()
        var start = 0
        var length = base.toString().length
        for ((index, range) in requested.withIndex()) {
            val extra = base.newBuilder().addQueryParameter("ranges", range).build().toString().length - base.toString().length
            require(range.isNotBlank() && base.toString().length + extra <= MAX_URL) { "SHEETS_BATCH_TOO_LARGE" }
            if (index - start >= MAX_RANGES || length + extra > MAX_URL) {
                yield(requested.subList(start, index))
                start = index
                length = base.toString().length
            }
            length += extra
        }
        if (start < requested.size) yield(requested.subList(start, requested.size))
    }

    /** Each encoded group is one [appendCells,addNamedRange] array. Never split a group. */
    fun writes(groups: List<SheetsGroup>, encodedLength: (SheetsGroup) -> Int): Sequence<List<SheetsGroup>> = sequence {
        val overhead = """{"requests":[]}""".length
        var size = overhead
        var start = 0
        for ((index, group) in groups.withIndex()) {
            val bytes = encodedLength(group) - 2
            require(bytes in 1..MAX_BYTES - overhead) { "SHEETS_BATCH_TOO_LARGE" }
            if (index - start >= MAX_GROUPS || size + 1 + bytes > MAX_BYTES && start < index) {
                yield(groups.subList(start, index))
                start = index
                size = overhead
            }
            size += bytes + (if (index > start) 1 else 0)
        }
        if (start < groups.size) yield(groups.subList(start, groups.size))
    }
}

/** Reserve a slot only when dispatch is due. Waiting uploads take precedence over background refresh. */
internal class SheetRequestPacer(
    private val now: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val regular = ArrayDeque<Any>()
    private val background = ArrayDeque<Any>()
    private var last: Long? = null

    fun await(active: () -> Boolean, lowPriority: Boolean) {
        val slot = Any()
        val queue = if (lowPriority) background else regular
        synchronized(this) { queue.addLast(slot) }
        try {
            while (true) {
                check(active()) { "SHEETS_ACCESS_CHANGED" }
                val wait = synchronized(this) {
                    val time = now()
                    val remaining = last?.let { 1_100_000_000L - (time - it) } ?: 0L
                    if ((regular.firstOrNull() ?: background.firstOrNull()) === slot && remaining <= 0L) {
                        last = time
                        return
                    }
                    (remaining / 1_000_000L).coerceIn(5L, 100L)
                }
                pause(wait)
            }
        } finally {
            synchronized(this) { queue.remove(slot) }
        }
    }
}
