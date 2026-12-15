package cn.anran.aiassistant.direct.export

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.maintenance.MaintenanceFiles
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal enum class ConversationSaveResult(val message: String) {
    SAVED("已保存导出文件"),
    CANCELLED("已取消导出"),
    EXPIRED("导出请求已失效，请重新导出"),
    DESTINATION_UNAVAILABLE("无法确认保存位置是新文件，请重新选择"),
    WRITE_FAILED("导出未完成，请检查保存位置和可用空间"),
    INCOMPLETE_DOCUMENT("导出未完成，所选位置可能留有不完整文件"),
}

internal class NewConversationDocument private constructor(val uri: Uri) {
    companion object {
        fun parse(resultCode: Int, intent: Intent?): NewConversationDocument? =
            intent?.data?.takeIf { resultCode == Activity.RESULT_OK }?.let(::NewConversationDocument)
    }
}

internal class ConversationDocumentPicker : ActivityResultContract<ConversationExportSave, NewConversationDocument?>() {
    override fun createIntent(context: Context, input: ConversationExportSave): Intent =
        ActivityResultContracts.CreateDocument(input.format.mimeType).createIntent(context, input.suggestedName)

    override fun parseResult(resultCode: Int, intent: Intent?): NewConversationDocument? =
        NewConversationDocument.parse(resultCode, intent)
}

/** A single-use handle. The caller keeps it only while its system document request is pending. */
internal class ConversationExportSave private constructor(
    private val source: File,
    private val stamp: ConversationExportStamp,
    val format: ConversationExportFormat,
    val suggestedName: String,
) {
    private val handled = AtomicBoolean(false)

    fun discard() {
        if (handled.compareAndSet(false, true)) source.delete()
    }

    fun share(context: Context, ticket: Long) = publishClipboard(ticket) {
        check(isReadyToChoose(context))
        check(handled.compareAndSet(false, true))
        try {
            val app = context.applicationContext
            val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.conversation-exports", source, suggestedName)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = format.mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = android.content.ClipData.newRawUri(suggestedName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            sharedFiles[source] = {
                runCatching { app.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                source.delete()
            }
            context.startActivity(Intent.createChooser(send, "分享给"))
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ sharedFiles.remove(source)?.invoke() }, 30 * 60_000L)
        } catch (error: Exception) {
            sharedFiles.remove(source)?.invoke() ?: source.delete()
            throw error
        }
    }

    fun isReadyToChoose(context: Context): Boolean = !handled.get() && !OperationGate.busy && source.isFile &&
        runCatching { ConversationExportRepository.checkCurrent(context, stamp) }.isSuccess

    /** Call on an I/O thread after this handle's picker returns. Null discards the private file. */
    fun finish(context: Context, destination: NewConversationDocument?): ConversationSaveResult {
        if (!handled.compareAndSet(false, true)) return ConversationSaveResult.EXPIRED
        try {
            val uri = destination?.uri ?: return ConversationSaveResult.CANCELLED
            if (uri.scheme != ContentResolver.SCHEME_CONTENT || !DocumentsContract.isDocumentUri(context, uri)) {
                return ConversationSaveResult.DESTINATION_UNAVAILABLE
            }
            val write = AndroidDocumentWrite()
            return deliveries.deliver(verify = {
                ConversationExportRepository.checkCurrent(context, stamp)
                check(LocalStore.get(context).business().hasGroup(stamp.logicalId) > 0 && source.isFile)
            }, cancel = write::cancel) { current ->
                copyToNewExportDocument(source, current) { write.open(context.contentResolver, uri, current) }
            }
        } catch (_: IllegalStateException) {
            return ConversationSaveResult.EXPIRED
        } catch (_: SecurityException) {
            return ConversationSaveResult.DESTINATION_UNAVAILABLE
        } finally {
            source.delete()
        }
    }

    companion object {
        private val deliveries = ConversationExportDeliveries()

        fun prepare(context: Context, stamp: ConversationExportStamp, selection: ConversationExportSelection, format: ConversationExportFormat,
                    preview: PreparedConversationExport? = null): ConversationExportSave {
            val content = if (selection is ConversationExportSelection.Minutes && selection.external) {
                val current = ConversationExportRepository.prepare(context, stamp, selection)
                check(preview == null || current == preview) { "简报内容已变化，请重新核对" }
                check((current.content as ConversationExportContent.Text).briefItems.any { it.id !in selection.omitted }) {
                    "请选择要分享的内容"
                }
                current
            } else preview ?: ConversationExportRepository.prepare(context, stamp, selection)
            require(content.stamp == stamp)
            val label = when (selection) {
                is ConversationExportSelection.Transcript -> "转写"
                is ConversationExportSelection.Minutes -> if (selection.external) "对外简报" else "纪要"
                ConversationExportSelection.Tasks -> "待办"
                is ConversationExportSelection.Chapters -> "章节"
                is ConversationExportSelection.Map -> "导图"
            }
            val time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss", Locale.ROOT))
            val name = "听见-$label-$time.${format.extension}"
            return ConversationExportSave(ConversationExportRepository.generate(context, content, format), stamp, format, name)
        }

        /** A picker result restored after process death has no private handle. */
        fun discardPreviousProcessFiles(context: Context) {
            runCatching {
                val directory = ConversationExportRepository.exportCache(context)
                MaintenanceFiles.removeChild(context.cacheDir.canonicalFile, directory)
            }
        }

        private val clipboardGeneration = java.util.concurrent.atomic.AtomicLong()
        private val sharedFiles = ConcurrentHashMap<File, () -> Unit>()
        fun clipboardTicket() = clipboardGeneration.get()

        fun publishClipboard(ticket: Long, publish: () -> Unit) = OperationGate.shared {
            check(ticket == clipboardGeneration.get()) { "EXPORT_EXPIRED" }
            publish()
        }

        fun cancelForMaintenance() {
            clipboardGeneration.incrementAndGet()
            deliveries.cancelAll()
            sharedFiles.keys.forEach { sharedFiles.remove(it)?.invoke() }
        }
    }
}

