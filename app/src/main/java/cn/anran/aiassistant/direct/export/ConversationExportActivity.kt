package cn.anran.aiassistant.direct.export

import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Bundle
import android.os.Handler
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

private const val pickerKeyPrefix = "conversation-export-"
private const val resultStateKey = "conversation-export-result-keys"

internal data class ConversationPickerRequest<T>(val key: String, val value: T)

/** Main-thread state. Every launch receives its own registry key, including after cancellation. */
internal class ConversationPickerRequests<T> {
    private val request = MutableStateFlow<ConversationPickerRequest<T>?>(null)
    val pending = request.asStateFlow()
    private var launched = false

    fun offer(value: T) {
        check(request.value == null)
        launched = false
        request.value = ConversationPickerRequest("$pickerKeyPrefix${UUID.randomUUID()}", value)
    }

    fun launchOnce(key: String, ready: (T) -> Boolean = { true }, onExpired: (T) -> Unit = {}): Boolean {
        val waiting = request.value ?: return false
        if (waiting.key != key || launched) return false
        if (!ready(waiting.value)) {
            abandon()
            onExpired(waiting.value)
            return false
        }
        launched = true
        return true
    }

    fun takeResult(key: String): T? {
        val waiting = request.value ?: return null
        if (!launched || waiting.key != key) return null
        return abandon()
    }

    fun abandon(): T? {
        val previous = request.value
        launched = false
        request.value = null
        return previous?.value
    }
}

/** Opaque routing keys are enough to drain results, even without a surviving export request. */
internal class ConversationExportResultKeys(restored: List<String> = emptyList()) {
    private val keys = restored.filterTo(linkedSetOf()) { key ->
        key.startsWith(pickerKeyPrefix) && runCatching {
            UUID.fromString(key.removePrefix(pickerKeyPrefix)).toString() == key.removePrefix(pickerKeyPrefix)
        }.getOrDefault(false)
    }

    fun launching(key: String) { keys.add(key) }
    fun completed(key: String) { keys.remove(key) }
    fun snapshot(): ArrayList<String> = ArrayList(keys)
}

internal enum class ConversationExportPhase { IDLE, PREPARING, CHOOSING, SAVING }
internal data class ConversationExportUiState(val phase: ConversationExportPhase = ConversationExportPhase.IDLE, val message: String? = null)

/** Retain requests across configuration changes without saving any export content in a Bundle. */
internal class ConversationExportActivityState : ViewModel() {
    private val requests = ConversationPickerRequests<ConversationExportSave>()
    val pickerRequests = requests.pending
    private val progress = MutableStateFlow(ConversationExportUiState())
    val state = progress.asStateFlow()
    private var preparing: Job? = null
    private var preparationVersion = 0L

