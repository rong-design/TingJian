package cn.anran.aiassistant.direct.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import android.media.ExifInterface
import cn.anran.aiassistant.direct.strategy.SessionVocabulary
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.MlKit
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers

internal object BookmarkPhoto {
    private const val MAX_INPUT = 16 * 1024 * 1024
    private const val MAX_JPEG = 360 * 1024
    val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private var initialized = false

    @Synchronized private fun initialize(context: Context) {
        if (initialized) return
        MlKit.initialize(context.applicationContext)
        initialized = true
    }

    fun attach(context: Context, uri: Uri, id: String, logical: String, generation: Long) {
        require(uri.scheme == "content") { "请选择本机照片" }
        val raw = checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16_384)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                require(out.size() <= MAX_INPUT - n) { "照片超过 16 MiB" }
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        require(bounds.outWidth in 1..32_768 && bounds.outHeight in 1..32_768) { "无法读取照片尺寸" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) > 2048 * sample) sample *= 2
        val decoded = checkNotNull(BitmapFactory.decodeByteArray(raw, 0, raw.size,
            BitmapFactory.Options().apply { inSampleSize = sample })) { "无法读取照片" }
        val orientation = runCatching { ExifInterface(raw.inputStream()).getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val transform = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(270f); postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(270f)
            }
        }
        var bitmap = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
        if (bitmap !== decoded) decoded.recycle()
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest > 2048) {
            val fitted = Bitmap.createScaledBitmap(bitmap, (bitmap.width * 2048 / longest).coerceAtLeast(1),
                (bitmap.height * 2048 / longest).coerceAtLeast(1), true)
            bitmap.recycle()
            bitmap = fitted
        }
        // Re-encoding also removes EXIF location and other metadata.
        val jpeg = try {
            val bytes = ByteArrayOutputStream()
            while (true) {
                bytes.reset()
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 84, bytes))
                if (bytes.size() <= MAX_JPEG) break
                val smaller = Bitmap.createScaledBitmap(bitmap, (bitmap.width * .75).toInt().coerceAtLeast(1),
                    (bitmap.height * .75).toInt().coerceAtLeast(1), true)
                bitmap.recycle()
                bitmap = smaller
            }
            Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        } finally { bitmap.recycle() }
        MeetingBookmarks.write(context, generation) { store ->
            check(store.bookmarks().find(id)?.logicalId == logical)
            check(store.bookmarks().attach(id, jpeg, "[]") == 1) { "已有照片" }
        }
    }

    fun validate(jpeg: String): ByteArray {
        require(jpeg.length in 1..((MAX_JPEG + 2) / 3 * 4))
        val bytes = Base64.decode(jpeg, Base64.NO_WRAP)
        require(bytes.size in 4..MAX_JPEG && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() &&
            bytes[bytes.lastIndex - 1] == 0xff.toByte() && bytes.last() == 0xd9.toByte())
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048 && bounds.outMimeType == "image/jpeg")
        return bytes
    }

    fun load(context: Context, id: String, logical: String, generation: Long): Bitmap {
        val bytes = validate(MeetingBookmarks.write(context, generation) { store ->
            requireNotNull(store.bookmarks().find(id)?.takeIf { it.logicalId == logical }?.jpegBase64)
        })
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }

    fun recognize(context: Context, id: String, logical: String, generation: Long): List<String> {
        val bitmap = load(context, id, logical, generation)
        val terms = try {
            initialize(context)
            TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()).use { recognizer ->
                val receipt = Tasks.await(recognizer.process(InputImage.fromBitmap(bitmap, 0)))
                val candidates = receipt.textBlocks.flatMap { block -> block.lines.flatMap { line ->
                    listOf(line.text) + line.elements.map { it.text }
                } }
                candidates(candidates)
            }
        } finally { bitmap.recycle() }
        MeetingBookmarks.write(context, generation) { store ->
            val row = checkNotNull(store.bookmarks().find(id)?.takeIf { it.logicalId == logical })
            // An upgraded model may return different candidates. Keep the provenance of previously accepted terms.
            val available = (MeetingBookmarks.terms(row.selected) + terms).distinct().take(200)
            check(store.bookmarks().recognized(id, checkNotNull(row.jpegBase64), JSONArray(available).toString()) == 1)
        }
        return terms
    }

    fun candidates(lines: List<String>): List<String> {
        var found = emptyList<String>()
        for (line in lines) {
            val phrases = line.split(Regex("[：:,，;；、|]+")).map { it.trim() }
            for (token in phrases + phrases.flatMap { it.split(Regex("\\s+")) }) {
                if (token.length !in 2..64 || token in setOf("项目", "型号", "产品", "名称", "编号")) continue
                found = runCatching { SessionVocabulary.add(found, token) }.getOrDefault(found)
                if (found.size == 32) return found
            }
        }
        return found
    }
}