/** Only validation and registration use a lease. A provider can block without holding off maintenance. */
internal class ConversationExportDeliveries {
    private class Active(val cancel: () -> Unit) {
        val cancelled = AtomicBoolean(false)
    }

    private val active = ConcurrentHashMap.newKeySet<Active>()

    fun <T> deliver(verify: () -> Unit, cancel: () -> Unit, deliver: (() -> Boolean) -> T): T {
        val entry = Active(cancel)
        val epoch = OperationGate.shared {
            verify()
            active.add(entry)
            OperationGate.epoch.get()
        }
        try {
            return deliver {
                !entry.cancelled.get() && !OperationGate.busy && OperationGate.epoch.get() == epoch && !Thread.currentThread().isInterrupted
            }
        } finally {
            active.remove(entry)
        }
    }

    fun cancelAll() {
        active.forEach { if (it.cancelled.compareAndSet(false, true)) runCatching(it.cancel) }
    }
}

internal interface ConversationDocumentOutput : Closeable {
    fun confirmEmpty(): Boolean
    fun length(): Long
    fun write(buffer: ByteArray, count: Int)
    fun verifyNoProviderError()
}

private class AndroidDocumentWrite {
    private val signal = CancellationSignal()
    private val descriptor = AtomicReference<ParcelFileDescriptor?>()
    private val legacyAppend = AtomicReference<ParcelFileDescriptor?>()

    fun cancel() {
        cancellations.launch { runCatching { signal.cancel() } }
        legacyAppend.getAndSet(null)?.let { append -> cancellations.launch { runCatching { append.close() } } }
        descriptor.getAndSet(null)?.let { open ->
            cancellations.launch { runCatching { open.closeWithError("Export cancelled") } }
        }
    }

