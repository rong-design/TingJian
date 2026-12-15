package cn.anran.aiassistant.direct.project

import android.content.Context
import android.os.SystemClock
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.cloud.StrategyAnalysis
import cn.anran.aiassistant.direct.capture.AudioImportRepository
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.domain.HistoryTitlePolicy
import cn.anran.aiassistant.direct.domain.PersonContextRepository
import cn.anran.aiassistant.direct.identity.ConversationSpeaker
import cn.anran.aiassistant.direct.identity.VoiceIdentity
import cn.anran.aiassistant.direct.identity.canDisplayTalkSource
import cn.anran.aiassistant.direct.identity.personShortCode
import cn.anran.aiassistant.direct.maintenance.OperationGate
import cn.anran.aiassistant.direct.sheets.LibraryContext
import cn.anran.aiassistant.direct.strategy.*
import cn.anran.aiassistant.direct.summary.PostMeetingSelection
import cn.anran.aiassistant.direct.summary.PostMeetingSettings
import cn.anran.aiassistant.direct.summary.SummaryEvidence
import cn.anran.aiassistant.direct.summary.SummaryRepository
import cn.anran.aiassistant.direct.summary.SummarySource
import cn.anran.aiassistant.direct.summary.SummarySourceGate
import java.time.ZoneId
import java.util.concurrent.Callable
import org.json.JSONObject

/** One short-lived, read-only projection per UI refresh or tap. Facts stay with their owning
 * analysis or summary job. No independent copy of a session is created. */
internal class EvidenceLookup(context: Context, private val generation: Long) {
    private val app = context.applicationContext
    private val db = LocalStore.get(app)
    private val repo = ProjectRepository(app, generation)
    private val index = ProjectIndex(db.maintenance(), generation)
    private val revision = VocabularySources.reminderRevision(app)
    private val epoch = VocabularySources.memoryEpoch(app)
    private val cross = VocabularySources.cross(app)
    private val now = System.currentTimeMillis()
    private val projects by lazy { repo.projects() }
    private val links = mutableMapOf<String, List<ProjectLink>>()
    private val bound = mutableMapOf<EvidenceVersion, () -> Boolean>()
    private val rows = mutableMapOf<EvidenceVersion, Utterance>()
    private var deadline = 0L

    private fun checkAccess() {
        check(!OperationGate.busy && SystemClock.elapsedRealtime() <= deadline &&
            VocabularySources.generation(app) == generation && VocabularySources.reminders(app) &&
            app.getSharedPreferences("settings", 0).getBoolean("cloud_ai", false) &&
            VocabularySources.reminderRevision(app) == revision && VocabularySources.memoryEpoch(app) == epoch)
    }

    private fun <T> read(budget: Long, action: () -> T): T = OperationGate.shared {
        deadline = SystemClock.elapsedRealtime() + budget
        checkAccess()
        val result = action()
        checkAccess()
        result
    }

    private fun allowed(project: Project) = !project.archived && !VocabularySources.muted(app, project.id)

    private fun facts(logicalIds: Set<String>, subject: String = ""): List<EvidenceFact> {
        val batches = EvidencePages.read(logicalIds) { ids, offset ->
            checkAccess()
            db.analysis().projectEvidence(generation, ids, "\"project_facts\":[", subject, offset)
        }
        return batches.flatMap { run ->
            checkAccess()
            val policy = JSONObject(run.policy)
            if (policy.optLong(EvidenceEvents.GRANT, -1) != epoch) return@flatMap emptyList()
            val raw = JSONObject(run.result).getJSONArray(EvidenceEvents.KEY)
            val ids = policy.getJSONArray(LiveAnalysis.NEW_SOURCES)
            val fresh = List(ids.length()) { ids.getString(it) }.toSet()
            val checked = EvidenceEvents.verified(raw, StrategyAnalysis.parseSources(run.sources), fresh)
            val recording = db.recordings().find(run.recordingId) ?: return@flatMap emptyList()
            val logical = recording.logicalId.ifBlank { recording.id }
            val included = links.getOrPut(logical) { repo.forConversation(logical).filter { it.included } }
            (0 until checked.length()).mapNotNull { i ->
                val event = checked.getJSONObject(i)
                if (subject.isNotBlank() && event.getString("subject") != subject) return@mapNotNull null
                val e = LiveEvidence.read(event)
                val origin = LiveAnalysis.origin(policy, e.sourceId) ?: return@mapNotNull null
                if (origin.recording != recording.id) return@mapNotNull null
                val link = EvidenceScope.link(projects, included, logical, recording.id, e) ?: return@mapNotNull null
                val fact = EvidenceEvents.fact(event, link.projectId, generation, logical, recording.id,
                    origin.startedAt + origin.sample / 16, link.updatedAt)
                bound[fact.version] = {
                    run.state == "COMPLETE" && db.analysis().find(run.id) == run &&
                        LibraryContext.current(app, policy) && PersonContextRepository.current(app, policy)
                }
                fact
            }
        } + imported(logicalIds, subject)
    }

