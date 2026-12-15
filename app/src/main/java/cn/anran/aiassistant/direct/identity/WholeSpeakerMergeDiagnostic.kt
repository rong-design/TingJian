package cn.anran.aiassistant.direct.identity

import org.json.JSONObject

/** Aggregate counters from the last completed local pass. */
internal object WholeSpeakerMergeDiagnostic {
    enum class Field(val key: String) {
        UNLOCATED_TURNS("unlocated_turns"),
        BELOW_MINIMUM("isolated_turns_below_minimum"),
        MISSING_PROBE("missing_probe"),
        INCOMPLETE_COMPARISON("incomplete_comparison"),
        NO_REFERENCE("no_reference"),
        LOW_SIMILARITY("low_similarity"),
        AMBIGUOUS("ambiguous"),
        ATTACHED("attached"),
    }

    fun encode(counts: Map<Field, Int>) = JSONObject().apply {
        for (field in Field.entries) put(field.key, counts[field] ?: 0)
    }

    fun matchesPlan(report: JSONObject?, plan: Map<Field, Int>): Boolean =
        report != null && export(report) != null && plan.all { (field, count) -> report.opt(field.key) == count }

    fun export(value: JSONObject): JSONObject? {
        val counts = mutableMapOf<Field, Int>()
        for (field in Field.entries) {
            val count = value.opt(field.key) as? Int ?: return null
            if (count < 0) return null
            counts[field] = count
        }
        return encode(counts)
    }
}
