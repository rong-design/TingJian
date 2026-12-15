package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.domain.PersonRepository

internal const val PERSON_USAGE_WINDOW = 30L * 24 * 60 * 60 * 1000

internal fun matchesPerson(person: Person, query: String, phone: String?): Boolean {
    if (PersonRepository.matches(person, query)) return true
    val digits = query.filter(Char::isDigit)
    return digits.isNotEmpty() && query.all { it.isDigit() || it in " +()-" } &&
        phone?.filter(Char::isDigit)?.contains(digits) == true
}

// The incoming order is already pinyin + stable ID. A stable sort uses that order for ties.
internal fun frequentPeople(sorted: List<Person>, counts: Map<String, Long>): List<Person> =
    sorted.filter { (counts[it.id] ?: 0) > 0 && !it.deleted && it.mergedInto == null }
        .sortedByDescending { counts[it.id] }.take(6)

/** Local, generation-scoped activity. Store opaque IDs only. A picker preview or cancellation never counts. */
internal object PersonUsage {
    private fun prefs(context: Context) = context.getSharedPreferences("settings", 0)
    private fun key(generation: Long) = "person-choices:$generation"
    private fun recent(context: Context, generation: Long, now: Long) =
        prefs(context).getStringSet(key(generation), emptySet()).orEmpty().filterTo(mutableSetOf()) {
            it.substringBefore(':').toLongOrNull()?.let { time -> time in (now-PERSON_USAGE_WINDOW)..now } == true
        }

    @Synchronized fun record(context: Context, generation: Long, ids: Set<String>) {
        if (ids.isEmpty() || prefs(context).getLong("generation", 0) != generation) return
        val now = System.currentTimeMillis()
        val events = recent(context, generation, now)
        ids.forEach { events.add("$now:$it") }
        prefs(context).edit().putStringSet(key(generation), events).apply()
    }

    @Synchronized fun counts(context: Context, generation: Long, now: Long): Map<String, Long> =
        recent(context, generation, now).groupingBy { it.substringAfter(':') }.eachCount().mapValues { it.value.toLong() }
}
