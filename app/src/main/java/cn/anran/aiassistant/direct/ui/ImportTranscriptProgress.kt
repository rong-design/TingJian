package cn.anran.aiassistant.direct.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.anran.aiassistant.direct.cloud.UploadProgress
import cn.anran.aiassistant.direct.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

private fun offline(context: Context) = callbackFlow {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { trySend(false) }
        override fun onLost(network: Network) { trySend(manager?.activeNetwork == null) }
    }
    val registered = manager != null && runCatching {
        manager.registerDefaultNetworkCallback(callback)
        trySend(manager.activeNetwork == null)
    }.isSuccess
    if (!registered) trySend(false)
    awaitClose { if (registered) runCatching { manager?.unregisterNetworkCallback(callback) } }
}.distinctUntilChanged()

/** An inline view of one logical recording. No UI-driven polling or automatic retry. */
@Composable
internal fun ImportTranscriptProgress(
    logical: String, generation: Long, queue: Boolean = false, onSettings: (() -> Unit)? = null,
) {
    key(logical, generation) { ProgressContent(logical, generation, queue, onSettings) }
}

@Composable
private fun ProgressContent(logical: String, generation: Long, queue: Boolean, onSettings: (() -> Unit)?) {
    val app = LocalContext.current.applicationContext
    val result by remember(app) { ImportProcessingRepository.observe(app, logical, generation) }
        .collectAsStateWithLifecycle(initialValue = null)
    val snapshot = result?.getOrNull()
    if (snapshot == null) {
        if (result?.isFailure == true && onSettings != null) Text("暂时无法读取转写状态", style = MaterialTheme.typography.bodySmall)
        return
    }
    val active = snapshot.phase in setOf(ImportPhase.RUNNING, ImportPhase.WAITING, ImportPhase.QUERYING)
    val disconnected = if (active) remember(app) { offline(app) }.collectAsStateWithLifecycle(initialValue = false).value else false
    val upload = if (active) remember(logical) { UploadProgress.fraction(logical) }.collectAsStateWithLifecycle(initialValue = null).value else null
    val display = transcriptProgress(snapshot, upload, disconnected, queue) ?: return
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var notice by remember(snapshot) { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(display.text, style = MaterialTheme.typography.bodySmall,
            color = if (display.blocked) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { if (onSettings != null && upload == null) liveRegion = LiveRegionMode.Polite })
        if (onSettings != null || queue) {
            val bar = Modifier.fillMaxWidth().padding(top = 6.dp)
            val fraction = display.fraction
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = bar)
            else if (display.indeterminate && !LocalReducedMotion.current) LinearProgressIndicator(bar)
        }
        if (onSettings != null && !disconnected) {
            val action = snapshot.actions.firstOrNull()
            if (action != null) TextButton(enabled = !busy, onClick = {
                if (action == ImportRecoveryAction.CHECK_AUTHORIZATION) onSettings()
                else if (!busy) {
                    busy = true
                    scope.launch {
                        try {
                            notice = withContext(Dispatchers.IO) {
                                ImportProcessingRepository.recover(app, logical, generation, action)
                            }
                        } catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { notice = "状态已变化，请稍后再试" }
                        finally { busy = false }
                    }
                }
            }) { Text(if (busy) "正在恢复" else action.label) }
            if (notice.isNotEmpty()) Text(notice, style = MaterialTheme.typography.bodySmall)
        }
    }
}
