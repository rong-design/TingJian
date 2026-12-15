package cn.anran.aiassistant.direct.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner

internal val LocalReducedMotion = staticCompositionLocalOf { false }

internal class MotionPreference(val reduced: Boolean, val update: (Boolean) -> Unit)

@Composable
internal fun rememberMotionPreference(): MotionPreference {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("appearance", 0) }
    var reduced by remember(prefs) { mutableStateOf(prefs.getBoolean("reduce_motion", false)) }
    return MotionPreference(reduced) { next ->
        prefs.edit().putBoolean("reduce_motion", next).apply()
        reduced = next
    }
}

/** Animate each new, verified event once while visible. The event itself controls the displayed state. */
@Composable
internal fun confirmedMotion(event: Any?, millis: Int): Modifier {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateFlow.collectAsState()
    val active = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val reduced = LocalReducedMotion.current
    val seen = remember { LinkedHashSet<Any>().apply { event?.let(::add) } }
    val progress = remember { Animatable(1f) }
    LaunchedEffect(event, active, reduced) {
        progress.snapTo(1f)
        if (event == null || !seen.add(event)) return@LaunchedEffect
        if (seen.size > 64) seen.remove(seen.first())
        if (!active || reduced || !ValueAnimator.areAnimatorsEnabled()) return@LaunchedEffect
        progress.snapTo(0f)
        progress.animateTo(1f, tween(millis))
    }
    return Modifier.graphicsLayer {
        val amount = if (active && !reduced) progress.value else 1f
        alpha = 0.76f + amount * .24f
        translationY = (1f - amount) * 4.dp.toPx()
    }
}

internal data class MotionDestination(val id: Any, val depth: Int) {
    fun directionFrom(previous: MotionDestination): Int = when {
        this == previous -> 0
        id is Int && previous.id is Int && id != previous.id -> id.compareTo(previous.id)
        depth < previous.depth -> -1
        else -> 1
    }
}

// 人物页自行跟踪列表、档案和资料分区。顶栏稍后收到的标题变化不能再推动整个页面。
internal fun shellMotionDepth(page: Int, depth: Int) = if (page == 3) 0 else depth

@Composable
internal fun destinationMotion(destination: Any, millis: Int, depth: Int = 0): Modifier {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (LocalReducedMotion.current || !ValueAnimator.areAnimatorsEnabled() ||
        !lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return Modifier

    // 旧绘制指令可能仍引用被复用的子图层。只移动当前页，不捕获或重放退出页。
    val target = MotionDestination(destination, depth)
    val last = remember { arrayOf(target) }
    val direction = remember(target) { target.directionFrom(last[0]) }
    SideEffect { last[0] = target }
    if (direction == 0) return Modifier
    val progress = remember(target) { Animatable(0f) }
    LaunchedEffect(target) { progress.animateTo(1f, tween(millis)) }
    return Modifier.graphicsLayer {
        val remaining = 1f - progress.value
        alpha = 1f - remaining * .22f
        translationX = direction * remaining * 14.dp.toPx()
    }
}
