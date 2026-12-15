package cn.anran.aiassistant.direct.cloud

import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import org.json.JSONException

internal object ArkFailurePolicy {
    const val USAGE_LIMIT = "ARK_CONFIGURED_USAGE_LIMIT_NO_AUTORETRY"
    private const val MAX_ERROR_BYTES = 8192L

    fun code(response: Response): String {
        val fallback = "ARK_HTTP_${response.code}_NO_AUTORETRY"
        if (response.code != 429) return fallback
        val providerCode = try {
            response.peekBody(MAX_ERROR_BYTES + 1).use { body ->
                if (body.contentLength() > MAX_ERROR_BYTES) return fallback
                JSONObject(body.string()).optJSONObject("error")?.opt("code")
            }
        } catch (_: IOException) {
            return fallback
        } catch (_: JSONException) {
            return fallback
        }
        return if (providerCode == "SetLimitExceeded") USAGE_LIMIT else fallback
    }
}
