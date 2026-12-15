package cn.anran.aiassistant.direct.identity

/** Local similarities are evaluated directly across both groups. A chain of pairwise matches is insufficient. */
internal object WholeSpeakerMatch {
    const val SINGLETON_POLICY_VERSION = 3
    private const val SHORT_ANONYMOUS_ERES_FLOOR = .40
    private const val SHORT_ANONYMOUS_CAMP_FLOOR = .40
    data class Score(val eres: Double, val camp: Double) {
        fun reaches(eresFloor: Double, campFloor: Double) = eres >= eresFloor && camp >= campFloor
    }

    fun score(a: ShortVoiceReviewPolicy.Embedding, b: ShortVoiceReviewPolicy.Embedding) =
        Score(StreamVoiceReviewPolicy.cosine(a.eres, b.eres), StreamVoiceReviewPolicy.cosine(a.camp, b.camp))

    fun equivalent(a: List<ShortVoiceReviewPolicy.Embedding>, b: List<ShortVoiceReviewPolicy.Embedding>): Boolean =
        a.size >= 2 && b.size >= 2 && a.all { left -> b.all { right -> score(left, right).reaches(.66, .62) } }

    enum class Attachment { NO_REFERENCE, LOW_SIMILARITY, AMBIGUOUS, ATTACHED }
    data class AttachmentResult(val outcome: Attachment, val target: String? = null)

    fun singletonTarget(probe: ShortVoiceReviewPolicy.Embedding,
                        candidates: Map<String, List<List<ShortVoiceReviewPolicy.Embedding>>>) =
        singletonResult(probe, candidates).target

    /** Attach to an established speaker only. An attached turn never becomes evidence for other turns. */
    fun singletonResult(probe: ShortVoiceReviewPolicy.Embedding,
                        candidates: Map<String, List<List<ShortVoiceReviewPolicy.Embedding>>>,
                        anonymousCandidates: Set<String> = emptySet()): AttachmentResult {
        val scores = candidates.mapValues { (_, evidence) ->
            evidence.flatMap { references ->
                val values = references.map { score(probe, it) }
                values.indices.flatMap { first ->
                    (first + 1 until values.size).map { second ->
                        Score(minOf(values[first].eres, values[second].eres), minOf(values[first].camp, values[second].camp))
                    }
                }
            }.filter { it.eres.isFinite() && it.camp.isFinite() }
        }
        if (scores.values.all { it.isEmpty() }) return AttachmentResult(Attachment.NO_REFERENCE)
        val strict = scores.filterValues { it.any { pair -> pair.reaches(.65, .65) } }
        if (strict.isNotEmpty()) return pickSingleton(scores, strict, .65)
        val anonymous = scores.filter { (id, pairs) -> id in anonymousCandidates && pairs.any { it.reaches(.60, .60) } }
        if (anonymous.isEmpty()) return AttachmentResult(Attachment.LOW_SIMILARITY)
        return pickSingleton(scores, anonymous, .60)
    }

    private fun pickSingleton(scores: Map<String, List<Score>>, supported: Map<String, List<Score>>,
                              floor: Double): AttachmentResult {
        val winner = supported.entries.singleOrNull() ?: return AttachmentResult(Attachment.AMBIGUOUS)
        val rivals = scores.filterKeys { it != winner.key }.values.flatten()
        val separated = winner.value.any { best -> best.reaches(floor, floor) &&
            rivals.all { best.eres - it.eres >= .08 && best.camp - it.camp >= .08 } }
        return if (separated) AttachmentResult(Attachment.ATTACHED, winner.key)
        else AttachmentResult(Attachment.AMBIGUOUS)
    }

    fun sameAnonymousVoice(left: List<ShortVoiceReviewPolicy.Embedding>, right: List<ShortVoiceReviewPolicy.Embedding>): Boolean {
        if (left.size < 2 || right.size < 2) return false
        val canUseThreePairs = left.size >= 3 && right.size >= 3
        val minimumEres = if (canUseThreePairs) .54 else .58
        val minimumCamp = if (canUseThreePairs) .50 else .54
        val matrix = left.map { a ->
            val row = right.map { b ->
                val eres = StreamVoiceReviewPolicy.cosine(a.eres, b.eres)
                val camp = if (eres >= minimumEres) StreamVoiceReviewPolicy.cosine(a.camp, b.camp) else Double.NaN
                Score(eres, camp)
            }
            // No existing rule can accept this crop unless it has a direct witness on both models.
            if (row.none { it.reaches(minimumEres, minimumCamp) }) return false
            row
        }
        if (matrix.all { row -> row.all { it.reaches(.66, .62) } }) return true
        return independentPairs(matrix, .58, .54, 2) || canUseThreePairs && independentPairs(matrix, .54, .50, 3)
    }

