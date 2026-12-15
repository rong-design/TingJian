package cn.anran.aiassistant.direct.domain

import org.json.JSONObject

/** Both the system service and remembered names use the same rounded cell as the history row. */
internal object PlaceNames {
    private val cellPattern = Regex("""(-?\d{1,2}\.\d{3}), (-?\d{1,3}\.\d{3})""")
    fun coordinates(cell: String): Pair<Double, Double>? {
        val match = cellPattern.matchEntire(cell) ?: return null
        val lat = match.groupValues[1].toDoubleOrNull() ?: return null
        val lon = match.groupValues[2].toDoubleOrNull() ?: return null
        return if (lat in -90.0..90.0 && lon in -180.0..180.0) lat to lon else null
    }

    data class AddressParts(
        val city: String? = null, val district: String? = null, val road: String? = null,
        val number: String? = null, val feature: String? = null, val line: String? = null,
        val country: String? = null, val province: String? = null,
    )

    private val spaces = Regex("""[\p{C}\p{Z}\s]+""")
    private fun clean(text: String?) = text.orEmpty().replace(spaces, " ").trim()
        .takeUnless { it.equals("null", true) || it == "未知" }.orEmpty()

    fun shortName(parts: AddressParts): String? {
        val city = clean(parts.city)
        val district = clean(parts.district)
        val road = clean(parts.road)
        val number = clean(parts.number)
        val region = listOf(clean(parts.country), clean(parts.province), city, district)
        val feature = clean(parts.feature).takeIf {
            it !in region && it != road && it != number && it.any(Char::isLetter) &&
                !it.matches(Regex("""\d+号?"""))
        }.orEmpty()
        var line = clean(parts.line)
        for (prefix in region) if (prefix.isNotEmpty() && line.length > prefix.length)
            line = line.removePrefix(prefix).trimStart(' ', ',', '，')
        val street = if (road.isBlank() || road.endsWith(number)) road else road + number
        val detail = when {
            feature.isNotBlank() && (street.isBlank() || feature.contains(street)) -> feature
            street.isNotBlank() && feature.isNotBlank() && !street.contains(feature) -> "$street · $feature"
            street.isNotBlank() -> street
            line !in region && line.any(Char::isLetter) -> line
            else -> ""
        }
        val area = district.ifBlank { city }
        val result = when {
            detail.isBlank() -> if (city.isNotEmpty() && !area.contains(city)) city + area else area
            area.isBlank() || detail.contains(area) -> detail
            else -> "$area · $detail"
        }
        return result.take(48).trim().takeIf { it.any(Char::isLetter) }
    }

    fun live(info: JSONObject) = info.optString("source") in setOf("MANUAL","AUTO") && !info.optBoolean("manual")

    fun pending(info: JSONObject, cell: String) = live(info) &&
        info.optString("cell") == cell && info.optString("place") == cell

    // An automatic name may arrive while a user is editing a time or a handwritten label.
    // Only the placeholder's replacement can be rebased. All other edits require reloading.
    fun automaticChange(old: String?, current: String?): Boolean {
        if (old == null || current == null) return false
        val before = JSONObject(old)
        val after = JSONObject(current)
        val cell = before.optString("cell")
        return coordinates(cell) != null && pending(before,cell) && live(after) &&
            after.optString("place").isNotBlank() &&
            after.put("place",cell).toString() == before.toString()
    }
}

/** Process-only cache, with a short negative TTL for a missing or unavailable provider. */
internal class PlaceCache(private val limit: Int = 48) {
    data class Entry(val label: String?, val expires: Long)
    private val entries = LinkedHashMap<Pair<Long, String>, Entry>(limit, 0.75f, true)
    @Synchronized fun read(generation: Long, cell: String, now: Long) =
        entries[generation to cell]?.takeIf { now < it.expires }
    @Synchronized fun put(generation: Long, cell: String, label: String?, now: Long) {
        entries[generation to cell] = Entry(label, now + if (label == null) 60_000L else 21_600_000L)
        while (entries.size > limit) entries.remove(entries.keys.first())
    }
    @Synchronized fun clear() = entries.clear()
}