    private fun imported(logicalIds: Set<String>, subject: String): List<EvidenceFact> {
        val jobs = EvidencePages.read(logicalIds) { ids, offset ->
            checkAccess()
            db.analysis().importEvidence(generation, ids, SummaryEvidence.KEY, subject, offset)
        }
        return jobs.flatMap { job ->
            checkAccess()
            val logical = job.logicalId
            val plan = JSONObject(job.plan)
            val bundle = plan.optJSONObject(SummaryEvidence.KEY) ?: return@flatMap emptyList()
            if (bundle.optLong("epoch", -1) != epoch || bundle.optString("request") != job.finalRequestId ||
                PostMeetingSettings.MINUTES !in PostMeetingSelection.of(job).published ||
                PostMeetingSelection.partial(job) || !index.eligible(logical)) return@flatMap emptyList()
            val final = db.summaries().request(bundle.getString("request")) ?: return@flatMap emptyList()
            if (final.logicalId != logical || final.generation != generation || final.state != "COMPLETE" ||
                final.kind != "FINAL") return@flatMap emptyList()
            val references = SummaryEvidence.citations(JSONObject(final.output))
            val included = links.getOrPut(logical) { repo.forConversation(logical).filter { it.included } }
            val events = bundle.getJSONArray("events")
            if (events.length() !in 1..2) return@flatMap emptyList()
            (0 until events.length()).mapNotNull { i ->
                val event = events.getJSONObject(i)
                if (subject.isNotBlank() && event.getString("subject") != subject) return@mapNotNull null
                val e = LiveEvidence.read(event)
                val cite = references.singleOrNull { it.source == e.sourceId && it.revision == e.revision &&
                    it.quote == e.quote } ?: return@mapNotNull null
                val row = db.speech().row(e.utteranceId) ?: return@mapNotNull null
                val recording = db.recordings().find(cite.recording) ?: return@mapNotNull null
                if (recording.endReason != AudioImportRepository.IMPORTED ||
                    recording.logicalId.ifBlank { recording.id } != logical ||
                    !SummaryEvidence.valid(event, cite, cite.quote)) return@mapNotNull null
                val link = EvidenceScope.link(projects, included, logical, recording.id, e) ?: return@mapNotNull null
                val fact = EvidenceEvents.fact(event, link.projectId, generation, logical, recording.id,
                    recording.startedAt + row.startSample / 16, link.updatedAt).copy(fromSummary = true)
                bound[fact.version] = {
                    job.state == "COMPLETE" && db.summaries().job(job.id) == job && row.displayText.trim() == e.quote &&
                        db.summaries().latestReadable(logical, generation)?.id == job.id &&
                        SummaryRepository.current(app, job)
                }
                fact
            }
        }
    }

    private fun source(version: EvidenceVersion): EvidenceSource? {
        checkAccess()
        val project = projects.singleOrNull { it.id == version.matter.projectId } ?: return null
        if (bound[version]?.invoke() != true) return null
        val logical = version.logicalId
        if (links[logical] != repo.forConversation(logical).filter { it.included } ||
            index.project(project.id) != project) return null
        val recording = db.recordings().find(version.recordingId) ?: return null
        if (recording.endedAt != null && (SummarySourceGate.waiting(app, db, logical, generation) ||
                db.summaries().physicalSources(logical, generation).any { it.tail != null })) return null
        val row = db.speech().row(version.utteranceId) ?: return null
        if (db.speech().speakerConflict(row.id) ||
            cn.anran.aiassistant.direct.identity.AssistantPlaybackProtection.read(db, listOf(recording.id)).overlaps(row)) return null
        val speaker = db.runInTransaction(Callable {
            val assignment = db.voices().assignment(row.id)
            val assignments = if (assignment == null) emptyMap() else mapOf(row.id to assignment)
            VoiceIdentity.historySpeakers(app, db, listOf(row), assignments, emptySet(), generation,
                scheduleReview = false)[row.id]
        })
        if (speaker?.simultaneousSpeech == true || speaker?.containsOverlap == true ||
            speaker?.overlapsAssistantPlayback == true || speaker?.automaticNameWithOverlap == true) return null
        val name = (speaker?.speaker as? ConversationSpeaker.Person)?.id?.takeIf { speaker.canDisplayTalkSource(it) }
            ?.let { db.voices().person(it) }?.takeIf { !it.deleted && it.mergedInto == null && it.revokedAt == null }
            ?.let { person ->
                val code = personShortCode(person, db.voices().allPeople())
                person.name + if (code.isEmpty()) "" else " · $code"
            }
        val title = HistoryTitlePolicy.display(db.business().displayTitleNow(logical), recording.startedAt)
        val nameSuffix = if (projects.count { it.name == project.name } > 1) " · " + project.id.take(6) else ""
        rows[version] = row
        return EvidenceSource(project.id, project.name + nameSuffix, title, generation, version.basisRevision,
            recording, row, name)
    }

