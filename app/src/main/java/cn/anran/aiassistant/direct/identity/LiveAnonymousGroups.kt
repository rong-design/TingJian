package cn.anran.aiassistant.direct.identity

import android.content.Context
import cn.anran.aiassistant.direct.capture.ActiveRecordingPcm
import cn.anran.aiassistant.direct.capture.CaptureStatus
import cn.anran.aiassistant.direct.capture.WaveFile
import cn.anran.aiassistant.direct.capture.WaveExcerpt
import cn.anran.aiassistant.direct.cloud.FileVoiceScope
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.data.CaptureGap
import cn.anran.aiassistant.direct.data.Recording
import cn.anran.aiassistant.direct.data.SampleRange
import cn.anran.aiassistant.direct.data.Utterance
import cn.anran.aiassistant.direct.maintenance.OperationGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.Channel
import java.lang.ref.WeakReference

/** Compare anonymous ASR groups across connections and uninterrupted WAV rotations during capture. */
internal class LiveAnonymousGroups(private val context: Context, private val generation: Long) {
    private data class Source(val record: Recording, val writer: WaveFile, val permit: Long, val epoch: Long,
                              val sealed: Map<String,AnonymousVoiceGroups.Part>)
    private data class Crop(val recording:String,val range:SampleRange)
    private data class Request(val source: Source, val crops: List<Crop>, val shortCrops: List<Crop>)
    private val requests = Channel<Request>(Channel.CONFLATED)
    private val revision = MutableStateFlow(0L)
    val revisions = revision.asStateFlow()
    private var source: Source? = null
    // Includes unprocessable crops, so an unsuitable sample cannot starve the next one.
    private var vectors: Map<Crop, ShortVoiceReviewPolicy.Embedding?> = emptyMap()
    private var shortVectors: Map<Crop, ShortVoiceReviewPolicy.Embedding?> = emptyMap()

    private fun current(value: Source) =
        ShortVoiceReview.authorized(context, generation) && FileVoiceScope.shared.allows(value.permit) &&
            !OperationGate.busy && OperationGate.epoch.get() == value.epoch &&
            ActiveRecordingPcm.writer(context, value.record, generation) === value.writer

