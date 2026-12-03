package io.github.kachaya.ime.dictionary

import io.github.kachaya.ime.engine.Segment

/**
 * 候補確定時の単語学習・N-gram遷移学習ロジックを担当するヘルパークラスです。
 */
class CandidateLearner(private val dictionary: Dictionary) {

    fun learnSegments(
        segments: List<Segment>,
        lastCommittedCandidate: String?
    ): String? {
        var prevKey = if (lastCommittedCandidate.isNullOrBlank() || isPunctuation(lastCommittedCandidate)) "__BOS__" else lastCommittedCandidate
        var prevReading: String? = null
        var prevPosId: Int? = null
        var lastSurf: String? = null

        for (seg in segments) {
            val selected = seg.getSelectedCandidate()
            val raw = selected?.rawCandidate
            if (selected != null && !selected.isSuggestion() && !selected.isPrediction() && raw != null) {
                dictionary.addEntry(seg.reading, raw, selected.getPosId(), selected.getCost())
            }

            val surf = seg.getSelectedSurface()
            if (surf.isNotEmpty()) {
                val reading = selected?.entry?.reading ?: seg.reading
                val posId = selected?.getPosId()
                val cost = selected?.getCost()

                dictionary.learnTransition(prevKey, surf, prevReading, prevPosId, reading, posId, cost)

                prevKey = surf
                prevReading = reading
                prevPosId = posId
                lastSurf = surf
            }
        }
        return lastSurf
    }

    fun learnCandidateEntries(
        c: Candidate,
        defaultKey: String,
        defaultRaw: String,
        lastCommittedCandidate: String?
    ): String {
        val pathNode = c.viterbiPathNode
        if (pathNode != null) {
            var prevKey = if (lastCommittedCandidate.isNullOrBlank() || isPunctuation(lastCommittedCandidate)) "__BOS__" else lastCommittedCandidate
            var prevReading: String? = null
            var prevPosId: Int? = null

            var curr: io.github.kachaya.ime.viterbi.ViterbiDecoder.PathNode? = pathNode
            val words = ArrayList<io.github.kachaya.ime.viterbi.ViterbiDecoder.PathNode>()
            while (curr != null && curr.prev != null) {
                words.add(0, curr)
                curr = curr.prev
            }

            var fullSurface = ""
            for (w in words) {
                val r = if (!w.reading.isNullOrEmpty()) w.reading else defaultKey
                val s = w.surface ?: defaultRaw
                val p = w.posId
                val cost = w.cost

                dictionary.addEntry(r, s, p, cost)
                dictionary.learnTransition(prevKey, s, prevReading, prevPosId, r, p, cost)

                prevKey = s
                prevReading = r
                prevPosId = p
                fullSurface += s
            }

            if (fullSurface.isNotEmpty()) {
                return fullSurface
            }
        }

        val posId = c.getPosId()
        val cost = c.getCost()
        val surface = c.candidate ?: defaultRaw
        val reading = c.entry?.reading ?: defaultKey

        dictionary.addEntry(reading, surface, posId, cost)

        val prevKey = if (lastCommittedCandidate.isNullOrBlank() || isPunctuation(lastCommittedCandidate)) "__BOS__" else lastCommittedCandidate
        dictionary.learnTransition(prevKey, surface, null, null, reading, posId, cost)

        return surface
    }

    private fun isPunctuation(s: String): Boolean {
        if (s.isEmpty()) return true
        val c = s[0]
        return c == '。' || c == '、' || c == '！' || c == '？' || c == '\n' || c == ' ' || c == '　'
    }
}
