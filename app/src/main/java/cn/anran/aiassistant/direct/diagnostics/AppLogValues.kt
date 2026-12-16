package cn.anran.aiassistant.direct.diagnostics

import cn.anran.aiassistant.direct.capture.CaptureEventPolicy
import cn.anran.aiassistant.direct.capture.MeetingEchoEvidence
import org.json.JSONArray
import org.json.JSONObject

/** Fixed output vocabulary. Never fall back to a provider code, even if it looks like an enum. */
internal object AppLogValues {
    val cleanup = setOf("NOT_NEEDED", "PENDING", "VERIFIED", "REUSE_HELD", "RESTORED_EXTERNAL_REVIEW")
    val jobs = setOf(
        "QUEUED", "PREPARING", "UPLOADING", "SUBMITTING", "RUNNING", "RESULT_SAVED", "SPLIT",
        "WAITING_CONFIG", "WAITING_AUTH", "WAITING_STORAGE", "WAITING_SEAL", "UNKNOWN_SUBMISSION",
        "NEEDS_REVIEW", "REJECTED", "CLEANUP_PENDING", "CLEANUP_REVIEW", "FINISHED_WITH_ERROR",
        "WAITING_CLEANUP_CONFIG", "CANCELLED", "SUCCEEDED", "COMPLETE", "COMPLETED", "RESTORED_HISTORY",
    )
    val samples = setOf(
        "CAPTURING", "NEW", "QUEUED", "PREPARING", "UPLOADING", "SUBMITTING", "VERIFYING", "READY",
        "WAITING_AUTH", "WAITING_GROUP", "WAITING_STORAGE", "WAITING_CONFIG", "UNKNOWN_SUBMISSION",
        "UNKNOWN_REVIEW_REQUIRED", "NEEDS_REVIEW", "DELETING", "DELETED", "REJECTED", "QUALITY_REJECTED",
        "SOURCE_DELETED_DISABLED", "LOCAL_INTERRUPTED", "RESTORED_REVIEW", "LOCAL_REVIEW",
        "WAITING_SOURCE_SEAL", "CANCELLED_BEFORE_SUBMIT",
    )
    val analysis = setOf(
        "RUNNING", "COMPLETE", "UNKNOWN", "ERROR", "STALE", "CANCELLED", "RESTORED_REVIEW", "PREPARED",
        "SUBMITTING", "CANCELLED_BEFORE_SEND", "RESTORED_HISTORY", "RESTORED_UNCONFIRMED", "RESTORED_INVALID_HISTORY",
    )
    val delivery = setOf(
        "TEXT", "PRIVATE_AUDIO_PENDING", "TEXT_REPEATED_FACT", "TEXT_NO_OUTPUT_ROUTE", "TEXT_SYSTEM_AUDIO_BLOCKED",
        "TEXT_OUTPUT_ROUTE_UNVERIFIED", "TEXT_AUDIO_FOCUS_DENIED", "TEXT_PRIVATE_OUTPUT_UNAVAILABLE",
        "TEXT_PRIVATE_OUTPUT_INTERRUPTED", "TEXT_EXPIRED", "TEXT_BUSY", "PRIVATE_AUDIO_ATTEMPTED_ISOLATED",
        "PRIVATE_AUDIO_BRIEF_ATTEMPTED_ISOLATED", "RESTORED_NO_REPLAY",
    )
    val usageKinds = setOf(
        "logical_summary", "local_context", "topic", "portrait", "realtime_audio", "file_audio",
        "file_identity_audio", "wake_audio", "wake_answer", "wake_search", "wake_meeting_answer",
        "wake_meeting_search", "realtime", "summary", "registration", "CreateVoiceprintGroup",
        "GetVoiceprint", "ListVoiceprint", "UpdateVoiceprint",
    )
    val units = setOf(
        "submitted_audio_seconds_estimate", "input_tokens", "output_tokens", "total_tokens", "cached_input_tokens",
        "request_count", "request_attempt_count", "request_ms", "lookup_ms", "context_count", "search_calls",
        "provider_api_request_count", "logical_registration_operation",
    )
    private val usageStates = analysis + setOf(
        "USAGE_LIMIT", "PROVIDER_REPORTED", "OBSERVED_CLIENT", "CLIENT_ATTEMPT", "REGISTER_VERIFIED", "REGISTER_SUBMITTED_UNKNOWN",
        "NOT_SUBMITTED", "SUBMITTED_UNKNOWN", "REJECTED_NO_BILLING_ASSERTION", "COMPLETED_ESTIMATE",
        "STREAMING_ESTIMATE", "UNKNOWN_DELIVERY_ESTIMATE", "ATTEMPT_ESTIMATE",
    )
    fun usageStatus(value: String?) = when {
        value in usageStates -> value
        value == "HTTP_429" -> "RATE_LIMIT"
        value == "HTTP_401" || value == "HTTP_403" -> "AUTHORIZATION"
        value?.startsWith("HTTP_") == true -> "HTTP_RESPONSE"
        value == "BUSINESS_1000" -> "BUSINESS_SUCCESS"
        value?.startsWith("BUSINESS_") == true -> "BUSINESS_UNCONFIRMED"
        else -> "OTHER"
    }

