package cn.anran.aiassistant.direct.sheets

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import java.io.*
import java.net.*
import java.security.GeneralSecurityException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

internal enum class SheetWireOperation {
    TOKEN, METADATA, VALUES, BATCH_VALUES, LIBRARY_GRID, CREATE_TABS, WRITE_PARTS, WRITE_VERSION,
    READBACK_META, READBACK_INDEX, READBACK_ROWS
}

internal enum class SheetWireStatus { OK, REJECTED, FAILED, WRITE_UNKNOWN, BLOCKED, CANCELED }

internal enum class SheetFailureCode {
    OK, DNS, CONNECT, CONNECT_TIMEOUT, READ_TIMEOUT, WRITE_TIMEOUT, SOCKET_TIMEOUT, CALL_TIMEOUT,
    TLS, CERTIFICATE, CANCELED, DISCONNECTED, PROTOCOL, RESPONSE_PARSE, QUOTA, TOKEN_REJECTED,
    UNAUTHORIZED, FORBIDDEN, NOT_FOUND, BAD_REQUEST, HTTP_TIMEOUT, CONFLICT, PAYLOAD_TOO_LARGE,
    SERVER_ERROR, REDIRECT, HTTP_REJECTED, ACCESS_CHANGED, SOURCE_CHANGED, YIELD, SETUP_EXPIRED,
    HEADERS_CONFLICT, PARTS_CHANGED, MARKER_WITHOUT_DATA, READBACK_CONFLICT, BATCH_TOO_LARGE,
    ROW_LIMIT, LOCAL_RECEIPT, LOCAL_FILE, CREDENTIAL, LIBRARY_TOO_LARGE, LIBRARY_CHANGED,
    LIBRARY_STRUCTURE, MAINTENANCE_BUSY, MINUTES_INVALID, READING_PREDECESSOR_CHAIN,
    SOURCE_METADATA_TOO_LARGE, INVALID_DATA, INVALID_STATE, IO, UNKNOWN
}

/** Only scalar observations leave a call. A successful write still needs a separate receipt check. */
internal data class SheetWireEvent(
    val operation: SheetWireOperation,
    val status: SheetWireStatus,
    val http: Int = 0,
    val quota: Boolean = false,
    val retryAfterSeconds: Long = 0,
    val elapsedMs: Long = 0,
    val tlsRetry: Boolean = false,
    val code: String = SheetFailureCode.OK.name
)

private enum class Phase { UNKNOWN, CONNECT, WRITE, READ }

internal fun sheetFailureCode(error: Throwable): String = failure(error).name

private fun failure(error: Throwable, phase: Phase = Phase.UNKNOWN, canceled: Boolean = false): SheetFailureCode =
    runCatching { classify(error, phase, canceled) }.getOrDefault(SheetFailureCode.UNKNOWN)

