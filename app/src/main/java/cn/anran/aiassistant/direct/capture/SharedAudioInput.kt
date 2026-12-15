package cn.anran.aiassistant.direct.capture

import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

internal data class SharedAudioInput(val uris: List<Uri>, val generation: Long)

internal fun acceptsSharedAudioType(type: String?): Boolean =
    type == null || type.startsWith("audio/", ignoreCase = true) || type.equals("application/ogg", true) ||
        type.equals("application/x-flac", true) || type.equals("video/mp4", true) || type.equals("application/mp4", true)

internal fun sharedAudioInput(intent: Intent, generation: Long): SharedAudioInput? {
    val genericMedia = intent.action in setOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE,Intent.ACTION_VIEW) &&
        intent.type in setOf("*/*","video/*")
    if (!genericMedia && !acceptsSharedAudioType(intent.type)) return null
    val clip = intent.clipData
    val uris = when (intent.action) {
        Intent.ACTION_VIEW -> listOfNotNull(intent.data)
        Intent.ACTION_SEND -> {
            if (clip != null && clip.itemCount != 1) return null
            listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: clip?.getItemAt(0)?.uri)
        }
        Intent.ACTION_SEND_MULTIPLE -> (IntentCompat.getParcelableArrayListExtra(intent,Intent.EXTRA_STREAM,Uri::class.java)
            .orEmpty() + (0 until (clip?.itemCount?:0)).map { clip!!.getItemAt(it).uri ?: return null }).distinct()
        else -> null
    } ?: return null
    return uris.takeIf { it.isNotEmpty() && it.all { u -> u.scheme=="content" && !u.authority.isNullOrBlank() } }
        ?.let { SharedAudioInput(it,generation) }
}