    fun failure(value: String?): String = when {
        value.isNullOrEmpty() -> "NONE"
        value.startsWith("FILE_ROSTER_REJECTED") -> "ROSTER_REJECTED"
        value.startsWith("FILE_SUBMIT_HTTP_") -> "SUBMIT_HTTP"
        value.startsWith("FILE_QUERY_HTTP_") -> "QUERY_HTTP"
        value.contains("USAGE_LIMIT") -> "USAGE_LIMIT"
        value=="ARK_HTTP_401_NO_AUTORETRY" || value=="ARK_HTTP_403_NO_AUTORETRY" -> "AUTHORIZATION"
        value.contains("AUTH") || value.contains("PERMISSION") || value.contains("CONSENT") -> "AUTHORIZATION"
        value.contains("CONFIG") || value.endsWith("KEY_MISSING") -> "CONFIGURATION"
        value.startsWith("PHONE_WIFI") || value.contains("NETWORK") -> "NETWORK"
        value.contains("TIMEOUT") -> "TIMEOUT"
        value.contains("UNKNOWN") || value.contains("UNCONFIRMED") -> "UNCONFIRMED"
        value.contains("INTERRUPTED") -> "INTERRUPTED"
        value.startsWith("RESTORED_") -> "RESTORED"
        value.startsWith("AUDIO_") || value.startsWith("INVALID_AUDIO") -> "AUDIO"
        value.startsWith("VOICE_") -> "VOICE"
        value.startsWith("TOS_") || value.startsWith("FILE_OBJECT_") -> "OBJECT_STORAGE"
        value.contains("429") || value.contains("RATE_LIMIT") -> "RATE_LIMIT"
        value.startsWith("PAUSED_") || value.startsWith("PHONE_PAUSED") -> "PAUSED"
        value.startsWith("GENERATION_") -> "STALE"
        else -> "OTHER"
    }

    /** Validation rejects unknown fields. Project again so future policy additions stay private by default. */
    fun capture(kind: String, detail: String?): JSONObject {
        val result = JSONObject()
        if (detail == null) return result.put("available", false)
        try {
            val data = JSONObject(detail)
            CaptureEventPolicy.detail(kind, data)
            fun copy(vararg keys: String) {
                for (key in keys) result.put(key, data.get(key))
            }
            when (kind) {
                "LIFECYCLE" -> copy("stage", "reason")
                "DEVICE" -> copy("added_inputs", "removed_inputs", "added_outputs", "removed_outputs")
                "INPUT" -> copy("requested", "actual_type", "matched")
                "NETWORK" -> {
                    copy("state", "internet", "validated", "metered")
                    val transports = data.getJSONArray("transports")
                    result.put("transports", JSONArray((0 until transports.length()).map { transports.getString(it) }))
                }
                "POWER" -> copy("level", "charging", "power_save", "device_idle")
                "STORAGE" -> copy("status", "available_mib")
                "HEALTH" -> copy("reason")
                "ASSISTANT_AUDIO_CLOCK" -> copy("during_reply", "outside_reply", "missing_input_clock", "missing_output_clock")
                "CHECKPOINT" -> copy("frame_age_ms", "wake_held")
                "OBSERVER_ERROR" -> copy("component")
                MeetingEchoEvidence.KIND -> {
                    val spans = MeetingEchoEvidence.decode(data).second
                    result.put("span_count", spans.size).put("matched_spans", spans.count { it.matching })
                }
            }
            return result.put("available", true)
        } catch (_: Exception) {
            return JSONObject().put("available", false)
        }
    }
}