    fun overview(projectId: String): List<EvidenceEntry> = read(2500) {
        val sessions = index.conversations(projectId).filter { it.included }.mapTo(mutableSetOf()) { it.ownerId }
        val access = EvidenceAccess(generation, now, ZoneId.systemDefault(), setOf(projectId))
        EvidenceMemory(access, ::source).overview(projectId, facts(sessions)).take(12)
    }

    fun reminder(logical: String, ignored: Set<EvidenceMatter>, delivered: Map<EvidenceReminderId, Long>,
                 visible: EvidenceReminderId? = null): EvidenceReminder? =
        read(650) {
            val capture = CaptureStatus.state.value
            if (EvidenceScope.session(capture) != logical || capture.mode == "PAUSED" && visible == null ||
                repo.forConversation(logical).none { it.included }) return@read null
            val fresh = facts(setOf(logical))
            if (fresh.isEmpty()) return@read null
            val enabled = projects.filter { allowed(it) &&
                (cross || fresh.any { f -> f.version.matter.projectId == it.id }) }.mapTo(mutableSetOf()) { it.id }
            val sessions = enabled.flatMap { id ->
                checkAccess()
                index.conversations(id).filter { it.included }.map { it.ownerId }
            }.toSet() - logical
            val access = EvidenceAccess(generation, now, ZoneId.systemDefault(), enabled, enabled, cross, ignored, delivered, visible = visible)
            val memory = EvidenceMemory(access, ::source)
            val rules = StrategyRepository.get(app).ruleSnapshot()
            val disabled = RuleInheritance.resolve(rules.rules, rules.context).disabledTopics
            for (candidate in memory.latest(fresh).take(4)) {
                val terms = candidate.terms ?: continue
                if (candidate.version.matter.projectId !in enabled || candidate.version.matter in ignored) continue
                val e = candidate.anchor
                val local = LocalRuleEngine.evaluate(rules.rules, rules.context, SourceText(e.sourceId, e.quote, e.revision, true))
                if (local.suppressed.isNotEmpty() || local.conflicts.isNotEmpty() ||
                    disabled.any { it.isNotBlank() && it in RuleInheritance.topic(e.quote) }) continue
                val history = facts(sessions, terms.subjectId)
                val found = memory.compare(candidate, history) ?: continue
                val current = CaptureStatus.state.value
                if (EvidenceScope.session(current) == logical &&
                    (current.mode != "PAUSED" || found.id == visible)) return@read found
            }
            null
        }

    /** Use only after recomputing and comparing the full displayed entry on the same lookup instance. */
    fun row(entry: EvidenceEntry): Utterance? {
        checkAccess()
        return rows[entry.reference.version]
    }
}

/** Imported files may arrive out of chronological order. SQL page order cannot decide a head.
 * Read through the final page, including the overlapping row, or abort the entire lookup. */
internal object EvidencePages {
    private const val PAGE = 64
    private const val MAX_ROWS = 256

    fun <T : Any> read(logicalIds: Set<String>, load: (List<String>, Int) -> List<T>): List<T> {
        val all = mutableListOf<T>()
        for (ids in logicalIds.chunked(300)) {
            var offset = 0
            var overlap: T? = null
            while (true) {
                val page = load(ids, offset)
                check(page.size <= PAGE + 1 && (overlap == null || page.firstOrNull() == overlap))
                check(all.size + page.size <= MAX_ROWS)
                all.addAll(page.take(PAGE))
                if (page.size <= PAGE) break
                overlap = page.last()
                offset += PAGE
            }
        }
        return all
    }
}

internal object EvidenceScope {
    fun session(state: cn.anran.aiassistant.direct.capture.CaptureView): String? = when (state.mode) {
        "ACTIVE", "OUTPUT_ISOLATED" -> state.logicalId
        "PAUSED" -> state.pausedEndLogical?.takeIf { state.pausedConversation }
        else -> null
    }

    fun link(projects: List<Project>, included: List<ProjectLink>, logical: String, recording: String,
             evidence: LiveEvidence): ProjectLink? {
        if (included.isEmpty()) return null
        // An archived project still owns its words. Never let an explicit archived hit fall
        // through to the only active project in this conversation.
        val allNames = projects.map { if (it.archived) it.copy(archived = false) else it }
        val matches = ProjectPolicy.propose(allNames, logical,
            listOf(SummarySource(recording, evidence.sourceId, evidence.revision, evidence.quote)), "local", emptyList(), 0)
        if (matches.isEmpty()) return included.singleOrNull()
        val unique = matches.singleOrNull()?.takeIf { it.included } ?: return null
        return included.singleOrNull { it.projectId == unique.projectId }
    }
}
