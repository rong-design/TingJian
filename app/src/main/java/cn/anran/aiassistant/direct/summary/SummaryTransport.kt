package cn.anran.aiassistant.direct.summary

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import cn.anran.aiassistant.direct.cloud.CloudNetwork
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

internal object SummaryTransport {
    const val WAIT_TIMEOUT = "SUMMARY_RESPONSE_WAIT_TIMEOUT"
    const val WAIT_INTERRUPTED = "SUMMARY_WAIT_INTERRUPTED_AFTER_SEND"
    const val SEND_INTERRUPTED = "SUMMARY_REQUEST_SEND_INTERRUPTED"
    const val LOCAL_AFTER_REPLY = "SUMMARY_LOCAL_CHECK_AFTER_REPLY"
    const val BODY_TIMEOUT = "SUMMARY_RESPONSE_BODY_TIMEOUT"
    const val BODY_INTERRUPTED = "SUMMARY_RESPONSE_BODY_INTERRUPTED"
    const val BEFORE_REQUEST = "SUMMARY_CONNECTION_INTERRUPTED_BEFORE_HTTP_REQUEST"
    const val UNKNOWN = "REQUEST_RESULT_UNCONFIRMED_NO_AUTORETRY"
    const val INVALID_ENVELOPE = "SUMMARY_RESPONSE_ENVELOPE_INVALID_NO_AUTORETRY"
    const val TRUNCATED_OUTPUT = "SUMMARY_RESPONSE_TRUNCATED_NO_AUTORETRY"
    const val INCOMPLETE_OUTPUT = "INCOMPLETE_OUTPUT_NO_AUTORETRY"
    const val OUTPUT_NOT_JSON = "OUTPUT_NOT_JSON_NO_AUTORETRY"

    fun completionError(finishReason: String): String? = when (finishReason) {
        "stop" -> null
        "length" -> TRUNCATED_OUTPUT
        else -> INCOMPLETE_OUTPUT
    }

    fun completionTokenLimit(final: Boolean, retry: Boolean): Int = when {
        final && retry -> 6400
        final -> 5000
        retry -> 4400
        else -> 3200
    }

    fun postBody(value: String): RequestBody =
        CloudNetwork.oneShot(value.toRequestBody("application/json".toMediaType()))

    fun objectOnly(value: String): JSONObject? = runCatching {
        require('\u0000' !in value)
        val whitespace = " \t\r\n"
        val prefixTrimmed = value.trimStart { it in whitespace }
        require(prefixTrimmed.startsWith('{'))
        val parser = JSONTokener(prefixTrimmed)
        val result = parser.nextValue() as JSONObject
        while (parser.more()) require(parser.next() in whitespace)
        result
    }.getOrNull()

    fun client(streaming: Boolean = false): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(if (streaming) 120 else 45, TimeUnit.SECONDS)
        .eventListenerFactory { call -> call.request().tag(Exchange::class.java) ?: EventListener.NONE }
        .build()

    class Exchange : EventListener() {
        private var requestStarted = false
        private var requestBodySent = false
        private var responseStarted = false
        var replyReceived = false

        override fun requestHeadersStart(call: Call) { requestStarted = true }
        override fun requestBodyEnd(call: Call, byteCount: Long) { requestBodySent = true }
        override fun responseHeadersEnd(call: Call, response: Response) { responseStarted = true }

        fun failureCode(failure: Exception): String {
            val timeout = failure is SocketTimeoutException ||
                (failure is InterruptedIOException && failure.message == "timeout")
            return when {
                replyReceived -> LOCAL_AFTER_REPLY
                failure !is IOException -> UNKNOWN
                responseStarted -> if (timeout) BODY_TIMEOUT else BODY_INTERRUPTED
                !requestStarted -> BEFORE_REQUEST
                requestBodySent && timeout -> WAIT_TIMEOUT
                requestBodySent -> WAIT_INTERRUPTED
                else -> SEND_INTERRUPTED
            }
        }
    }
}