    fun prepare(context: Context, stamp: ConversationExportStamp, selection: ConversationExportSelection, format: ConversationExportFormat,
                preview: PreparedConversationExport? = null) {
        if (progress.value.phase != ConversationExportPhase.IDLE) return
        val app = context.applicationContext
        val version = ++preparationVersion
        progress.value = ConversationExportUiState(ConversationExportPhase.PREPARING)
        val unowned = AtomicReference<ConversationExportSave?>()
        preparing = viewModelScope.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    ConversationExportSave.prepare(app, stamp, selection, format, preview).also(unowned::set)
                }
                if (version != preparationVersion) return@launch
                progress.value = ConversationExportUiState(ConversationExportPhase.CHOOSING)
                requests.offer(prepared)
                unowned.set(null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (version != preparationVersion) return@launch
                val message = if (error is IllegalStateException || error is IllegalArgumentException) error.message else null
                progress.value = ConversationExportUiState(message = message?.takeIf { it in preparationMessages } ?: "无法生成导出文件，请核对内容和可用空间")
            } finally {
                unowned.getAndSet(null)?.let { unused -> withContext(NonCancellable + Dispatchers.IO) { unused.discard() } }
            }
        }
    }

    fun beginPicker(context: Context, key: String) = requests.launchOnce(key, { it.isReadyToChoose(context) }) { expired ->
        expired.discard()
        progress.value = ConversationExportUiState(message = ConversationSaveResult.EXPIRED.message)
    }

    fun onPickerResult(context: Context, key: String, destination: NewConversationDocument?) {
        val prepared = requests.takeResult(key) ?: return
        val app = context.applicationContext
        progress.value = ConversationExportUiState(ConversationExportPhase.SAVING)
        val job = viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { prepared.finish(app, destination) }
                progress.value = ConversationExportUiState(message = result.message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                progress.value = ConversationExportUiState(message = ConversationSaveResult.WRITE_FAILED.message)
            }
        }
        job.invokeOnCompletion { prepared.discard() }
    }

    fun onPickerUnavailable(key: String) {
        val prepared = requests.takeResult(key) ?: return
        prepared.discard()
        progress.value = ConversationExportUiState(message = "此设备无法打开系统文件选择器")
    }

    fun cancelSelection() {
        if (progress.value.phase == ConversationExportPhase.SAVING) return
        preparationVersion++
        preparing?.cancel()
        preparing = null
        requests.abandon()?.discard()
        progress.value = ConversationExportUiState()
    }

    override fun onCleared() {
        requests.abandon()?.discard()
    }

    private companion object {
        val preparationMessages = setOf(
            "当前范围没有可导出的转写", "没有可导出的纪要", "没有可导出的纪要内容", "纪要版本已变化，请重新打开",
            "纪要不可读，请重新打开核对", "本次会话没有可导出的待办", "没有可导出的章节", "章节版本已变化，请重新打开",
            "导图版本已变化，请重新打开", "导图过大，单张 PNG 无法清晰显示全部节点。请导出 OPML。",
            "会话已不存在", "数据空间已变化，请重新导出",
        )
    }
}

/** Registration is per launch. A restored registry can route the same key to a new Activity instance. */
internal fun bindConversationExportPicker(activity: ComponentActivity, state: ConversationExportActivityState) {
    val restoredKeys = activity.savedStateRegistry.consumeRestoredStateForKey(resultStateKey)?.getStringArrayList("keys").orEmpty()
    val resultKeys = ConversationExportResultKeys(restoredKeys)
    val launchers = mutableMapOf<String, ActivityResultLauncher<ConversationExportSave>>()
    val main = Handler(activity.mainLooper)
    fun retire(key: String) {
        resultKeys.completed(key)
        launchers.remove(key)?.unregister()
    }
    fun register(key: String): ActivityResultLauncher<ConversationExportSave>? {
        launchers[key]?.let { return it }
        var delivered = false
        val launcher = activity.activityResultRegistry.register(key, ConversationDocumentPicker()) { destination ->
            delivered = true
            resultKeys.completed(key)
            try { state.onPickerResult(activity.applicationContext, key, destination) }
            finally { main.post { retire(key) } }
        }
        if (delivered) {
            launcher.unregister()
            return null
        }
        launchers[key] = launcher
        return launcher
    }
    activity.savedStateRegistry.registerSavedStateProvider(resultStateKey) {
        Bundle().apply { putStringArrayList("keys", resultKeys.snapshot()) }
    }
    activity.lifecycle.addObserver(object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            launchers.values.forEach { it.unregister() }
            launchers.clear()
        }
    })
    resultKeys.snapshot().forEach(::register)
    activity.lifecycleScope.launch {
        activity.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            state.pickerRequests.collect { pending ->
                if (pending != null && state.beginPicker(activity.applicationContext, pending.key)) {
                    try {
                        val launcher = register(pending.key) ?: return@collect
                        resultKeys.launching(pending.key)
                        launcher.launch(pending.value)
                    } catch (_: ActivityNotFoundException) {
                        retire(pending.key); state.onPickerUnavailable(pending.key)
                    } catch (_: IllegalStateException) {
                        retire(pending.key); state.onPickerUnavailable(pending.key)
                    } catch (_: SecurityException) {
                        retire(pending.key); state.onPickerUnavailable(pending.key)
                    }
                }
            }
        }
    }
}
