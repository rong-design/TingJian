package cn.anran.aiassistant.direct.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private const val TOP = "↑"

internal fun directoryOffsets(groups: Map<String, Int>, intro: Boolean): Map<String, Int> = buildMap {
    var offset = 0
    if (intro) put(TOP, offset++)
    for ((letter, count) in groups) {
        put(letter, offset)
        offset += count + 1 // sticky heading and rows
    }
}

internal fun directoryIndexAt(y: Float, height: Int, count: Int): Int {
    require(count > 0)
    return (y / height.coerceAtLeast(1) * count).toInt().coerceIn(0, count - 1)
}

@Composable
internal fun DirectoryIndex(offsets: Map<String, Int>, state: LazyListState) {
    val letters = remember(offsets) { offsets.keys.toList() }
    var choose by remember { mutableStateOf(false) }
    var preview by remember(offsets) { mutableStateOf<String?>(null) }
    var held by remember(offsets) { mutableStateOf(false) }
    val active by remember(state, offsets) {
        derivedStateOf {
            val first = state.firstVisibleItemIndex
            offsets.entries.lastOrNull { it.value <= first }?.key
        }
    }
    fun jump(label: String) {
        state.requestScrollToItem(offsets.getValue(label))
    }
    LaunchedEffect(held, preview) {
        if (!held && preview != null) { delay(380); preview = null }
    }
    BoxWithConstraints(Modifier.width(40.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
        val minimum = with(LocalDensity.current) { 15.sp.toDp() }
        val cell = minOf(maxHeight / letters.size, maxOf(24.dp, minimum))
        if (cell < minimum) {
            TextButton(onClick = { choose = true }, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.semantics { contentDescription = "按字母定位" }) { Text("A–Z", fontSize = 11.sp) }
        } else {
            Column(Modifier.fillMaxWidth().height(cell * letters.size)
                .clearAndSetSemantics {
                    contentDescription = "按字母定位"
                    role = Role.Button
                    onClick("选择字母") { choose = true; true }
                }
                .pointerInput(state, offsets, cell) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        var previous = -1
                        fun select(y: Float) {
                            val slot = directoryIndexAt(y, size.height, letters.size)
                            if (slot != previous) {
                                previous = slot
                                preview = letters[slot]
                                jump(letters[slot])
                            }
                        }
                        try {
                            held = true
                            select(down.position.y)
                            down.consume()
                            while (true) {
                                val move = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!move.pressed || move.isConsumed) break
                                select(move.position.y)
                                move.consume()
                            }
                        } finally { held = false }
                    }
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                for (letter in letters) {
                    val selected = (preview ?: active) == letter
                    Box(Modifier.weight(1f).width(cell).then(
                        if (selected) Modifier.background(MaterialTheme.colorScheme.primary, CircleShape) else Modifier
                    ), contentAlignment = Alignment.Center) {
                        Text(letter, fontSize = 11.sp, lineHeight = 13.sp, maxLines = 1,
                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary)
                    }
                }
            }
            preview?.let { letter ->
                Box(Modifier.offset(x = (-60).dp).wrapContentSize(unbounded = true).size(64.dp)
                    .background(MaterialTheme.colorScheme.primaryContainer, CircleShape).clearAndSetSemantics {},
                    contentAlignment = Alignment.Center) {
                    Text(letter, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            }
        }
    }
    if (choose) AlertDialog(
        onDismissRequest = { choose = false }, title = { Text("按字母定位") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (row in letters.chunked(3)) Row(Modifier.fillMaxWidth()) {
                    for (letter in row) TextButton(onClick = { choose = false; jump(letter) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) {
                        Text(if (letter == TOP) "顶部" else letter)
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }, confirmButton = { TextButton(onClick = { choose = false }) { Text("取消") } }
    )
}
