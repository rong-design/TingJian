package cn.anran.aiassistant.direct.ui

import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.util.LruCache
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import cn.anran.aiassistant.direct.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

private val artCache by lazy { LruCache<Int, ImageBitmap>(4) }
private val scenes = listOf("清晨", "白天", "黄昏", "夜晚")
internal fun hourScene(hour: Int) = when (hour) {
    in 5..9 -> 0
    in 10..15 -> 1
    in 16..18 -> 2
    else -> 3
}

@Composable internal fun ScenePicker() {
    val prefs = LocalContext.current.getSharedPreferences("appearance", 0)
    var choice by remember { mutableIntStateOf(prefs.getInt("scene", -1)) }
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            val i=choice.takeIf{it in 0..3}?:hourScene(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
            Icon(JournalIcons[listOf("Sunrise","Sun","Sunset","MoonStar")[i]], "切换首页山水",Modifier.size(20.dp))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (i in -1..3) DropdownMenuItem(
                text = { Text(scenes.getOrNull(i) ?: "跟随本地时间") },
                trailingIcon = { if (choice == i) Icon(JournalIcons["Check"], "已选") },
                onClick = {
                    choice = i
                    prefs.edit().putInt("scene", i).apply()
                    open = false
                }
            )
        }
    }
}

@Composable internal fun LandscapeArt(modifier: Modifier = Modifier) {
    val prefs = LocalContext.current.getSharedPreferences("appearance", 0)
    fun selected() = prefs.getInt("scene", -1).takeIf { it in 0..3 }
        ?: hourScene(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
    var scene by remember { mutableIntStateOf(selected()) }
    LifecycleResumeEffect(prefs) {
        scene = selected()
        val watcher=android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if(key=="scene"||key==null)scene=selected()
        }
        prefs.registerOnSharedPreferenceChangeListener(watcher)
        onPauseOrDispose { prefs.unregisterOnSharedPreferenceChangeListener(watcher) }
    }
    val bg = MaterialTheme.colorScheme.background
    val veil = if (LocalDarkAppearance.current != (scene == 3)) .50f else .06f
    Box(modifier) {
        Crossfade(scene, animationSpec = tween(if (LocalReducedMotion.current) 0 else 380), label = "四时") {
            ArtRegion(it, Modifier.fillMaxSize())
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to bg.copy(alpha = veil), .56f to bg.copy(alpha = veil * .45f), 1f to bg
        )))
    }
}

@Composable internal fun MemoryArt(index: Int, modifier: Modifier = Modifier) =
    ArtRegion(4 + Math.floorMod(index, 4), modifier)

@Suppress("DEPRECATION")
@Composable internal fun ArtRegion(key: Int, modifier: Modifier) {
    val resources = LocalContext.current.resources
    var bitmap by remember(key) { mutableStateOf<ImageBitmap?>(artCache.get(key)) }
    LaunchedEffect(key) {
        if (bitmap != null) return@LaunchedEffect
        bitmap = withContext(Dispatchers.IO) {
            synchronized(artCache) {
                artCache.get(key) ?: try {
                    resources.openRawResource(if (key < 4) R.raw.seasons else R.raw.memories).use { stream ->
                        val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: return@use null
                        try {
                            val w = decoder.width / 2
                            val h = decoder.height / 2
                            val x = key % 2 * w
                            val y = key / 2 % 2 * h
                            decoder.decodeRegion(Rect(x+3,y+3,x+w-3,y+h-3), null)
                                ?.asImageBitmap()?.also { artCache.put(key, it) }
                        } finally { decoder.recycle() }
                    }
                } catch (_: java.io.IOException) { null }
            }
        }
    }
    val reduced = LocalReducedMotion.current
    val progress = remember { Animatable(1f) }
    LaunchedEffect(bitmap, reduced) {
        if (bitmap != null && !reduced) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(if (key < 4) 620 else 550))
        } else progress.snapTo(1f)
    }
    bitmap?.let {
        Image(it, contentDescription = null, contentScale = ContentScale.Crop, modifier = modifier.graphicsLayer {
            clip = true
            alpha = progress.value
            scaleX = 1f + .026f * (1f - progress.value)
            scaleY = scaleX
        })
    } ?: Spacer(modifier)
}
