package cn.anran.aiassistant.direct.maintenance

import cn.anran.aiassistant.direct.capture.WaveHeader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** A clearance receipt describes a missing physical WAV. It never authorizes a file operation. */
internal object PortableAudio {
 private val activeSuggestions = setOf("WAITING_SEAL", "READY", "ACCEPTED")

 fun requireClearedOwner(reason: String, samples: Long, startedAt: Long, endedAt: Long) {
  require(reason in AudioRetentionPolicy.sealedReasons && samples in 1L..WaveHeader.MAX_DATA / 2 &&
   startedAt > 0 && endedAt >= startedAt) { "INVALID_CLEARED_RECORDING" }
 }

 /** A pending deletion may have left a real file. Always back it up with the usual validations. */
 fun omitted(root: File, file: File, id: String, receipt: () -> Boolean): Boolean {
  if (!Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
  require(!Files.isSymbolicLink(root.toPath()) && file.absoluteFile == File(root.absoluteFile, "$id.wav") &&
   Files.notExists(File(root, "$id.wav.part").toPath(), LinkOption.NOFOLLOW_LINKS) &&
   file.canonicalFile == File(root.canonicalFile, "$id.wav") && receipt()) { "SOURCE_AUDIO_MISSING_OR_CHANGED" }
  return true
 }

 // Check the original states before restore converts pending work into historical references.
 fun checkReference(cleared: Set<String>, table: String, field: (String) -> String?) {
  if (cleared.isEmpty()) return
  val referenced = when (table) {
   "voice_samples" -> field("recordingId") in cleared
   "voice_suggestions" -> field("state") in activeSuggestions && field("recordingId") in cleared
   "audio_recoveries" -> field("recordingId") in cleared || field("targetRecordingId") in cleared ||
    field("sourceRelative")?.removeSuffix(".part")?.removeSuffix(".wav") in cleared
   else -> false
  }
  require(!referenced) { "CLEARED_AUDIO_STILL_REFERENCED" }
 }

 fun checkOwners(recordings: Set<String>, cleared: Set<String>, audio: Set<String>, snapshots: Set<String>) {
  require(recordings.size == audio.size + cleared.size && recordings.containsAll(audio) &&
   recordings.containsAll(cleared) && cleared.none { it in audio }) { "RESTORE_AUDIO_OWNERS_INVALID" }
  require(recordings.containsAll(snapshots)) { "RESTORE_SNAPSHOT_OWNER_INVALID" }
 }
}
