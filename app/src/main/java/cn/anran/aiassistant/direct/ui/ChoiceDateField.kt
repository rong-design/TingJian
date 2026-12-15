package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.time.YearMonth

internal data class DateChoice(val year: Int?, val month: Int, val day: Int) {
    fun date(): LocalDate? = year?.let { LocalDate.of(it, month, day) }

    fun withDate(year: Int? = this.year, month: Int = this.month): DateChoice =
        DateChoice(year, month, day.coerceAtMost(YearMonth.of(year ?: 2000, month).lengthOfMonth()))

    fun display() = if (year == null) "${month}月${day}日 · 年份未知" else date().toString()

    companion object {
        fun of(date: LocalDate) = DateChoice(date.year, date.monthValue, date.dayOfMonth)
    }
}

@Composable
internal fun ChoiceDateField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    emptyLabel: String = "未选择",
) {
    val parsed = remember(value) { runCatching { LocalDate.parse(value) }.getOrNull()?.let(DateChoice::of) }
    ChoiceDateField(label, parsed, { onChange(it?.date()?.toString().orEmpty()) }, modifier, enabled, emptyLabel)
}

@Composable
internal fun ChoiceDateField(
    label: String,
    value: DateChoice?,
    onChange: (DateChoice?) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    enabled: Boolean = true,
    emptyLabel: String = "未选择",
    unknownYear: Boolean = false,
    latest: LocalDate? = null,
    showClear: Boolean = true,
) {
    var editing by remember { mutableStateOf(false) }
    OutlinedButton(
        onClick = { editing = true }, enabled = enabled, modifier = modifier.heightIn(min = 48.dp),
    ) {
        Icon(Icons.Outlined.CalendarToday, contentDescription = null)
        Text("$label  ${value?.display() ?: emptyLabel}", Modifier.padding(start = 8.dp))
    }
    if (editing && enabled) {
        val today = LocalDate.now()
        val numberOfYears = latest?.year ?: 9999
        var date by remember { mutableStateOf(value ?: DateChoice.of(today).let { if (unknownYear) it.copy(year = null) else it }) }
        var group by remember { mutableStateOf((date.year ?: today.year) / 10) }
        val first = maxOf(1, group * 10)
        val last = minOf(first / 10 * 10 + 9, numberOfYears)
        val selected = date.date()
        val valid = (date.year != null || unknownYear) && (latest == null || selected == null || !selected.isAfter(latest))
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(label) },
            text = {
                FormBody {
                    Text(date.display(), color = MaterialTheme.colorScheme.primary)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val ranges = (0..numberOfYears / 10).toList()
                        DateChoices("年份范围", ranges, group, Modifier.weight(1f), format = {
                            "${maxOf(1, it * 10)}–${minOf(it * 10 + 9, numberOfYears)}"
                        }) { next ->
                            group = next
                            val currentYear = date.year
                            if (currentYear != null) date = date.withDate(year = currentYear.coerceIn(maxOf(1, next * 10), minOf(numberOfYears, next * 10 + 9)))
                        }
                        val years = (first..last).toList().let { if (unknownYear) listOf(0) + it else it }
                        DateChoices("年份", years, date.year ?: 0, Modifier.weight(1f), format = { if (it == 0) "未知" else "$it 年" }) {
                            date = date.withDate(year = it.takeIf { year -> year != 0 })
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DateChoices("月", (1..12).toList(), date.month, Modifier.weight(1f), format = { "$it 月" }) {
                            date = date.withDate(month = it)
                        }
                        val days = (1..YearMonth.of(date.year ?: 2000, date.month).lengthOfMonth()).toList()
                        DateChoices("日", days, date.day, Modifier.weight(1f), format = { "$it 日" }) { date = date.copy(day = it) }
                    }
                    if (!valid) Text("日期超出可选范围", color = MaterialTheme.colorScheme.error)
                    if (showClear && value != null) TextButton(onClick = { onChange(null); editing = false }) { Text("清空日期") }
                }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } },
            confirmButton = { TextButton(enabled = valid, onClick = { onChange(date); editing = false }) { Text("选用此日期") } },
        )
    }
}

@Composable
private fun DateChoices(
    label: String,
    options: List<Int>,
    selected: Int,
    modifier: Modifier,
    format: (Int) -> String,
    onSelect: (Int) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier, horizontalAlignment = Alignment.Start) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(format(selected), textAlign = TextAlign.Center)
        }
    }
    if (expanded) {
        val list = rememberLazyListState(initialFirstVisibleItemIndex = options.indexOf(selected).coerceAtLeast(0))
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text(label) },
            text = {
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp), state = list) {
                    items(options) { item ->
                        RadioOption(format(item), selected = item == selected, onClick = { expanded = false; onSelect(item) })
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = false }) { Text("取消") } },
        )
    }
}