    fun project(store: LocalStore, rows: List<Utterance>, breaks: Map<String, List<SampleRange>>,
                overlap: Map<String, SpeakerOverlapFrames>, protected: Set<String>,
                base: Map<String, HistorySpeakerDecision>, shortTurns: Boolean = false): Map<String, HistorySpeakerDecision> {
        val id = CaptureStatus.state.value.sessionId ?: return base
        if (!ShortVoiceReview.authorized(context,generation) || OperationGate.busy) return base
        val permit = FileVoiceScope.shared.permit() ?: return base
        val record = store.recordings().find(id) ?: return base
        val writer = ActiveRecordingPcm.writer(context, record, generation) ?: return base
        val window = window(context,store,record,writer,rows,breaks,overlap,generation)
        if (window == null && !shortTurns) return base
        val active = Source(record, writer, permit, OperationGate.epoch.get(),window?.sealed.orEmpty())
        if (!current(active)) return base
        val (ready, shortReady) = synchronized(this) {
            // Recording.samples can change at a checkpoint; only the writer and grants identify this cache.
            if (source?.writer !== writer || source?.permit != permit || source?.epoch != active.epoch)
                shortVectors = emptyMap()
            if (source?.writer !== writer || source?.permit != permit || source?.epoch != active.epoch || source?.sealed != active.sealed)
                vectors = emptyMap()
            source = active
            vectors to shortVectors
        }
        val probes = if (shortTurns) ShortAnonymousTurns.probes(rows.filter { it.recordingId == id },
            writer.checkpointSamples, breaks[id].orEmpty(), overlap[id]) else emptyList()
        val pendingShort = probes.asSequence().filter { ShortAnonymousTurns.eligible(it, base, protected) }
            .flatMap { it.ranges.asSequence() }.map { Crop(id, it) }.distinct()
            .filterNot(shortReady::containsKey).take(minOf(6, (MAX_SHORT_CROPS - shortReady.size).coerceAtLeast(0))).toList()
        fun withShortTurns(decisions: Map<String, HistorySpeakerDecision>) =
            if (!current(active)) base else ShortAnonymousTurns.project(probes, decisions, protected) { probe ->
                ShortAnonymousTurns.matches(probe) { range -> shortReady[Crop(id, range)] }
            }
        if (window == null) {
            if (pendingShort.isNotEmpty()) requests.trySend(Request(active, emptyList(), pendingShort))
            return withShortTurns(base)
        }
        val banks = window.banks
        val needed = linkedSetOf<Crop>()
        val links = mutableMapOf<AnonymousGroupPolicy.Slot, AnonymousGroupPolicy.Slot>()
        val signatures = mutableMapOf<Int, Map<Int, AnonymousGroupPolicy.Signature>>()
        fun signaturesAt(index: Int) = signatures.getOrPut(index) {
            val bank = banks[index]
            val signatures = mutableMapOf<Int,AnonymousGroupPolicy.Signature>()
            for ((tag,ranges) in bank.ranges) {
                val crops = ranges.map { Crop(bank.recording,it) }
                needed.addAll(crops.filterNot(ready::containsKey))
                val signature = AnonymousGroupPolicy.signature(crops.mapNotNull(ready::get))
                if (signature != null && crops.all(ready::containsKey)) signatures[tag] = signature
            }
            signatures
        }
        val previous = verified?.takeIf { proof ->
            proof.writer.get() === writer && proof.id == id && proof.epoch == active.epoch &&
                proof.generation == generation && proof.permit == permit && proof.sealed == window.sealed && proof.links.isNotEmpty()
        }
        val strict by lazy { previous?.let { currentLinks(it.banks,banks,it.links) }.orEmpty() }
        val prefixEnd by lazy { previous?.let {
            window.prefix(it,breaks[id].orEmpty(),overlap[id])
        } }
        var pendingTail = false
        for (index in 1 until banks.size) {
            // The previous live path handled single-speaker reconnects only. Competitive matches use the
            // existing sealed-bank policy when a normal physical rotation also participates in the window.
            if (window.sealed.isEmpty() && (banks[index-1].soleObservedTag == null || banks[index].soleObservedTag == null)) continue
            AnonymousGroupPolicy.extend(index, banks, links) { a, b ->
                val left = signaturesAt(a)
                val right = signaturesAt(b)
                val pending = listOf(a,b).any { i -> banks[i].ranges.values.any { ranges ->
                    ranges.any { !ready.containsKey(Crop(banks[i].recording,it)) }
                } }
                if (!pending) return@extend AnonymousGroupPolicy.match(banks[a],banks[b],left,right)
                // Each prior link was verified against its neighbor and, for a longer chain, its original root.
                val child = AnonymousGroupPolicy.Slot(b,banks[b].soleObservedTag ?: return@extend emptyMap())
                val root = previous?.links?.get(child) ?: return@extend emptyMap()
                if (a != b-1 && a != root.bank) return@extend emptyMap()
                if (child !in strict) {
                    if (b != banks.lastIndex || prefixEnd == null) return@extend emptyMap()
                    pendingTail = true
                }
                mapOf(child.tag to (banks[a].soleObservedTag ?: return@extend emptyMap()))
            }
        }
        val pendingBank = needed.take(minOf(12, (MAX_CROPS - ready.size).coerceAtLeast(0)))
        if (pendingBank.isNotEmpty() || pendingShort.isNotEmpty())
            requests.trySend(Request(active, pendingBank, pendingShort))
        if (!current(active)) return base
        val carriedTail = pendingTail && links.keys.any { it.bank == banks.lastIndex }
        val provenBanks = if (carriedTail) banks.dropLast(1) + previous!!.banks.last() else banks
        val tailRows = if (links.keys.any { it.bank == banks.lastIndex }) tailRows(window.observed,provenBanks.last()) else emptyMap()
        // Other pages see only the supported comparisons, including the cutoff of an unfinished extension.
        publish(VerifiedLinks(id,generation,permit,active.epoch,WeakReference(writer),provenBanks,links.toMap(),tailRows,window.sealed))
        if (links.isEmpty()) return withShortTurns(base)
        val output = base.toMutableMap()
        AnonymousGroupPolicy.project(window.observed, breaks, banks, links, protected, output,
            if (carriedTail) provenBanks.last().end else window.checkpoint,id)
        return withShortTurns(output)
    }