private fun classify(error: Throwable, phase: Phase, canceled: Boolean): SheetFailureCode {
    if (error is SheetsProblem) return when {
        error.quota || error.status == 429 -> SheetFailureCode.QUOTA
        error.authorization && error.status in 400..403 -> SheetFailureCode.TOKEN_REJECTED
        error.status == 401 -> SheetFailureCode.UNAUTHORIZED
        error.status == 403 -> SheetFailureCode.FORBIDDEN
        error.status == 404 || error.status == 410 -> SheetFailureCode.NOT_FOUND
        error.status == 400 -> SheetFailureCode.BAD_REQUEST
        error.status == 408 -> SheetFailureCode.HTTP_TIMEOUT
        error.status == 409 -> SheetFailureCode.CONFLICT
        error.status == 413 -> SheetFailureCode.PAYLOAD_TOO_LARGE
        error.status in 500..599 -> SheetFailureCode.SERVER_ERROR
        error.status in 300..399 -> SheetFailureCode.REDIRECT
        else -> SheetFailureCode.HTTP_REJECTED
    }
    if (certificateFailure(error)) return SheetFailureCode.CERTIFICATE
    // OkHttp's call deadline also cancels the Call. Preserve that distinction from a user cancellation.
    if (error is InterruptedIOException && error !is SocketTimeoutException && error.message == "timeout")
        return SheetFailureCode.CALL_TIMEOUT
    if (canceled) return SheetFailureCode.CANCELED
    for (cause in generateSequence(error) { it.cause }.take(12)) {
        when (cause) {
            is SheetsSourceChanged -> return SheetFailureCode.SOURCE_CHANGED
            is LibraryChanged -> return SheetFailureCode.LIBRARY_CHANGED
            is LibraryStructure -> return SheetFailureCode.LIBRARY_STRUCTURE
            is LargeLibrary -> return SheetFailureCode.LIBRARY_TOO_LARGE
            is JSONException -> return SheetFailureCode.RESPONSE_PARSE
            is SSLException -> return SheetFailureCode.TLS
            is UnknownHostException -> return SheetFailureCode.DNS
            is ConnectException, is NoRouteToHostException -> return SheetFailureCode.CONNECT
            is SocketTimeoutException -> return when (phase) {
                Phase.CONNECT -> SheetFailureCode.CONNECT_TIMEOUT
                Phase.WRITE -> SheetFailureCode.WRITE_TIMEOUT
                Phase.READ -> SheetFailureCode.READ_TIMEOUT
                Phase.UNKNOWN -> when {
                    cause.message.equals("Connect timed out", true) -> SheetFailureCode.CONNECT_TIMEOUT
                    cause.message.equals("Write timed out", true) -> SheetFailureCode.WRITE_TIMEOUT
                    cause.message.equals("Read timed out", true) -> SheetFailureCode.READ_TIMEOUT
                    else -> SheetFailureCode.SOCKET_TIMEOUT
                }
            }
            is SocketException, is EOFException -> return SheetFailureCode.DISCONNECTED
            is ProtocolException -> return SheetFailureCode.PROTOCOL
            is CancellationException, is InterruptedException -> return SheetFailureCode.CANCELED
            is InterruptedIOException -> return if (cause.message == "timeout") SheetFailureCode.CALL_TIMEOUT
                else SheetFailureCode.CANCELED
            is FileNotFoundException -> return SheetFailureCode.LOCAL_FILE
            is GeneralSecurityException -> return SheetFailureCode.CREDENTIAL
        }
        // Match exact in-app sentinels. Never forward message text or a derived substring.
        when (cause.message) {
            "Canceled" -> return SheetFailureCode.CANCELED
            "SHEETS_ACCESS_CHANGED" -> return SheetFailureCode.ACCESS_CHANGED
            "SHEETS_SOURCE_CHANGED" -> return SheetFailureCode.SOURCE_CHANGED
            "SHEETS_YIELD" -> return SheetFailureCode.YIELD
            "SHEETS_SETUP_EXPIRED" -> return SheetFailureCode.SETUP_EXPIRED
            "SHEETS_HEADERS_CONFLICT" -> return SheetFailureCode.HEADERS_CONFLICT
            "SHEETS_PARTS_CHANGED" -> return SheetFailureCode.PARTS_CHANGED
            "SHEETS_MARKER_WITHOUT_DATA" -> return SheetFailureCode.MARKER_WITHOUT_DATA
            "SHEETS_READBACK_CONFLICT" -> return SheetFailureCode.READBACK_CONFLICT
            "SHEETS_BATCH_TOO_LARGE" -> return SheetFailureCode.BATCH_TOO_LARGE
            "SHEETS_ROW_LIMIT" -> return SheetFailureCode.ROW_LIMIT
            "SHEETS_LOCAL_RECEIPT" -> return SheetFailureCode.LOCAL_RECEIPT
            "MAINTENANCE_BUSY" -> return SheetFailureCode.MAINTENANCE_BUSY
            "SHEETS_SCALAR_REQUIRED" -> return SheetFailureCode.INVALID_DATA
            "INBOX_MINUTES_INVALID" -> return SheetFailureCode.MINUTES_INVALID
            "INBOX_READING_PREDECESSOR_CHAIN" -> return SheetFailureCode.READING_PREDECESSOR_CHAIN
            "INBOX_SOURCE_METADATA_TOO_LARGE" -> return SheetFailureCode.SOURCE_METADATA_TOO_LARGE
        }
    }
    return when (error) {
        is IllegalArgumentException -> SheetFailureCode.INVALID_DATA
        is IllegalStateException -> SheetFailureCode.INVALID_STATE
        is IOException -> SheetFailureCode.IO
        else -> SheetFailureCode.UNKNOWN
    }
}

/** Request-local listener. It never holds a Call, callback, response, endpoint or exception. */
internal class SheetWireAttempt(private val operation: SheetWireOperation, private val tlsRetry: Boolean) : EventListener() {
    private var phase = Phase.UNKNOWN
    private var started: Long? = null
    private var http = 0
    private var retryAfter = 0L
    private var code = SheetFailureCode.OK

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { phase = Phase.CONNECT }
    override fun requestHeadersStart(call: Call) { phase = Phase.WRITE }
    override fun requestHeadersEnd(call: Call, request: Request) { if (request.body == null) phase = Phase.READ }
    override fun requestBodyEnd(call: Call, byteCount: Long) { phase = Phase.READ }
    override fun responseHeadersStart(call: Call) { phase = Phase.READ }

    fun start() { started = System.nanoTime() }
    fun received(response: Response) {
        http = response.code.takeIf { it in 100..599 } ?: 0
        if (!response.isSuccessful)
            retryAfter = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 3600) ?: 0
        phase = Phase.READ
    }
    fun failed(error: Throwable, canceled: Boolean = false) {
        if (code == SheetFailureCode.OK) code = failure(error, phase, canceled)
    }
    fun event(writing: Boolean): SheetWireEvent {
        val status = when {
            code == SheetFailureCode.OK -> SheetWireStatus.OK
            started == null -> SheetWireStatus.BLOCKED
            writing && (http == 0 || http == 408 || http in 500..599 || http in 200..299) -> SheetWireStatus.WRITE_UNKNOWN
            code == SheetFailureCode.CANCELED -> SheetWireStatus.CANCELED
            http >= 300 -> SheetWireStatus.REJECTED
            else -> SheetWireStatus.FAILED
        }
        val elapsed = started?.let { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - it).coerceAtLeast(0) } ?: 0
        return SheetWireEvent(operation, status, http, code == SheetFailureCode.QUOTA, retryAfter,
            elapsed, tlsRetry, code.name)
    }
}