    fun open(resolver: ContentResolver, uri: Uri, current: () -> Boolean): ConversationDocumentOutput? {
        val open = resolver.openFileDescriptor(uri, "rw", signal) ?: return null
        descriptor.set(open)
        return object : ConversationDocumentOutput {
            private val fd = open.fileDescriptor
            private var output = fd

            override fun confirmEmpty(): Boolean {
                if (!current()) throw ExpiredExport()
                if (length() != 0L || Os.pread(fd, ByteArray(1), 0, 1, 0L) != 0) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
                    Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_APPEND)
                    return Os.fcntlInt(fd, OsConstants.F_GETFL, 0) and OsConstants.O_APPEND != 0
                }
                // Older Android has no public F_SETFL. Reopen only the selected regular file with kernel append semantics.
                val original = Os.fstat(fd)
                if (!OsConstants.S_ISREG(original.st_mode)) return false
                val append = try {
                    ParcelFileDescriptor.open(File("/proc/self/fd/${open.fd}"),
                        ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_APPEND)
                } catch (_: FileNotFoundException) {
                    return false
                } ?: return false
                legacyAppend.set(append)
                if (!current()) throw ExpiredExport()
                val appendFd = append.fileDescriptor
                val reopened = Os.fstat(appendFd)
                if (reopened.st_dev != original.st_dev || reopened.st_ino != original.st_ino ||
                    !OsConstants.S_ISREG(reopened.st_mode) || reopened.st_size != 0L) return false
                output = appendFd
                return Os.pread(output, ByteArray(1), 0, 1, 0L) == 0
            }

            override fun length(): Long = Os.fstat(output).st_size

            override fun write(buffer: ByteArray, count: Int) {
                var offset = 0
                while (offset < count) {
                    if (!current()) throw ExpiredExport()
                    val written = Os.write(output, buffer, offset, count - offset)
                    if (written <= 0) throw IOException("Document write stalled")
                    offset += written
                }
            }

            override fun verifyNoProviderError() = open.checkError()

            override fun close() {
                // Keep the descriptor cancellable until the provider has returned from close.
                try {
                    legacyAppend.getAndSet(null)?.close()
                } finally {
                    try { open.close() } finally { descriptor.compareAndSet(open, null) }
                }
            }
        }
    }

    private companion object {
        val cancellations = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}

/** Finish the write and close the provider stream before reporting success. */
internal fun copyToNewExportDocument(
    source: File,
    current: () -> Boolean,
    openDestination: () -> ConversationDocumentOutput?,
): ConversationSaveResult {
    var writingStarted = false
    return try {
        if (!current() || !source.isFile) return ConversationSaveResult.EXPIRED
        val bytes = source.length()
        if (bytes <= 0) return ConversationSaveResult.EXPIRED
        source.inputStream().use { input ->
            if (!current()) return ConversationSaveResult.EXPIRED
            val output = openDestination() ?: return ConversationSaveResult.DESTINATION_UNAVAILABLE
            output.use {
                if (!current()) throw ExpiredExport()
                if (!output.confirmEmpty()) return ConversationSaveResult.DESTINATION_UNAVAILABLE
                var remaining = bytes
                val buffer = ByteArray(64 * 1024)
                while (remaining > 0) {
                    if (!current()) throw ExpiredExport()
                    val size = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                    if (size <= 0) throw IOException("Private export file changed")
                    if (!current()) throw ExpiredExport()
                    if (output.length() != bytes - remaining) {
                        if (!writingStarted) return ConversationSaveResult.DESTINATION_UNAVAILABLE
                        throw IOException("Document changed during export")
                    }
                    if (!current()) throw ExpiredExport()
                    writingStarted = true
                    output.write(buffer, size)
                    remaining -= size
                }
                if (input.read() != -1) throw IOException("Private export file changed")
                if (!current()) throw ExpiredExport()
                if (output.length() != bytes) throw IOException("Unexpected document size")
                output.verifyNoProviderError()
            }
        }
        if (!current()) throw ExpiredExport()
        ConversationSaveResult.SAVED
    } catch (error: Exception) {
        when {
            writingStarted -> ConversationSaveResult.INCOMPLETE_DOCUMENT
            error is ExpiredExport || !current() -> ConversationSaveResult.EXPIRED
            else -> ConversationSaveResult.WRITE_FAILED
        }
    }
}

private class ExpiredExport : IOException()
