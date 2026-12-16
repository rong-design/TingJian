package cn.anran.aiassistant.direct.diagnostics

import org.json.JSONObject
import java.io.*
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest

/** Frozen, already redacted document. Only the summary is held in the Compose state. */
class DiagnosticArchive private constructor(
    private val file: File, val size: Long, private val hash: ByteArray, val summary: String
) {
    internal fun discard() { runCatching { file.delete() } }

    internal fun copyTo(output: OutputStream, current: () -> Boolean) {
        require(file.length() == size)
        file.inputStream().use { source ->
            val digest = MessageDigest.getInstance("SHA-256")
            val data = ByteArray(32 * 1024)
            var length = 0L
            while (true) {
                check(current())
                val n = source.read(data)
                if (n < 0) break
                length += n
                check(length <= size)
                digest.update(data, 0, n)
                output.write(data, 0, n)
            }
            check(current() && length == size && hash.contentEquals(digest.digest()))
            output.flush()
        }
    }

    internal fun verify(stream: InputStream, current: () -> Boolean) {
        val digest = MessageDigest.getInstance("SHA-256")
        val input = DigestInputStream(stream, digest)
        val buf = ByteArray(32 * 1024)
        var length = 0L
        while (true) {
            check(current())
            val count = input.read(buf)
            if (count < 0) break
            length += count
            check(length <= size)
        }
        check(length == size && hash.contentEquals(digest.digest()))
    }

    companion object {
        private const val DIRECTORY = "redacted-report"
        internal fun clearOld(cache: File) {
            val dir = File(cache,DIRECTORY)
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return
            dir.listFiles()?.filter { it.name.startsWith("snapshot-") && it.name.endsWith(".tmp") }
                ?.forEach { it.delete() }
        }

        internal fun create(cache: File, report: JSONObject, current: () -> Boolean,
            write: (emit: (String, JSONObject) -> Unit) -> JSONObject): DiagnosticArchive {
            val dir = File(cache,DIRECTORY)
            check(!java.nio.file.Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdirs()))
            val file = File.createTempFile("snapshot-", ".tmp", dir)
            var done = false
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                var summary: String
                DigestOutputStream(file.outputStream(), digest).bufferedWriter(Charsets.UTF_8).use { output ->
                    output.write("{\"app_log_entries\":[")
                    val result = write { module, row ->
                        check(current())
                        if (count > 0) output.write(",")
                        output.write("\n")
                        output.write(JSONObject().put("module", module).put("data", row).toString())
                        count++
                    }
                    check(current())
                    report.put("app_logs", result.put("entries",count))
                    summary = report.toString(2)
                    output.write("\n],")
                    output.write(summary.substring(1))
                }
                val snapshot = DiagnosticArchive(file,file.length(),digest.digest(),summary)
                done = true
                return snapshot
            } finally { if (!done) file.delete() }
        }
    }
}
