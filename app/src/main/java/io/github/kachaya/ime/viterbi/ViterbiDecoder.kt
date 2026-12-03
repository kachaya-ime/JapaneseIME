package io.github.kachaya.ime.viterbi

import io.github.kachaya.ime.BuildConfig
import io.github.kachaya.ime.dictionary.Candidate
import io.github.kachaya.ime.dictionary.Dictionary
import io.github.kachaya.ime.dictionary.WordEntry

/**
 * ViterbiアルゴリズムとN-best探索を用いて、読み（かな文字列）から最適な文節・文の変換候補を生成するデコーダークラスです。
 * Pure Kotlin / JVM 互換 (Android 依存なし)
 */
class ViterbiDecoder constructor(
    private val mDictionary: Dictionary?,
    private val mNBest: Int,
    maxWordLength: Int = DEFAULT_MAX_WORD_LENGTH,
    context: Any? = null
) {
    companion object {
        private val TAG = ViterbiDecoder::class.java.simpleName
        const val DEFAULT_MAX_WORD_LENGTH = 15
    }

    /**
     * Viterbi探索のラティス（格子）上のノードおよびパスの途中の状態を保持するクラスです。
     */
    class PathNode(
        val reading: String?,
        val surface: String?,
        val posId: Int,
        val cost: Int,
        type: Candidate.Type?,
        val prev: PathNode?,
        val totalCost: Int
    ) {
        val type: Candidate.Type = type ?: Candidate.Type.SYSTEM

        fun isLearningWord(): Boolean = type == Candidate.Type.LEARNING
    }

    val maxWordLength: Int = if (maxWordLength > 0) maxWordLength else DEFAULT_MAX_WORD_LENGTH

    private val mContext: Any? = context ?: mDictionary?.getContext()

    private fun println(obj: Any?) {
        try {
            val logClass = Class.forName("android.util.Log")
            val iMethod = logClass.getMethod("i", String::class.java, String::class.java)
            iMethod.invoke(null, TAG, obj.toString())
        } catch (_: Throwable) {
            kotlin.io.println(obj.toString())
        }
    }

    /**
     * 指定された読み文字列に対してViterbiアルゴリズムとN-best探索を実行し、変換候補のリストを生成します。
     *
     * @param key 変換対象の読み（かな文字列）
     * @param boundaryIndices 分割位置（文節境界）のインデックスリスト。
     * @return 生成された変換候補（Candidate）のリスト
     */
    fun decode(key: String?, boundaryIndices: List<Int>?): List<Candidate> {
        if (key.isNullOrEmpty()) {
            return emptyList()
        }

        val n = key.length
        @Suppress("UNCHECKED_CAST")
        val lattice = Array(n + 1) { ArrayList<PathNode>() }

        lattice[0].add(PathNode("", "", 0, 0, Candidate.Type.SYSTEM, null, 0))

        for (i in 0..<n) {
            val currentPaths = lattice[i]
            if (currentPaths.isEmpty()) {
                continue
            }

            val maxEnd = Math.min(n, i + maxWordLength)
            for (j in i + 1..maxEnd) {
                if (boundaryIndices != null) {
                    var crossesBoundary = false
                    for (b in boundaryIndices) {
                        if (i < b && j > b) {
                            crossesBoundary = true
                            break
                        }
                    }
                    if (crossesBoundary) {
                        continue
                    }
                }

                val subKey = key.substring(i, j)
                val entries = getEntries(subKey)
                if (entries.isEmpty()) {
                    continue
                }

                for (entry in entries) {
                    if (entry.surface.isEmpty()) continue

                    val posId = if (entry.posId != 0) entry.posId else (mDictionary?.findSystemDictId(subKey, entry.surface) ?: 0)
                    val isLearning = entry.isLearningWord()
                    val pathType = if (isLearning) Candidate.Type.LEARNING else Candidate.Type.SYSTEM

                    for (prevPath in currentPaths) {
                        val connCost = mDictionary?.getConnectionCost(prevPath.posId, posId) ?: 200
                        val newTotalCost = prevPath.totalCost + connCost + entry.cost

                        val newNode = PathNode(
                            subKey,
                            entry.surface,
                            posId,
                            entry.cost,
                            pathType,
                            prevPath,
                            newTotalCost
                        )

                        lattice[j].add(newNode)
                    }
                }

                if (lattice[j].size > mNBest * 4) {
                    lattice[j].sortWith { p1, p2 ->
                        val l1 = hasLearningWord(p1)
                        val l2 = hasLearningWord(p2)
                        if (l1 != l2) {
                            if (l1) -1 else 1
                        } else {
                            p1.totalCost.compareTo(p2.totalCost)
                        }
                    }
                    val trimmed = ArrayList<PathNode>()
                    val limit = Math.min(mNBest * 2, lattice[j].size)
                    for (k in 0..<limit) {
                        trimmed.add(lattice[j][k])
                    }
                    lattice[j] = trimmed
                }
            }
        }

        var finalPaths = lattice[n]
        if (finalPaths.isEmpty()) {
            return emptyList()
        }

        finalPaths.sortWith { p1, p2 ->
            val l1 = hasLearningWord(p1)
            val l2 = hasLearningWord(p2)
            if (l1 != l2) {
                if (l1) -1 else 1
            } else {
                p1.totalCost.compareTo(p2.totalCost)
            }
        }

        printDebugLog(finalPaths)

        val results = ArrayList<Candidate>()
        val seenSurfaces = HashSet<String>()

        for (path in finalPaths) {
            if (results.size >= mNBest) break

            var learningDictInvolved = false
            var curr: PathNode? = path
            val words = ArrayList<PathNode>()
            while (curr != null && curr.prev != null) {
                words.add(0, curr)
                if (curr.isLearningWord()) learningDictInvolved = true
                curr = curr.prev
            }

            val segmentSurfacesList: List<List<String>> = words.map { w ->
                if (w.isLearningWord()) {
                    listOf(w.surface.orEmpty())
                } else {
                    val r = w.reading.orEmpty().ifEmpty { w.surface.orEmpty() }
                    val candidates = mDictionary?.getCandidateSurfaces(r, w.posId)
                    if (!candidates.isNullOrEmpty()) candidates else listOf(w.surface.orEmpty())
                }
            }

            // 1. Primary candidate using top surface of each segment
            val primarySurface = words.indices.joinToString("") { i -> segmentSurfacesList[i][0] }
            if (primarySurface.isNotEmpty() && seenSurfaces.add(primarySurface)) {
                val fullEntry = WordEntry(key, primarySurface, path.posId, path.totalCost)
                val candidate = Candidate(primarySurface, primarySurface)
                    .setType(if (learningDictInvolved) Candidate.Type.LEARNING else Candidate.Type.SYSTEM)
                    .setEntry(fullEntry)
                    .setViterbiPathNode(path)
                results.add(candidate)
            }

            // 2. Stage 2 Attachment: Expand surface variants for segments with homophone choices
            for (i in words.indices) {
                if (results.size >= mNBest) break
                val variants = segmentSurfacesList[i]
                if (variants.size > 1) {
                    for (vIdx in 1 until minOf(variants.size, 5)) {
                        if (results.size >= mNBest) break
                        val altSurface = words.indices.joinToString("") { idx ->
                            if (idx == i) variants[vIdx] else segmentSurfacesList[idx][0]
                        }
                        if (altSurface.isNotEmpty() && seenSurfaces.add(altSurface)) {
                            val fullEntry = WordEntry(key, altSurface, path.posId, path.totalCost)
                            val candidate = Candidate(altSurface, altSurface)
                                .setType(if (learningDictInvolved) Candidate.Type.LEARNING else Candidate.Type.SYSTEM)
                                .setEntry(fullEntry)
                                .setViterbiPathNode(path)
                            results.add(candidate)
                        }
                    }
                }
            }
        }

        return results
    }

    private fun printDebugLog(finalPaths: List<PathNode>?) {
        if (!BuildConfig.DEBUG) {
            return
        }
        if (finalPaths.isNullOrEmpty()) {
            return
        }

        for ((index, path) in finalPaths.take(mNBest).withIndex()) {
            var curr: PathNode? = path
            val words = ArrayList<PathNode>()
            while (curr != null && curr.prev != null) {
                words.add(0, curr)
                curr = curr.prev
            }

            val fullPhrase = words.joinToString("") { it.surface.orEmpty() }

            val stage1Lattice = words.joinToString(" + ") { w ->
                val posStr = mDictionary?.getPosString(w.posId) ?: w.posId.toString()
                val r = if (!w.reading.isNullOrEmpty()) w.reading else w.surface
                "${r}[${posStr}]"
            }

            val stage2Surfaces = words.joinToString(" + ") { w ->
                val posStr = mDictionary?.getPosString(w.posId) ?: w.posId.toString()
                val r = if (!w.reading.isNullOrEmpty()) w.reading else w.surface
                val candidates = if (w.isLearningWord()) listOf(w.surface.orEmpty()) else mDictionary?.getCandidateSurfaces(r, w.posId)?.ifEmpty { listOf(w.surface.orEmpty()) } ?: listOf(w.surface.orEmpty())
                val altText = if (candidates.size > 1) "(${candidates.take(3).joinToString("/")})" else ""
                "${w.surface}$altText[${posStr}]"
            }

            println("  [%2d] %-16s (Score: %d)".format(index + 1, fullPhrase, path.totalCost))
            println("       └ Stage 1 Lattice: %s".format(stage1Lattice))
            println("       └ Stage 2 Surface: %s".format(stage2Surfaces))
        }
    }

    private fun hasLearningWord(path: PathNode?): Boolean {
        var curr = path
        while (curr != null && curr.prev != null) {
            if (curr.isLearningWord()) {
                return true
            }
            curr = curr.prev
        }
        return false
    }

    private fun getEntries(subKey: String): List<WordEntry> {
        val list = ArrayList<WordEntry>()
        if (mDictionary != null) {
            val learningEntries = mDictionary.getLearningDictEntries(subKey)
            val systemEntries = mDictionary.getSystemDictWordEntries(subKey)

            // Group system entries by posId to find min cost for Stage 1 Viterbi search
            val groupMap = HashMap<Int, WordEntry>()
            for (se in systemEntries) {
                val existing = groupMap[se.posId]
                if (existing == null || se.cost < existing.cost) {
                    groupMap[se.posId] = se
                }
            }

            val learningKeys = HashSet<String>()
            for (le in learningEntries) {
                learningKeys.add("${le.surface}_${le.posId}")
                learningKeys.add(le.surface)
                list.add(le)
            }

            for (groupEntry in groupMap.values) {
                val keyWithPos = "${groupEntry.surface}_${groupEntry.posId}"
                if (!learningKeys.contains(keyWithPos) && !learningKeys.contains(groupEntry.surface)) {
                    list.add(groupEntry)
                }
            }
        }
        return list
    }
}
