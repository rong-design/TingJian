package cn.anran.aiassistant.direct.cloud

import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal object UploadProgress {
    private val active = MutableStateFlow<Map<String,Float>>(emptyMap())
    fun fraction(logical: String): Flow<Float?> = active.map { it[logical] }.distinctUntilChanged()
    fun update(logical: String, bytes: Long, size: Long) {
        active.update { it + (logical to (bytes.toFloat() / size).coerceIn(0f, 1f)) }
    }
    fun clear(logical: String) { active.update { it - logical } }
}

internal interface PartServer {
    fun initiate(): String
    fun upload(uploadId: String, number: Int, bytes: ByteArray, onWrite: (Long) -> Unit): String
    fun complete(uploadId: String, parts: JSONArray)
    fun abort(uploadId: String)
    fun length(): Long?
    val entityTag: String? get() = null
}

/** The receipt belongs to a single account, unique object key, content digest and part size.
 * An interrupted PUT can be repeated with the same part number. No ASR call lives here. */
internal class MultipartAudio(
    private val server: PartServer,
    private val load: () -> String?,
    private val save: (String?) -> Unit,
    private val block: Int = PART_BYTES,
) {
    companion object {
        const val PART_BYTES = 8 * 1024 * 1024
        fun forImport(logical: String?, bytes: Long) = logical?.takeIf { bytes >= PART_BYTES }
    }
    fun cancel() {
        val receipt = load()?.let(::JSONObject) ?: return
        val target = receipt.toString()
        val id = receipt.getString("id")
        require(id.isNotBlank() && receipt.optString("digest").isNotBlank())
        if (!receipt.optBoolean("done")) server.abort(id)
        // A newer upload owns its own receipt even if an earlier abort just returned.
        if (load()?.let(::JSONObject)?.toString() != target) throw IOException("CHECKPOINT_CHANGED")
        save(null)
    }

    fun upload(file: File, digest: String, progress: (Long) -> Unit): String? {
        val size = file.length()
        require(size > 0 && block > 0)
        var prior = load()?.let(::JSONObject)
        if (prior != null && (prior.optString("digest") != digest || prior.optInt("block") != block)) {
            cancel()
            prior = null
        }
        if (prior != null && prior.optBoolean("finishing")) {
            // Complete may have succeeded just before the process died.
            val priorTag = prior.optString("etag")
            if (server.length() == size && (priorTag.isBlank() || priorTag == server.entityTag)) {
                save(prior.put("done", true).put("etag", server.entityTag).toString())
                progress(size)
                return server.entityTag
            }
            if (prior.optBoolean("done")) { save(null); prior = null }
        }
        val receipt = prior ?: run {
            val id = server.initiate()
            val new = JSONObject().put("id", id).put("digest", digest).put("block", block).put("parts", JSONArray())
            try { save(new.toString()) } catch (failure: Exception) {
                runCatching { server.abort(id) }
                throw failure
            }
            new
        }
        val id = receipt.getString("id")
        val parts = receipt.getJSONArray("parts")
        var offset = minOf(size, parts.length().toLong() * block)
        progress(offset)
        try {
            RandomAccessFile(file,"r").use { input ->
                input.seek(offset)
                while (offset < size) {
                    val chunk = ByteArray(minOf(block.toLong(), size - offset).toInt())
                    input.readFully(chunk)
                    val number = parts.length() + 1
                    val tag = server.upload(id, number, chunk) { progress(offset + it) }
                    if (tag.isBlank()) throw IOException("EMPTY_ETAG")
                    parts.put(JSONObject().put("PartNumber", number).put("ETag", tag))
                    save(receipt.toString())
                    offset += chunk.size
                    progress(offset)
                }
            }
            save(receipt.put("finishing",true).toString())
            server.complete(id, parts)
            if (server.length() != size) throw IOException("OBJECT_LENGTH_MISMATCH")
            save(receipt.put("done", true).put("etag", server.entityTag).toString())
            return server.entityTag
        } catch (e: ProviderFailure) {
            if (e.code == "TOS_UPLOAD_EXPIRED") {
                save(null)
                throw IOException("UPLOAD_EXPIRED",e)
            }
            throw e
        }
    }
}
