package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.media.MediaMetadataRetriever
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object AudioImportRepository {
    const val IMPORTED = "IMPORTED_AUDIO"
    private const val STAGE_PREFIX = "audio-import-"
    private const val STORAGE_RESERVE = 32L * 1024 * 1024
    private val activeProviders = mutableSetOf<String>()
    private val providerExecutor = Dispatchers.IO.asExecutor()
    private var initialized = false

    internal fun clearAbandoned(context: Context) = OperationGate.shared {
        synchronized(this) {
            if (initialized) return@synchronized
            val root = context.cacheDir
            root.listFiles().orEmpty().filter {
                it.name.startsWith(STAGE_PREFIX) && it.name.length > STAGE_PREFIX.length && it.name.removePrefix(STAGE_PREFIX).all(Char::isDigit) &&
                    !Files.isSymbolicLink(it.toPath()) && it.isDirectory
            }.forEach { stage ->
                for (name in listOf("source", "converted.wav.part", "converted.wav")) {
                    runCatching { Files.deleteIfExists(File(stage, name).toPath()) }
                }
                runCatching { cleanFiles(stage, true) }
            }
            initialized = true
        }
    }

    internal const val SOURCE_LIMIT = 1024L * 1024 * 1024
    private const val PUBLISH_ROOT = "audio-import-publish"
    private val artifacts = Regex("""source(?:-[0-9a-f-]+\.part)?|part-\d+\.wav(?:\.part)?""")

    // System cache eviction must never remove a later WAV after an earlier one
    // has been published. Keep both the received source and all sealed WAVs in
    // operation-owned private storage until the recording transaction settles.
    private fun publishRoot(app: Context) = File(app.filesDir, PUBLISH_ROOT).also {
        check(!Files.isSymbolicLink(it.toPath()))
    }

    private fun stage(app: Context, id: String): File {
        require(UUID.fromString(id).toString() == id)
        return File(publishRoot(app), id).also { check(!Files.isSymbolicLink(it.toPath())) }
    }

    private fun cleanFiles(stage: File, includeSource: Boolean) {
        if (!stage.isDirectory || Files.isSymbolicLink(stage.toPath())) return
        stage.listFiles().orEmpty().filter { artifacts.matches(it.name) && (includeSource || it.name != "source") }
            .forEach { Files.deleteIfExists(it.toPath()) }
        if (includeSource) Files.deleteIfExists(stage.toPath())
    }

    fun discard(app: Context, id: String) { runCatching { cleanFiles(stage(app, id), true) } }

    fun retract(app: Context, batch: AudioImportBatch, file: PendingImportFile) =
        AudioImportCommit.retract(app, batch, file, stage(app, file.id))

    fun prune(app: Context, active: Set<String>) {
        publishRoot(app).listFiles().orEmpty().forEach {
            if (it.name !in active) discard(app, it.name)
        }
    }

    private suspend fun currentCheck(app: Context, generation: Long): () -> Unit {
        val job = kotlin.coroutines.coroutineContext
        val prefs = app.getSharedPreferences("settings", 0)
        val epoch = OperationGate.epoch.get()
        return {
            job.ensureActive()
            OperationGate.assertAvailable()
            check(prefs.getLong("generation", 0) == generation && OperationGate.epoch.get() == epoch) { "IMPORT_GENERATION_CHANGED" }
        }
    }

    private suspend fun checkType(app: Context, uri: Uri) {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank()) { "IMPORT_SOURCE_URI" }
        val mime = withTimeoutOrNull(5_000) { sourceType(app, uri) }
            ?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        require(mime == null || mime in setOf("application/octet-stream", "*/*", "video/*", "video/3gpp") ||
            acceptsSharedAudioType(mime)) { "IMPORT_SOURCE_TYPE" }
    }

    private data class Details(val name: String?, val modified: Long?, val size: Long?)
    private suspend fun info(app: Context, uri: Uri): Details? {
        val signal = CancellationSignal()
        return try {
            withTimeoutOrNull(3_000) {
                providerCall(uri, cancel = { providerExecutor.execute { runCatching { signal.cancel() } } }) {
                    app.contentResolver.query(uri, null, null, null, null, signal)?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        fun column(name: String) = cursor.getColumnIndex(name).takeIf { it >= 0 && !cursor.isNull(it) }
                        if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                            cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) return@use null
                        val flags = column(DocumentsContract.Document.COLUMN_FLAGS)?.let(cursor::getInt) ?: 0
                        if (Build.VERSION.SDK_INT >= 29 && flags and DocumentsContract.Document.FLAG_PARTIAL != 0) return@use null
                        val name = column(OpenableColumns.DISPLAY_NAME)?.let(cursor::getString)
                        val modified = column(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let(cursor::getLong)
                            ?.takeIf { it > 0 } ?: column(MediaStore.MediaColumns.DATE_MODIFIED)?.let(cursor::getLong)
                            ?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000)
                        Details(name, modified, column(OpenableColumns.SIZE)?.let(cursor::getLong))
                    }
                }
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }

    private fun metadataDate(source: File): String? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
        } finally { retriever.release() }
    }.getOrNull()

    private suspend fun verifyOriginal(app: Context, file: PendingImportFile, valid: () -> Boolean) {
        val rule = file.sync ?: return
        rule.verifyAccess(app, valid)
        val current = info(app, file.uri) ?: error("IMPORT_CHANGED")
        rule.verifySource(current.size, current.modified, current.name, file.name)
    }

    /** Open temporary grants immediately after confirmation. Only complete copies are eligible for replay. */
    suspend fun receive(app: Context, batch: AudioImportBatch, file: PendingImportFile,
                        valid: () -> Boolean = { false }, report: (Long, Long) -> Unit) {
        val check = currentCheck(app, batch.generation)
        val folder = stage(app, file.id)
        val source = File(folder, "source")
        var name = file.name
        var modified = file.modified
        check()
        verifyOriginal(app, file, valid)
        val hash: String
        if (!source.isFile) {
            checkType(app, file.uri)
            OperationGate.shared {
                check()
                check(folder.isDirectory || folder.mkdirs()) { "IMPORT_AUDIO_DIRECTORY" }
            }
            val part = File(folder, "source-" + UUID.randomUUID() + ".part")
            hash = copy(app, file.uri, part, check, report)
            file.sync?.verifyCopy(part.length(), hash)
            verifyOriginal(app, file, valid)
            OperationGate.shared {
                check()
                Files.move(part.toPath(), source.toPath())
            }
            if (file.sync == null) {
                val details = info(app, file.uri)
                name = details?.name?.takeIf { it.isNotBlank() }?.let(::displayName) ?: name
                modified = details?.modified
            }
        } else {
            // Crash after the atomic move but before READY. Never infer a digest from the URI.
            check(!Files.isSymbolicLink(source.toPath())) { "IMPORT_SOURCE_UNAVAILABLE" }
            hash = hashCopy(source, check)
        }
        check()
        verifySourceLength(-1L, source.length())
        file.sync?.verifyCopy(source.length(), hash)
        check(batch.change(app, file, file.copy(name = name, status = ImportStatus.READY,
            modified = file.sync?.modified ?: modified, bytes = source.length(), sourceHash = hash))) { "IMPORT_RECEIPT_CHANGED" }
    }

    fun displayName(value: String) = value.replace(Regex("""[\p{Cc}/\\]"""), "_").trim().take(255).ifBlank { "导入音频" }

    suspend fun convert(app: Context, batch: AudioImportBatch, file: PendingImportFile,
                        valid: () -> Boolean = { false }, resumed: Boolean = false, report: (Long, Long?) -> Unit) {
        val check = currentCheck(app, batch.generation)
        val folder = stage(app, file.id)
        check()
        if (file.status == ImportStatus.SAVING) {
            verifyOriginal(app, file, valid)
            AudioImportCommit.publish(app, batch, file, folder, check, recovering = true, valid = valid)
            return
        }
        require(file.status == ImportStatus.READY)
        val source = File(folder, "source")
        check(source.isFile && !Files.isSymbolicLink(source.toPath())) { "IMPORT_SOURCE_UNAVAILABLE" }
        verifySourceLength(requireNotNull(file.bytes), source.length())
        verifyOriginal(app, file, valid)
        val hash = if (resumed || file.sourceHash == null) hashCopy(source, check) else file.sourceHash
        check(file.sourceHash == null || file.sourceHash == hash) { "IMPORT_RECEIPT_CHANGED" }
        file.sync?.verifyCopy(source.length(), hash)
        cleanFiles(folder, includeSource = false)
        val parts = AudioImportDecoder.convert(source, folder, check, report = report)
        val date = metadataDate(source)
        check()
        val now = System.currentTimeMillis()
        val samples = parts.sumOf { it.samples }
        val start = AudioImportTime.resolve(file.name, date, file.modified, samples * 1000 / WaveHeader.RATE, now)
        file.sync?.verifyDecoded(samples, start)
        ImportIdentity.verifyLegacy(app, file, parts, start.at, check)
        verifyOriginal(app, file, valid)
        val plan = AudioImportCommit.plan(app, batch, file, parts, start.at, now, start.estimated)
        val saving = file.copy(status = ImportStatus.SAVING, plan = plan, sourceHash = hash,
            audioHash = ImportIdentity.pcmHash(parts))
        check(batch.change(app, file, saving)) { "IMPORT_RECEIPT_CHANGED" }
        report(-1L, null)
        AudioImportCommit.publish(app, batch, saving, folder, check, recovering = false, valid = valid)
    }

    /** Used by voice sampling only. No Room writes, cloud work or lock is held during the selection. */
    suspend fun <T> withLocalAudio(context: Context, uri: Uri, generation: Long,
                                   block: suspend (file: File, samples: Long) -> T): T = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val check = currentCheck(app, generation)
        check()
        checkType(app, uri)
        val folder = OperationGate.shared {
            check()
            clearAbandoned(app)
            Files.createTempDirectory(app.cacheDir.toPath(), STAGE_PREFIX).toFile()
        }
        try {
            val source = File(folder, "source")
            copy(app, uri, source, check) { _, _ -> }
            val part = AudioImportDecoder.convert(source, folder, check, singlePart = true).single()
            check()
            block(part.file, part.samples)
        } finally { runCatching { cleanFiles(folder, true) } }
    }

    private suspend fun sourceType(context: Context, uri: Uri): String? =
        providerCall(uri) { context.contentResolver.getType(uri) }

    // A provider can ignore cancellation. Bound the abandoned calls while allowing a new import.
    @OptIn(ExperimentalCoroutinesApi::class)
    internal suspend fun <T> providerCall(
        uri: Uri,
        dispose: () -> Unit = {},
        cancel: () -> Unit = {},
        work: (() -> Unit) -> T,
    ): T {
        val authority = uri.authority.orEmpty()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_500)
        fun acquire() = synchronized(activeProviders) {
            activeProviders.size < 2 && activeProviders.add(authority)
        }
        try {
            while (!acquire()) {
                check(System.nanoTime() < deadline) { "IMPORT_PROVIDER_BUSY" }
                delay(50)
            }
        } catch (failure: Throwable) {
            dispose()
            throw failure
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            fun checkActive() = continuation.context.ensureActive()
            providerExecutor.execute {
                val result = try {
                    runCatching {
                        checkActive()
                        work(::checkActive)
                    }
                } finally {
                    synchronized(activeProviders) { activeProviders.remove(authority) }
                }
                result.fold(
                    onSuccess = { continuation.resume(it, onCancellation = { dispose() }) },
                    onFailure = { dispose(); continuation.resumeWith(Result.failure(it)) },
                )
            }
        }
    }

    private suspend fun copy(context: Context, uri: Uri, target: File, checkCurrent: () -> Unit, report: (Long, Long) -> Unit): String {
        val signal = CancellationSignal()
        val active = AtomicReference<InputStream?>()
        return providerCall(uri, dispose = {
            // A provider may return after the cancelled worker has already attempted
            // cleanup while its stream was still open. Remove only this partial copy.
            target.delete()
            target.parentFile?.delete()
        }, cancel = {
            providerExecutor.execute { runCatching { signal.cancel() } }
            providerExecutor.execute { runCatching { active.getAndSet(null)?.close() } }
        }) { checkActive ->
            fun checkImport() {
                checkActive()
                checkCurrent()
            }
            checkImport()
            val item = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
                ?: error("IMPORT_SOURCE_UNAVAILABLE")
            item.use {
                checkImport()
                val expectedBytes = it.length
                check(expectedBytes <= SOURCE_LIMIT) { "IMPORT_SOURCE_TOO_LARGE" }
                val receipt = it.createInputStream().use { input ->
                    active.set(input)
                    try {
                        val count = copyStream(input, target, ::checkImport) { bytes -> report(bytes, expectedBytes) }
                        if (it.parcelFileDescriptor.canDetectErrors()) it.parcelFileDescriptor.checkError()
                        count
                    } finally {
                        active.set(null)
                    }
                }
                checkImport()
                verifySourceLength(expectedBytes, receipt.bytes)
                receipt.hash
            }
        }
    }

    internal fun verifySourceLength(expected: Long, actual: Long) {
        check(actual <= SOURCE_LIMIT && expected <= SOURCE_LIMIT) { "IMPORT_SOURCE_TOO_LARGE" }
        check(actual > 0) { "IMPORT_AUDIO_EMPTY" }
        check(expected == -1L || expected == actual) { "IMPORT_SOURCE_INCOMPLETE" }
    }

    internal fun hashCopy(source: File, checkCurrent: () -> Unit): String = source.inputStream().use { input ->
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            checkCurrent()
            val count = input.read(buffer)
            if (count < 0) break
            sha.update(buffer, 0, count)
        }
        WavePreservation.hex(sha.digest())
    }

    internal data class Receipt(val bytes: Long, val hash: String)

    internal fun copyStream(input: InputStream, target: File, checkCurrent: () -> Unit, report: (Long) -> Unit): Receipt =
        target.outputStream().use { output ->
            val buffer = ByteArray(64 * 1024)
            val sha = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            while (true) {
                checkCurrent()
                val count = input.read(buffer)
                checkCurrent()
                if (count < 0) break
                check(count > 0) { "IMPORT_SOURCE_UNAVAILABLE" }
                bytes += count
                check(bytes <= SOURCE_LIMIT) { "IMPORT_SOURCE_TOO_LARGE" }
                check(target.parentFile!!.usableSpace >= STORAGE_RESERVE + count) { "LOW_STORAGE" }
                output.write(buffer, 0, count)
                sha.update(buffer, 0, count)
                report(bytes)
            }
            output.fd.sync()
            Receipt(bytes, WavePreservation.hex(sha.digest()))
        }
}


