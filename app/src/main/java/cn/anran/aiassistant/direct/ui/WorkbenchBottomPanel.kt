package cn.anran.aiassistant.direct.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import android.view.Gravity
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
internal fun WorkbenchBottomPanel(
    title: String,
    onClose: () -> Unit,
    onBack: (() -> Unit)? = null,
    returnFocus: FocusRequester? = null,
    centered: Boolean = false,
    beforeClose: (() -> Boolean)? = null,
    footer: (@Composable (close: () -> Unit) -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val panels = LocalPanelCount.current
    DisposableEffect(panels) {
        if (panels != null) panels.intValue++
        onDispose { if (panels != null) panels.intValue-- }
    }
    val retainedScroll = LocalMemoryRoute.current?.scroll
    val headingFocus = remember { FocusRequester() }
    val reduced = LocalReducedMotion.current || !android.animation.ValueAnimator.areAnimatorsEnabled()
    var height by remember { mutableIntStateOf(0) }
    var drag by remember { mutableFloatStateOf(0f) }
    val settle = remember { Animatable(0f) }
    var settling by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    val visibility = remember { Animatable(if (reduced) 1f else 0f) }
    val scope = rememberCoroutineScope()

    val confirmClose by rememberUpdatedState(beforeClose)
    fun rebound() {
        val released = drag
        drag = 0f
        if (!reduced && released > 0f) {
            settling = true
            scope.launch {
                settle.snapTo(released)
                settle.animateTo(0f)
                settling = false
            }
        }
    }
    fun close() { if (!closing && confirmClose?.invoke() != false) closing = true else rebound() }
    fun back() {
        if (closing) return
        if (onBack == null) close() else onBack()
    }
    val onClosed by rememberUpdatedState(onClose)
    LaunchedEffect(closing, reduced) {
        val target = if (closing) 0f else 1f
        if (reduced) visibility.snapTo(target)
        else visibility.animateTo(target, tween(if (closing) 300 else 400))
        if (closing) onClosed()
    }
    val track = Modifier.pointerInput(closing, settling) {
        if (closing || settling) return@pointerInput
        val velocity = androidx.compose.ui.input.pointer.util.VelocityTracker()
        detectVerticalDragGestures(
            onDragStart = { velocity.resetTracking() },
            onDragCancel = ::rebound,
            onDragEnd = {
                if (dismissWorkbenchPanel(drag, height) || (drag > 20.dp.toPx() && velocity.calculateVelocity().y > 1000.dp.toPx())) close() else rebound()
            },
        ) { change, delta ->
            velocity.addPosition(change.uptimeMillis, change.position)
            change.consume()
            drag = (drag + delta).coerceAtLeast(0f)
        }
    }

    Dialog(
        onDismissRequest = ::back,
        properties = DialogProperties(usePlatformDefaultWidth = true, decorFitsSystemWindows = true),
    ) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window, centered) {
            window?.setGravity(if (centered) Gravity.CENTER else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            onDispose { }
        }
        // Use the actual native dialog's measure specs, including in split-screen.
        BoxWithConstraints(Modifier.widthIn(max = 520.dp).fillMaxWidth().safeDrawingPadding()) {
            val panelHeight = maxHeight * 0.90f
            val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            // In short or narrow windows a wrapped title can consume the body viewport.
            val scrollWholePanel = panelHeight < (128 + 40 * fontScale).dp ||
                maxWidth < (128 + 88 * fontScale).dp
            val horizontalContent = if (centered) 16.dp else 10.dp
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = panelHeight)
                    .offset {
                        val dragged = if (settling) settle.value else drag
                        IntOffset(0, (dragged + height * (1f - visibility.value)).roundToInt())
                    }
                    .graphicsLayer { alpha = visibility.value }
                    .onSizeChanged { height = it.height },
                shape = if (centered) AlertDialogDefaults.shape else androidx.compose.foundation.shape.RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = if (centered) AlertDialogDefaults.containerColor else MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Box {
                    Column(
                        if (scrollWholePanel) key(title) { Modifier.verticalScroll(retainedScroll ?: rememberScrollState()) } else Modifier,
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            Box(
                                Modifier.fillMaxWidth().height(16.dp)
                                    .then(track),
                                contentAlignment = Alignment.Center,
                            ) {
                                Surface(Modifier.size(width = 26.dp, height = 3.dp), shape = MaterialTheme.shapes.small,
                                    color = MaterialTheme.colorScheme.outline) {}
                            }
                            Row(Modifier.fillMaxWidth().then(track)
                                .padding(horizontal = if (centered) 14.dp else 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                if (onBack != null) IconButton(onClick = ::back, enabled = !closing) {
                                    Icon(JournalIcons["ChevronLeft"], "返回上一级")
                                }
                                Text(
                                    title,
                                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp)
                                        .focusRequester(headingFocus).focusable().semantics { heading() },
                                    style = if (centered) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                                )
                                IconButton(onClick = ::close, enabled = !closing) {
                                    Icon(JournalIcons["X"], "关闭$title")
                                }
                            }
                        }
                        val sectionMotion = destinationMotion(title, 205)
                        key(title) {
                            val bodyScroll = if (scrollWholePanel) Modifier else {
                                Modifier.weight(1f, fill = false).verticalScroll(retainedScroll ?: rememberScrollState())
                            }
                            Column(
                                Modifier.fillMaxWidth().then(bodyScroll).then(sectionMotion)
                                    .padding(start = horizontalContent, end = horizontalContent, top = if (centered) 12.dp else 0.dp, bottom = 8.dp),
                                content = content,
                            )
                        }
                        if (footer != null) Row(
                            Modifier.fillMaxWidth().padding(start = horizontalContent, end = horizontalContent, bottom = 12.dp),
                            horizontalArrangement = Arrangement.End,
                        ) { footer(::close) }
                    }
                    if (closing) Box(Modifier.matchParentSize().pointerInput(Unit) {
                        awaitEachGesture {
                            do {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                            } while (event.changes.any { it.pressed })
                        }
                    })
                }
            }
        }
        val focusManager = LocalFocusManager.current
        LaunchedEffect(title, returnFocus, closing) {
            if (closing) {
                focusManager.clearFocus(force = true)
                return@LaunchedEffect
            }
            withFrameNanos { }
            (returnFocus ?: headingFocus).requestFocus()
        }
    }
}

internal fun dismissWorkbenchPanel(dragPixels: Float, heightPixels: Int): Boolean =
    heightPixels > 0 && dragPixels >= heightPixels / 3f
