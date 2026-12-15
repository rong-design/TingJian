package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.CaptureView
import cn.anran.aiassistant.direct.cloud.DirectSpeech
import cn.anran.aiassistant.direct.cloud.FileProviderConfiguration
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Person
import cn.anran.aiassistant.direct.data.VoiceSample
import cn.anran.aiassistant.direct.domain.PersonGraph
import cn.anran.aiassistant.direct.domain.PersonRepository
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.security.ProviderVault

/** A choice belongs to one running conversation, even when its physical WAV rotates. */
internal data class LiveSampleSession(
    val logical: String, val generation: Long, val service: String, val epoch: Long,
) {
    fun current(context: Context) = !OperationGate.busy &&
        context.getSharedPreferences("settings", 0).getLong("generation", 0) == generation &&
        this == open(logical, generation)

    companion object {
        fun open(logical: String, generation: Long, view: CaptureView = CaptureStatus.state.value,
                 service: String? = CaptureStatus.service.get(), epoch: Long = OperationGate.epoch.get()): LiveSampleSession? {
            if (logical.isBlank() || logical == "next" || logical == "self" || service == null ||
                view.logicalId != logical || view.mode !in setOf("ACTIVE", "OUTPUT_ISOLATED") ||
                view.waitingForInputRelease || view.pausedConversation || view.inputRecovering) return null
            return LiveSampleSession(logical, generation, service, epoch)
        }
    }
}

internal enum class SampleParticipant(val message: String) {
    ADDED("已加入本场识别人员，声纹可用后用于后续识别"),
    SELECTED("已在本场识别人员中"),
    FULL("本场识别人员已达上限，可在录制设置中调整"),
    EXCLUDED("未获准参与声纹比对，本场名单未更改"),
    CHANGED("对话或授权已变化，本场名单未更改"),
    FAILED("未能更新本场识别人员，可在录制设置中手动添加"),
}

/** Joining is an effect of a new, committed registration only. A worker may request a
 * future stream refresh, but must never add anyone (including a person removed meanwhile). */
internal object LiveSampleParticipants {
    fun decision(sample: VoiceSample, person: Person?, selected: Set<String>, capacity: Int,
                 current: Boolean, permitted: Boolean): SampleParticipant = when {
        !current || person == null || person.id != sample.personId || person.deleted || person.mergedInto != null ||
            person.revokedAt != null || person.consentAt != sample.consentAt ||
            person.consentVersion != sample.consentVersion || sample.deleteRequestedAt != null ||
            sample.reviewedAt == null -> SampleParticipant.CHANGED
        !permitted -> SampleParticipant.EXCLUDED
        person.id in selected -> SampleParticipant.SELECTED
        selected.size >= capacity -> SampleParticipant.FULL
        else -> SampleParticipant.ADDED
    }

    fun join(context: Context, session: LiveSampleSession, sampleId: String): SampleParticipant {
        val store = LocalStore.get(context)
        val dao = store.voices()
        val prefs = context.getSharedPreferences("settings", 0)
        val voicePermit = FileVoiceScope.shared.permit() ?: return SampleParticipant.CHANGED
        val configPermit = FileProviderConfiguration.dispatch.permit() ?: return SampleParticipant.CHANGED
        val capacity = VoiceIdentity.matchCapacity(ProviderVault(context).read())
        val sample = dao.sample(sampleId) ?: return SampleParticipant.CHANGED
        val source = store.recordings().find(sample.recordingId) ?: return SampleParticipant.CHANGED
        if (sample.generation != session.generation || source.logicalId.ifBlank { source.id } != session.logical ||
            !session.current(context) || !VoiceSuggestions.sampleAllowed(context, sample)) return SampleParticipant.CHANGED
        val people = dao.allPeople()
        val parents = PersonRepository.parents(people)
        val person = people.firstOrNull { it.id == sample.personId }
        val result = synchronized(SessionParticipants) {
            val extras = SessionParticipants.extras(context, session.logical)
            val selected = SessionParticipants.selected(context, extras).mapTo(mutableSetOf()) {
                PersonGraph.resolve(it, parents)
            }
            val allowed = prefs.getBoolean("cloud_voice", false) &&
                PersonMatchPreferences.read(prefs).includesMember(sample.personId, parents)
            val current = session.current(context) && FileVoiceScope.shared.allows(voicePermit) &&
                FileProviderConfiguration.dispatch.allows(configPermit)
            val outcome = decision(sample, person, selected, capacity, current, allowed)
            if (outcome == SampleParticipant.ADDED)
                SessionParticipants.save(context, session.logical, extras + sample.personId)
            outcome
        }
        // A previously enrolled person can participate before this particular sample is ready.
        if (result == SampleParticipant.ADDED) runCatching { refresh(context, session, sample.personId) }
        return result
    }

    fun ready(context: Context, sample: VoiceSample) {
        if (sample.state != "READY" || sample.deleteRequestedAt != null) return
        val logical = CaptureStatus.state.value.logicalId ?: return
        val session = LiveSampleSession.open(logical, sample.generation) ?: return
        if (!session.current(context)) return
        val store = LocalStore.get(context)
        val source = store.recordings().find(sample.recordingId) ?: return
        if (source.logicalId.ifBlank { source.id } != logical ||
            store.suggestions().forSample(sample.id)?.origin != VoiceSuggestionPolicy.HISTORY_SAMPLE_WINDOW) return
        refresh(context, session, sample.personId)
    }

    private fun refresh(context: Context, session: LiveSampleSession, personId: String) {
        val selected = SessionParticipants.selected(context, SessionParticipants.extras(context, session.logical))
        if (personId !in selected || !session.current(context)) return
        val roster = VoiceIdentity.roster(context, reportStatus = false, participants = selected)
        if (roster.isEmpty()) return
        val parents = PersonRepository.parents(LocalStore.get(context).voices().allPeople())
        val samples = roster.filter { PersonGraph.resolve(it.personId, parents) == personId }
            .mapTo(mutableSetOf()) { it.sampleId }
        if (samples.isNotEmpty()) DirectSpeech.get(context).participantReady(session, personId, samples)
    }
}
