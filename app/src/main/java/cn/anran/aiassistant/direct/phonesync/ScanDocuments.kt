package cn.anran.aiassistant.direct.phonesync

import android.content.Context
import android.database.Cursor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.capture.WavePreservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.withTimeoutOrNull
import java.io.FileNotFoundException
import java.security.MessageDigest

/** Only the adapter sees raw document IDs. Neither the worker input nor the ledger stores a child URI. */
internal data class ScanTrack(val durationMs: Long, val date: String?)

internal interface ScanDocuments {
    suspend fun list(): List<ScanFile>
    suspend fun probe(file: ScanFile): ScanTrack
    suspend fun digest(file: ScanFile): String
}

internal class ScanUnavailable(val reason: String) : Exception()

internal class TreeDocuments(app: Context, private val folder: SyncFolder) : ScanDocuments {
    private val resolver = app.contentResolver
    private val tree = Uri.parse(folder.uri)
    private val uris = HashMap<String, Uri>()
    private val executor = Dispatchers.IO.asExecutor()

    fun uri(file: ScanFile): Uri = checkNotNull(uris[file.key])

    private suspend fun <T : Any> read(
        uri: Uri, timeout: Long = 20_000, block: (CancellationSignal, () -> Unit) -> T,
    ): T {
        if (!resolver.persistedUriPermissions.any { it.isReadPermission && it.uri == tree })
            throw SecurityException()
        val signal = CancellationSignal()
        return withTimeoutOrNull(timeout) {
            AudioImportRepository.providerCall(uri, cancel = {
                executor.execute { runCatching { signal.cancel() } }
            }) { active -> block(signal, active) }
        } ?: throw ScanUnavailable("文件应用响应超时，请稍后重试")
    }

    private fun Cursor.requireComplete() {
        if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) || extras.containsKey(DocumentsContract.EXTRA_ERROR))
            throw ScanUnavailable("目录尚未完整加载，稍后重试")
    }

    override suspend fun list(): List<ScanFile> {
        if (tree.scheme != "content" || !DocumentsContract.isTreeUri(tree)) throw SecurityException()
        val parent = DocumentsContract.getTreeDocumentId(tree)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS)
        return read(children, 45_000) { signal, active ->
            // An empty result for a moved/deleted tree is not a successful baseline.
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, parent)
            resolver.query(root, arrayOf(Document.COLUMN_MIME_TYPE), null, null, null, signal)?.use { cursor ->
                cursor.requireComplete()
                if (!cursor.moveToFirst() || cursor.getString(0) != Document.MIME_TYPE_DIR) throw FileNotFoundException()
            } ?: throw FileNotFoundException()
            active()
            val files = HashMap<String, ScanFile>()
            resolver.query(children, projection, null, null, null, signal)?.use { cursor ->
                cursor.requireComplete()
                val columns = projection.map { cursor.getColumnIndexOrThrow(it) }
                fun long(index: Int) = if (cursor.isNull(columns[index])) -1L else cursor.getLong(columns[index])
                while (cursor.moveToNext()) {
                    active()
                    val mime = cursor.getString(columns[2])
                    if (mime == Document.MIME_TYPE_DIR) continue // direct children only, even under Sounds/
                    val name = cursor.getString(columns[1]) ?: throw ScanUnavailable("目录中的文件信息不完整")
                    if (!ScanPolicy.candidate(name, mime)) continue
                    val id = cursor.getString(columns[0])?.takeIf { it.isNotEmpty() && it != parent }
                        ?: throw ScanUnavailable("目录中的文件标识不完整")
                    val flags = long(5).coerceAtLeast(0).toInt()
                    if (flags and Document.FLAG_VIRTUAL_DOCUMENT != 0) continue
                    val partial = Build.VERSION.SDK_INT >= 29 && flags and Document.FLAG_PARTIAL != 0
                    val file = ScanFile.of(folder, id, name, long(3), long(4), partial)
                    if (files.put(file.id, file)?.let { it != file } == true)
                        throw ScanUnavailable("目录正在变化，稍后重试")
                    uris[file.key] = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                }
                cursor.requireComplete()
            } ?: throw ScanUnavailable("存储暂不可用，请检查目录")
            files.values.toList()
        }
    }

    /** The import path does a full decode and verifies metadata again before committing.
     * Probing here rejects unfinished headers, missing audio and inaccessible last samples cheaply. */
    override suspend fun probe(file: ScanFile): ScanTrack = read(uri(file)) { signal, active ->
        val afd = resolver.openAssetFileDescriptor(uri(file), "r", signal) ?: throw FileNotFoundException()
        afd.use {
            active()
            check(it.length < 0 || it.length == file.size)
            val extractor = MediaExtractor()
            val duration = try {
                extractor.setDataSource(it.fileDescriptor, it.startOffset, file.size)
                val index = (0 until extractor.trackCount).first { i ->
                    extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                }
                val micros = extractor.getTrackFormat(index).getLong(MediaFormat.KEY_DURATION)
                check(micros >= 1_000)
                extractor.selectTrack(index)
                check(extractor.sampleTrackIndex == index)
                extractor.seekTo(micros - 1, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                check(extractor.sampleTrackIndex == index && extractor.sampleTime in
                    (micros - 2_000_000).coerceAtLeast(0)..micros)
                micros / 1_000L
            } finally { extractor.release() }
            active()
            val date = runCatching {
                val metadata = MediaMetadataRetriever()
                try {
                    metadata.setDataSource(it.fileDescriptor, it.startOffset, file.size)
                    metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                } finally { metadata.release() }
            }.getOrNull()
            ScanTrack(duration, date)
        }
    }

    /** Explicit history preview only. The raw bytes never leave this process. */
    override suspend fun digest(file: ScanFile): String = read(uri(file), 120_000) { signal, active ->
        val afd = resolver.openAssetFileDescriptor(uri(file), "r", signal) ?: throw FileNotFoundException()
        afd.use {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            it.createInputStream().use { stream ->
                while (true) {
                    active()
                    val count = stream.read(buffer)
                    if (count < 0) break
                    total += count
                    check(count > 0 && total <= file.size)
                    digest.update(buffer, 0, count)
                }
                if (it.parcelFileDescriptor.canDetectErrors()) it.parcelFileDescriptor.checkError()
            }
            AudioImportRepository.verifySourceLength(file.size, total)
            WavePreservation.hex(digest.digest())
        }
    }
}