    private fun independentPairs(matrix: List<List<Score>>, eres: Double, camp: Double, required: Int): Boolean {
        val columns = matrix.first().indices
        if (matrix.size < required || columns.count() < required) return false
        val edges = matrix.map { row -> columns.filter { row[it].reaches(eres, camp) } }
        if (edges.any { it.isEmpty() } || columns.any { column -> edges.none { column in it } }) return false
        val reachedRows = mutableSetOf(0)
        val reachedColumns = mutableSetOf<Int>()
        do {
            val oldSize = reachedRows.size
            reachedRows.forEach { reachedColumns.addAll(edges[it]) }
            edges.indices.filterTo(reachedRows) { row -> edges[row].any { it in reachedColumns } }
        } while (reachedRows.size != oldSize)
        if (reachedRows.size != matrix.size) return false
        val owner = IntArray(columns.count()) { -1 }
        fun assign(row: Int, seen: BooleanArray): Boolean {
            for (column in edges[row]) {
                if (seen[column]) continue
                seen[column] = true
                if (owner[column] < 0 || assign(owner[column], seen)) {
                    owner[column] = row
                    return true
                }
            }
            return false
        }
        return edges.indices.count { assign(it, BooleanArray(owner.size)) } >= required
    }

    fun groups(order: List<String>, checkpoint: () -> Unit = {}, matches: (String, String) -> Boolean): List<List<String>> {
        val result = mutableListOf<MutableList<String>>()
        for (item in order) {
            checkpoint()
            val compatible = result.filter { cluster -> cluster.all { matches(it, item) } }
            val target = compatible.singleOrNull()
            if (target != null) target.add(item) else result.add(mutableListOf(item))
        }
        return result
    }

    /**
     * Join short, unresolved turns only inside the caller's current conversation and only as anonymous
     * groups. Highest-confidence pairs establish anchors first; complete-link checks prevent a chain
     * of merely similar turns from pulling a different voice into the same group. The returned root
     * for each group is the earliest input item so existing speaker labels remain stable.
     */
    fun shortAnonymousGroups(
        candidates: List<Pair<String, ShortVoiceReviewPolicy.Embedding>>,
        checkpoint: () -> Unit = {},
    ): List<List<String>> {
        if (candidates.size < 2) return emptyList()
        val indexById = candidates.mapIndexed { index, pair -> pair.first to index }.toMap()
        require(indexById.size == candidates.size) { "Speaker crop IDs must be unique" }
        val vectors = candidates.associate { it.first to it.second }
        fun compatible(left: String, right: String): Boolean =
            score(vectors.getValue(left), vectors.getValue(right))
                .reaches(SHORT_ANONYMOUS_ERES_FLOOR, SHORT_ANONYMOUS_CAMP_FLOOR)

        val bestConfidence = DoubleArray(candidates.size) { Double.NEGATIVE_INFINITY }
        for (left in candidates.indices) {
            checkpoint()
            for (right in left + 1 until candidates.size) {
                if (right % 128 == 0) checkpoint()
                val pair = score(candidates[left].second, candidates[right].second)
                if (!pair.reaches(SHORT_ANONYMOUS_ERES_FLOOR, SHORT_ANONYMOUS_CAMP_FLOOR)) continue
                val confidence = minOf(pair.eres, pair.camp)
                bestConfidence[left] = maxOf(bestConfidence[left], confidence)
                bestConfidence[right] = maxOf(bestConfidence[right], confidence)
            }
        }
        val ranked = candidates.indices.sortedWith(
            compareByDescending<Int> { bestConfidence[it] }.thenBy { it }
        )
        val clusters = mutableListOf<MutableList<String>>()
        for (itemIndex in ranked) {
            checkpoint()
            val item = candidates[itemIndex].first
            val compatibleClusters = clusters.filter { cluster -> cluster.all { compatible(item, it) } }
            compatibleClusters.singleOrNull()?.add(item) ?: clusters.add(mutableListOf(item))
        }
        return clusters.asSequence()
            .filter { it.size > 1 }
            .map { cluster -> cluster.sortedBy(indexById::getValue) }
            .sortedBy { indexById.getValue(it.first()) }
            .toList()
    }
}