    /** Run on a worker dispatcher, outside Room and independent of audio capture and transcript display. */
    suspend fun collectEvidence() {
        val job = currentCoroutineContext()
        try {
            for (request in requests) {
                val active = request.source
                fun allowed() = job.isActive && current(active) && synchronized(this) { source?.sealed == active.sealed }
                var locked = false
                while (allowed() && !locked) {
                    locked = LocalVoiceEncoders.lock.tryLock()
                    if (!locked) delay(1500)
                }
                if (!locked) continue
                try {
                    val pcm = linkedMapOf<Crop, ByteArray>()
                    try {
                        val needed = (request.crops + request.shortCrops).distinct()
                        val available = synchronized(this) {
                            needed.filter { it in vectors || it in shortVectors }
                                .associateWithTo(linkedMapOf()) { if (it in vectors) vectors[it] else shortVectors[it] }
                        }
                        for (crop in needed) {
                            if (!allowed()) break
                            if (crop in available) continue
                            val r = crop.range
                            val bytes = if (crop.recording==active.record.id)
                                ActiveRecordingPcm.read(context, active.record, generation,r.start,r.end,64_000)
                            else {
                                val part=active.sealed[crop.recording] ?: continue
                                // Normal rotations use the app's sealed, original WAV. Recovered copies stay in the idle worker.
                                if (part.source.file.lastModified()!=part.modified) continue
                                WaveExcerpt(part.source.file,r.start,r.end,part.recording.samples).use { it.readSealedPcm(64_000) }
                            } ?: continue
                            pcm[crop] = bytes
                        }
                        if (pcm.isNotEmpty() && allowed()) {
                            val first = LocalVoiceEncoders.open(context, "eres2net-base")
                            try {
                                val second = LocalVoiceEncoders.open(context, "campplus-advanced")
                                try {
                                    available.putAll(pcm.mapValues { LocalVoiceEncoders.embed(first, second, it.value, ::allowed) })
                                } finally { second.release() }
                            } finally { first.release() }
                        }
                        synchronized(this) {
                            if (available.isNotEmpty() && source?.writer === active.writer && source?.permit == active.permit &&
                                source?.epoch == active.epoch && source?.sealed == active.sealed && allowed()) {
                                val bankResults = available.filterKeys { it in request.crops && it !in vectors }
                                val shortResults = available.filterKeys { it in request.shortCrops && it !in shortVectors }
                                if (bankResults.isNotEmpty() || shortResults.isNotEmpty()) {
                                    vectors = vectors + bankResults
                                    shortVectors = shortVectors + shortResults
                                    revision.value++
                                }
                            }
                        }
                    } finally { pcm.values.forEach { it.fill(0) } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: LinkageError) {
                    return
                } catch (_: Exception) {
                    // Keep the transcript available if the local comparison engine is unavailable.
                    return
                } finally { LocalVoiceEncoders.lock.unlock() }
                delay(1500)
            }
        } finally {
            requests.close()
            synchronized(this) { vectors = emptyMap(); shortVectors = emptyMap(); source = null }
        }
    }

    companion object {
        private const val MAX_CROPS = 512
        private const val MAX_SHORT_CROPS = 1536
        internal data class VerifiedLinks(val id: String, val generation: Long, val permit: Long, val epoch: Long,
            val writer: WeakReference<WaveFile>, val banks: List<AnonymousGroupPolicy.Bank>,
            val links: Map<AnonymousGroupPolicy.Slot, AnonymousGroupPolicy.Slot>, val tailRows: Map<String,SampleRange>,
            val sealed:Map<String,AnonymousVoiceGroups.Part>)
        internal data class Window(val observed:List<Utterance>,val banks:List<AnonymousGroupPolicy.Bank>,val checkpoint:Long,
                                  val sealed:Map<String,AnonymousVoiceGroups.Part>) {
            fun prefix(proof:VerifiedLinks,cuts:List<SampleRange>,overlap:SpeakerOverlapFrames?):Long? {
                val liveRows = observed.filter { it.recordingId==proof.id }
                val prior = banks.filter { it.recording!=proof.id }
                if (prior!=proof.banks.take(prior.size)) return null
                // Only recompute the active-file portion, whose clock restarts at zero on every rotation.
                val old = proof.banks.drop(prior.size).map { it.copy(followsRotation=false) }
                val now = banks.drop(prior.size).map { it.copy(followsRotation=false) }
                return verifiedPrefix(old,now,AnonymousGroupPolicy.sealedTurns(liveRows,checkpoint),liveRows,cuts,overlap,proof.tailRows,
                    hasSealedParent=prior.isNotEmpty())
            }
        }

        private fun window(context:Context,store:LocalStore,record:Recording,writer:WaveFile,rows:List<Utterance>,
                           breaks:Map<String,List<SampleRange>>,overlap:Map<String,SpeakerOverlapFrames>,generation:Long):Window? {
            if(rows.none { it.recordingId==record.id && it.final && !it.hidden }) return null
            val logical = record.logicalId.ifBlank { record.id }
            val sequence = store.business().conversationSegmentsNow(logical)
            return rotationWindow(record,writer.checkpointSamples,rows,breaks,overlap,sequence,{
                sequence.map { it.id }.chunked(400).flatMap { store.gaps().historyBoundaries(it,generation) } +
                    listOfNotNull(store.gaps().unanchoredInConversation(logical,generation))
            }) { AnonymousVoiceGroups.part(context,store,it,generation) }
        }

        internal fun rotationWindow(record:Recording,checkpoint:Long,rows:List<Utterance>,breaks:Map<String,List<SampleRange>>,
                                    overlap:Map<String,SpeakerOverlapFrames>,sequence:List<Recording>,gaps:()->List<CaptureGap>,
                                    checkedPart:(Recording)->AnonymousVoiceGroups.Part?):Window? {
            val byFile = rows.filter { it.final && !it.hidden }.groupBy { it.recordingId }
            val activeRows = byFile[record.id] ?: return null
            val activeIndex = sequence.indexOfFirst { it.id==record.id }
            if (activeIndex<0 || (sequence.getOrNull(activeIndex-1)?.endReason!="ROTATED" &&
                    activeRows.all { it.epoch==activeRows.first().epoch })) return null
            fun banks(id:String,limit:Long,turns:List<Utterance>) = AnonymousGroupPolicy.banks(
                AnonymousGroupPolicy.sealedTurns(turns,limit),breaks[id].orEmpty(),overlap[id],turns)
            var nextBanks = banks(record.id,checkpoint,activeRows)
            if (nextBanks.isEmpty()) return null
            val boundaries by lazy(gaps)
            val sealed = mutableMapOf<String,AnonymousVoiceGroups.Part>()
            val observed = activeRows.toMutableList()
            val groups = ArrayDeque<List<AnonymousGroupPolicy.Bank>>()
            var after = record
            for (index in activeIndex-1 downTo 0) {
                val before = sequence[index]
                if (before.endReason!="ROTATED") break
                val turns = byFile[before.id] ?: break
                val previousBanks = banks(before.id,before.samples,turns)
                val last = previousBanks.lastOrNull() ?: break
                if (!AnonymousVoiceGroups.continuousRotation(before,after,last,nextBanks.first(),boundaries,breaks)) break
                val part = checkedPart(before)?.takeIf { it.source.recoveredSha256==null } ?: break
                sealed[before.id] = part
                observed.addAll(AnonymousGroupPolicy.sealedTurns(turns,before.samples))
                groups.addFirst(listOf(nextBanks.first().copy(followsRotation=true)) + nextBanks.drop(1))
                nextBanks = previousBanks
                after = before
            }
            groups.addFirst(nextBanks)
            val all = groups.flatten()
            return if(all.size<2) null else Window(observed,all,checkpoint,sealed)
        }
        // Share only recording metadata and proven links across screens. PCM and embeddings stay in the worker.
        @Volatile private var verified: VerifiedLinks? = null
        private fun publish(value: VerifiedLinks) { verified = value }

        internal fun currentLinks(previous: List<AnonymousGroupPolicy.Bank>, banks: List<AnonymousGroupPolicy.Bank>,
                                  links: Map<AnonymousGroupPolicy.Slot, AnonymousGroupPolicy.Slot>) = links.filter { (child, root) ->
            (root.bank..child.bank).all { i ->
                val before = previous[i]
                val now = banks.getOrNull(i)
                now != null && now.recording == before.recording && now.epoch == before.epoch && now.cut == before.cut &&
                    now.soleObservedTag == before.soleObservedTag && now.ranges == before.ranges &&
                    (i == root.bank || AnonymousGroupPolicy.comparable(banks[i-1], now))
            }
        }

        internal fun tailRows(rows: List<Utterance>, tail: AnonymousGroupPolicy.Bank) =
            rows.asSequence().filter { it.recordingId == tail.recording && it.epoch == tail.epoch && it.startSample >= tail.start && it.endSample <= tail.end &&
                it.endSample > it.startSample }.associate { it.id to SampleRange(it.startSample,it.endSample) }

        /** Only an append after the last verified turn can reuse its prefix while new crops are pending. */
        internal fun verifiedPrefix(previous: List<AnonymousGroupPolicy.Bank>, banks: List<AnonymousGroupPolicy.Bank>,
                                    available: List<Utterance>, observed: List<Utterance>, cuts: List<SampleRange>,
                                    overlap: SpeakerOverlapFrames?, originalRows: Map<String,SampleRange>,
                                    hasSealedParent:Boolean=false): Long? {
            if (previous.size != banks.size || previous.isEmpty() || (previous.size==1 && !hasSealedParent)) return null
            val old = previous.last()
            val now = banks.last()
            if (old.soleObservedTag == null || now.end <= old.end ||
                now.copy(end = old.end, ranges = old.ranges) != old ||
                banks.dropLast(1) != previous.dropLast(1) ||
                observed.any { it.startSample < old.end && it.endSample > old.end } ||
                tailRows(observed,old) != originalRows) return null
            val prefix = AnonymousGroupPolicy.banks(available.filter { it.endSample <= old.end }, cuts, overlap, observed)
            return old.end.takeIf { prefix == previous }
        }

        fun applyLatest(context: Context, generation: Long, store: LocalStore, rows: List<Utterance>,
                        breaks: Map<String, List<SampleRange>>, overlap: Map<String, SpeakerOverlapFrames>,
                        protected: Set<String>, base: Map<String, HistorySpeakerDecision>): Map<String, HistorySpeakerDecision> {
            val proof = verified ?: return base
            if (proof.generation != generation || OperationGate.busy || OperationGate.epoch.get() != proof.epoch ||
                !FileVoiceScope.shared.allows(proof.permit) || !ShortVoiceReview.authorized(context, generation) ||
                CaptureStatus.state.value.sessionId != proof.id) return base
            val recording = store.recordings().find(proof.id) ?: return base
            val writer = proof.writer.get() ?: return base
            if (ActiveRecordingPcm.writer(context, recording, generation) !== writer) return base
            if (proof.links.isEmpty()) return base
            val window = window(context,store,recording,writer,rows,breaks,overlap,generation) ?: return base
            if (window.sealed!=proof.sealed) return base
            val banks = window.banks
            val strict = currentLinks(proof.banks,banks,proof.links)
            val end = if (strict.size == proof.links.size) null else
                window.prefix(proof,breaks[proof.id].orEmpty(),overlap[proof.id])
            val links = if (end != null) proof.links else strict
            if (links.isEmpty()) return base
            val output = base.toMutableMap()
            AnonymousGroupPolicy.project(window.observed,breaks,banks,links,protected,output,end ?: window.checkpoint,proof.id)
            return if(FileVoiceScope.shared.allows(proof.permit) && ShortVoiceReview.authorized(context,generation) &&
                !OperationGate.busy && OperationGate.epoch.get()==proof.epoch &&
                ActiveRecordingPcm.writer(context,recording,generation)===writer) output else base
        }
    }
}
