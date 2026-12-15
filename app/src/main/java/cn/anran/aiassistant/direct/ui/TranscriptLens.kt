package cn.anran.aiassistant.direct.ui

import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.identity.ReadingSpeaker
import cn.anran.aiassistant.direct.identity.ReadingSpeakerKey
import cn.anran.aiassistant.direct.identity.ReadingSpeakerOption

/** View-only filtering. Context and search never change the source transcript, export or speaker assignment. */
internal fun transcriptRows(
    rows: List<Utterance>, speakers: Map<String, ReadingSpeaker>,
    speaker: ReadingSpeakerKey?, search: String, context: Boolean,
): List<Utterance> {
    val text = search.trim()
    if (context || (speaker == null && text.isEmpty())) return rows
    return rows.filter { row ->
        (speaker == null || speakers[row.id]?.key == speaker) &&
            (text.isEmpty() || row.displayText.contains(text, ignoreCase = true))
    }
}

/** Duplicate vendor numbers and unassigned turns get distinct visible choices without inferring identity. */
internal fun speakerMenuLabels(options: List<ReadingSpeakerOption>): Map<ReadingSpeakerKey, String> {
    val counts = options.groupingBy { it.speaker.filterName }.eachCount()
    val next = mutableMapOf<String, Int>()
    return options.associate { option ->
        val speaker = option.speaker
        val label = speaker.filterName
        val occurrence = next.getOrDefault(label, 0) + 1
        next[label] = occurrence
        speaker.key to if (counts[label] == 1) label else "$label · 第 ${occurrence} 组"
    }
}

/** Relative to the unfiltered order, never to another physical recording's sample clock. */
internal data class ReadingAnchor(val id: String, val ordinal: Int, val offset: Int)

internal fun nearestTurn(
    rows: List<Utterance>, order: Map<String, Int>, anchor: ReadingAnchor,
): Pair<Int, Int>? {
    if (rows.isEmpty()) return null
    val ordinal = order[anchor.id] ?: anchor.ordinal
    val index = rows.binarySearchBy(ordinal) { order.getValue(it.id) }
    if (index >= 0) return index to if (rows[index].id == anchor.id) anchor.offset else 0
    val after = -index - 1
    val nearest = when {
        after == 0 -> 0
        after == rows.size -> rows.lastIndex
        ordinal - order.getValue(rows[after - 1].id) < order.getValue(rows[after].id) - ordinal -> after - 1
        else -> after
    }
    return nearest to 0
}
