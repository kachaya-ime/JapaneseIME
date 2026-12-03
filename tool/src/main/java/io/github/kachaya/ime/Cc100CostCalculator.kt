package io.github.kachaya.ime

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * CC100 日本語コーパス (https://data.statmt.org/cc-100/ja.txt.xz) を使用して、
 * 辞書 TSV (sudachi_dict_v1.tsv) 内の単語出現頻度をストリーミングカウントし、
 * 単語コスト (-scale * log10(P(w)) + offset) を再計算・更新するツールクラスです。
 */
class Cc100CostCalculator(
    private val inputTsvPath: Path = Paths.get("work", "sudachi_dict_v1.tsv"),
    private val outputTsvPath: Path = Paths.get("work", "sudachi_dict_v1.tsv"),
    private val corpusPath: Path = Paths.get("work", "cc100_ja.txt"),
    private val maxCorpusLines: Long = DEFAULT_MAX_CORPUS_LINES,
    private val scale: Double = DEFAULT_SCALE,
    private val offset: Double = DEFAULT_OFFSET
) {

    data class TsvEntry(
        val reading: String,
        val surface: String,
        val posStr: String,
        val originalCost: Int,
        var cost: Int = originalCost,
        var frequency: Double = 0.0
    ) {
        fun toTsvString(): String = "$reading\t$surface\t$posStr\t$cost"
    }

    companion object {
        const val CC100_JA_URL = "https://data.statmt.org/cc-100/ja.txt.xz"
        const val DEFAULT_MAX_CORPUS_LINES = 10000L  // デフォルト読み込み行数 (10,000 件)
        const val DEFAULT_SCALE = 3500.0              // 対数確率スケール係数
        const val DEFAULT_OFFSET = 0.0                 // ベースオフセット
        const val MIN_COST = 0
        const val MAX_COST = 20000

        @JvmStatic
        fun main(args: Array<String>) {
            val corpusFile = if (args.isNotEmpty()) Paths.get(args[0]) else Paths.get("work", "cc100_ja.txt")
            val maxLines = if (args.size > 1) args[1].toLongOrNull() ?: DEFAULT_MAX_CORPUS_LINES else DEFAULT_MAX_CORPUS_LINES
            val calculator = Cc100CostCalculator(corpusPath = corpusFile, maxCorpusLines = maxLines)
            calculator.execute()
        }
    }

    fun recalculateParsedEntriesInMemory(
        entries: List<SudachiDictTsvBuilder.ParsedEntry>,
        tagToIdMap: Map<String, Int> = emptyMap(),
        matrixOutputPath: Path? = Paths.get("app/src/main/assets/dictionary/pos_matrix.bin")
    ): List<SudachiDictTsvBuilder.ParsedEntry> {
        val surfaceToEntriesMap = HashMap<String, ArrayList<SudachiDictTsvBuilder.ParsedEntry>>()
        for (e in entries) {
            surfaceToEntriesMap.computeIfAbsent(e.surface) { ArrayList() }.add(e)
        }

        var activeCorpusPath = corpusPath
        if (!Files.exists(activeCorpusPath) || Files.size(activeCorpusPath) == 0L) {
            val candidatePaths = listOf(
                Paths.get("downloads", "ja.txt.xz"),
                Paths.get("downloads", "cc100_ja.txt.xz"),
                Paths.get("work", "downloads", "ja.txt.xz"),
                Paths.get("work", "ja.txt.xz"),
                Paths.get("downloads", "ja.txt"),
                Paths.get("work", "cc100_ja.txt")
            )
            val found = candidatePaths.firstOrNull { Files.exists(it) && Files.size(it) > 0L }
            if (found != null) {
                activeCorpusPath = found
            } else {
                return entries
            }
        }

        val numAggPos = if (tagToIdMap.isNotEmpty()) tagToIdMap.size else 141
        val posTransitionCounts = Array(numAggPos) { LongArray(numAggPos) }

        println("\nStreaming CC100 corpus (${activeCorpusPath.fileName}) for in-memory word cost & POS transition learning ($maxCorpusLines lines)...")
        var totalCorpusLines = 0L
        var totalCorpusWords = 0L
        val maxWordLen = 15
        val surfaceFreqMap = HashMap<String, Long>()

        val logInterval = when {
            maxCorpusLines in 1L..50_000L -> 1000L
            else -> 10_000L // Progress displayed every 10,000 lines (~2-3 sec)
        }

        createCorpusReader(activeCorpusPath).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                totalCorpusLines++
                val text = line?.trim() ?: continue
                if (text.isEmpty()) continue

                val textLen = text.length
                var prevPosId = 0 // BOS
                var index = 0

                while (index < textLen) {
                    var matchedLen = 0
                    var matchedPosId = 102 // 名詞-普通名詞 default
                    var matchedSub = ""

                    val maxEnd = min(textLen, index + maxWordLen)
                    for (end in (index + 1)..maxEnd) {
                        val sub = text.substring(index, end)
                        val entryList = surfaceToEntriesMap[sub]
                        if (entryList != null && entryList.isNotEmpty()) {
                            matchedLen = end - index
                            matchedSub = sub
                            val posTag = entryList[0].posStr
                            matchedPosId = tagToIdMap[posTag] ?: 102
                        }
                    }

                    if (matchedLen > 0) {
                        surfaceFreqMap[matchedSub] = (surfaceFreqMap[matchedSub] ?: 0L) + 1L
                        totalCorpusWords++

                        if (prevPosId in 0 until numAggPos && matchedPosId in 0 until numAggPos) {
                            posTransitionCounts[prevPosId][matchedPosId]++
                        }
                        prevPosId = matchedPosId
                        index += matchedLen
                    } else {
                        index++
                    }
                }

                // Sentence end -> EOS
                if (prevPosId in 0 until numAggPos) {
                    posTransitionCounts[prevPosId][0]++
                }

                if (totalCorpusLines % logInterval == 0L || (maxCorpusLines > 0L && totalCorpusLines >= maxCorpusLines)) {
                    println("   Progress: $totalCorpusLines lines processed (Total words detected: $totalCorpusWords)...")
                }

                if (maxCorpusLines > 0L && totalCorpusLines >= maxCorpusLines) {
                    println("   Reached target limit ($maxCorpusLines lines). Finishing corpus reading.")
                    break
                }
            }
        }

        // Compute and save corpus-learned POS transition matrix
        if (matrixOutputPath != null && tagToIdMap.isNotEmpty()) {
            saveCorpusLearnedMatrix(posTransitionCounts, tagToIdMap, matrixOutputPath)
        }

        val vocabularySize = surfaceToEntriesMap.size.toDouble()
        val totalOccurrences = max(1L, totalCorpusWords).toDouble()
        val alpha = 0.5

        val updatedEntries = ArrayList<SudachiDictTsvBuilder.ParsedEntry>(entries.size)
        for ((surface, entryList) in surfaceToEntriesMap) {
            val totalSurfaceFreq = (surfaceFreqMap[surface] ?: 0L).toDouble()

            var weightSum = 0.0
            val weights = DoubleArray(entryList.size)
            for (i in entryList.indices) {
                val origCost = (entryList[i].cost.toIntOrNull() ?: 5000).toDouble()
                val w = kotlin.math.exp(-origCost / 2000.0)
                weights[i] = w
                weightSum += w
            }

            for (i in entryList.indices) {
                val origEntry = entryList[i]
                val freq = if (entryList.size == 1) totalSurfaceFreq else (if (weightSum > 0.0) totalSurfaceFreq * (weights[i] / weightSum) else totalSurfaceFreq / entryList.size)
                val prob = (freq + alpha) / (totalOccurrences + alpha * vocabularySize)
                val calculatedCost = min(MAX_COST, max(MIN_COST, (-scale * log10(prob) + offset).toInt()))

                updatedEntries.add(origEntry.copy(cost = calculatedCost.toString()))
            }
        }

        updatedEntries.sortWith(
            compareBy<SudachiDictTsvBuilder.ParsedEntry> { it.cost.toIntOrNull() ?: 5000 }
                .thenBy { it.reading }
                .thenBy { it.surface }
                .thenBy { it.posStr }
        )

        return updatedEntries
    }

    private fun saveCorpusLearnedMatrix(
        counts: Array<LongArray>,
        tagToIdMap: Map<String, Int>,
        outputPath: Path
    ) {
        val size = tagToIdMap.size
        println("\nCalculating corpus-learned POS transition matrix (${size}x${size})...")
        val matrix = Array(size) { ShortArray(size) { 20000.toShort() } }
        val alpha = 0.5

        val transScale = 500.0
        for (i in 0 until size) {
            var rowSum = 0L
            for (j in 0 until size) {
                rowSum += counts[i][j]
            }
            val denom = max(1.0, rowSum.toDouble() + alpha * size)

            for (j in 0 until size) {
                val prob = (counts[i][j].toDouble() + alpha) / denom
                val cost = min(10000, max(0, (-transScale * log10(prob)).toInt()))
                matrix[i][j] = cost.toShort()
            }
        }

        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { dos ->
            dos.writeShort(size)
            dos.writeShort(size)
            for (r in 0 until size) {
                for (c in 0 until size) {
                    dos.writeShort(matrix[r][c].toInt())
                }
            }
        }

        val bytes = baos.toByteArray()
        val parentOut = outputPath.parent
        if (parentOut != null) Files.createDirectories(parentOut)
        Files.write(outputPath, bytes)
        println("  Saved corpus-learned pos_matrix.bin (${size}x${size}) to: ${outputPath.toAbsolutePath()}")

        val workMatrix = Paths.get("work", "pos_matrix.bin")
        if (workMatrix.parent != null) Files.createDirectories(workMatrix.parent)
        Files.write(workMatrix, bytes)
        println("  Saved work pos_matrix.bin to: ${workMatrix.toAbsolutePath()}")
    }

    fun execute() {
        println("==================================================")
        println("      CC100 Corpus Word Cost Recalculator Tool")
        println("==================================================")
        println("Input TSV Path: ${inputTsvPath.toAbsolutePath()}")
        println("Output TSV Path: ${outputTsvPath.toAbsolutePath()}")
        println("Corpus Path: ${corpusPath.toAbsolutePath()}")
        println("Max Corpus Lines: ${if (maxCorpusLines > 0L) "$maxCorpusLines lines" else "Unlimited (All)"}")

        if (!Files.exists(inputTsvPath)) {
            System.err.println("Error: Input TSV file does not exist: ${inputTsvPath.toAbsolutePath()}")
            return
        }

        // 1. Read TSV dictionary entries
        println("\n1. Reading dictionary TSV file...")
        val entries = ArrayList<TsvEntry>()
        val surfaceToEntriesMap = HashMap<String, ArrayList<TsvEntry>>()

        Files.newBufferedReader(inputTsvPath, StandardCharsets.UTF_8).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (l.isEmpty() || l.startsWith("#")) continue
                val parts = l.split("\t")
                if (parts.size >= 4) {
                    val reading = parts[0]
                    val surface = parts[1]
                    val posStr = parts[2]
                    val origCost = parts[3].toIntOrNull() ?: 5000
                    val entry = TsvEntry(reading, surface, posStr, origCost)
                    entries.add(entry)

                    surfaceToEntriesMap.computeIfAbsent(surface) { ArrayList() }.add(entry)
                }
            }
        }
        println("   Reading completed: Total entries = ${entries.size} (Unique surfaces: ${surfaceToEntriesMap.size})")

        // 2. Check and prepare corpus file
        var activeCorpusPath = corpusPath
        if (!Files.exists(activeCorpusPath) || Files.size(activeCorpusPath) == 0L) {
            val candidatePaths = listOf(
                Paths.get("downloads", "ja.txt.xz"),
                Paths.get("downloads", "cc100_ja.txt.xz"),
                Paths.get("work", "downloads", "ja.txt.xz"),
                Paths.get("work", "ja.txt.xz"),
                Paths.get("downloads", "ja.txt"),
                Paths.get("work", "cc100_ja.txt")
            )
            val found = candidatePaths.firstOrNull { Files.exists(it) && Files.size(it) > 0L }
            if (found != null) {
                activeCorpusPath = found
            } else {
                val defaultXzPath = Paths.get("downloads", "ja.txt.xz")
                println("\n2. CC100 corpus file not found.")
                println("   Downloading automatically: $CC100_JA_URL -> ${defaultXzPath.toAbsolutePath()}")
                downloadFile(CC100_JA_URL, defaultXzPath)
                activeCorpusPath = defaultXzPath
            }
        }

        // 3. Streaming and decompressing CC100 corpus
        println("\n3. Streaming and decompressing CC100 corpus (${activeCorpusPath.fileName})...")
        var totalCorpusLines = 0L
        var totalCorpusWords = 0L
        val maxWordLen = 15
        val surfaceFreqMap = HashMap<String, Long>()

        val logInterval = when {
            maxCorpusLines in 1L..50_000L -> 1000L
            else -> 10_000L // Progress displayed every 10,000 lines (~2-3 sec)
        }

        createCorpusReader(activeCorpusPath).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                totalCorpusLines++
                val text = line?.trim() ?: continue
                if (text.isEmpty()) continue

                val textLen = text.length
                for (i in 0 until textLen) {
                    val endLimit = min(textLen, i + maxWordLen)
                    for (j in (i + 1)..endLimit) {
                        val sub = text.substring(i, j)
                        if (surfaceToEntriesMap.containsKey(sub)) {
                            surfaceFreqMap[sub] = (surfaceFreqMap[sub] ?: 0L) + 1L
                            totalCorpusWords++
                        }
                    }
                }

                if (totalCorpusLines % logInterval == 0L || (maxCorpusLines > 0L && totalCorpusLines >= maxCorpusLines)) {
                    println("   Progress: $totalCorpusLines lines processed (Total words detected: $totalCorpusWords)...")
                }

                if (maxCorpusLines > 0L && totalCorpusLines >= maxCorpusLines) {
                    println("   Reached target limit ($maxCorpusLines lines). Finishing corpus reading.")
                    break
                }
            }
        }
        println("   Corpus analysis completed: Total lines $totalCorpusLines, Total words detected: $totalCorpusWords")

        // 4. Frequency allocation and cost recalculation
        println("\n4. Frequency allocation using original cost weights and cost recalculation...")
        val vocabularySize = surfaceToEntriesMap.size.toDouble()
        val totalOccurrences = max(1L, totalCorpusWords).toDouble()
        val alpha = 0.5 // Smoothing factor

        for ((surface, entryList) in surfaceToEntriesMap) {
            val totalSurfaceFreq = (surfaceFreqMap[surface] ?: 0L).toDouble()

            if (entryList.size == 1) {
                entryList[0].frequency = totalSurfaceFreq
            } else {
                var weightSum = 0.0
                val weights = DoubleArray(entryList.size)
                for (i in entryList.indices) {
                    val origCost = entryList[i].originalCost.toDouble()
                    val w = kotlin.math.exp(-origCost / 2000.0)
                    weights[i] = w
                    weightSum += w
                }
                if (weightSum > 0.0) {
                    for (i in entryList.indices) {
                        entryList[i].frequency = totalSurfaceFreq * (weights[i] / weightSum)
                    }
                } else {
                    val equalShare = totalSurfaceFreq / entryList.size
                    for (e in entryList) {
                        e.frequency = equalShare
                    }
                }
            }
        }

        for (entry in entries) {
            val freq = entry.frequency
            // Lidstone Smoothing: P(w) = (f(w) + alpha) / (N + alpha * V)
            val prob = (freq + alpha) / (totalOccurrences + alpha * vocabularySize)
            val calculatedCost = (-scale * log10(prob) + offset).toInt()
            entry.cost = min(MAX_COST, max(MIN_COST, calculatedCost))
        }

        // 5. Sorting and TSV export
        println("\n5. Sorting entries by lowest cost (Cost -> Reading -> Surface -> POS) and writing TSV...")
        entries.sortWith(
            compareBy<TsvEntry> { it.cost }
                .thenBy { it.reading }
                .thenBy { it.surface }
                .thenBy { it.posStr }
        )

        val parentOut = outputTsvPath.parent
        if (parentOut != null) Files.createDirectories(parentOut)
        Files.newBufferedWriter(outputTsvPath, StandardCharsets.UTF_8).use { writer ->
            for (entry in entries) {
                writer.write(entry.toTsvString())
                writer.newLine()
            }
        }

        println("--------------------------------------------------")
        println("Cost recalculation completed!")
        println("  Output TSV File: ${outputTsvPath.toAbsolutePath()}")
        println("==================================================")
    }

    @Throws(IOException::class)
    private fun createCorpusReader(path: Path): BufferedReader {
        val fileName = path.fileName.toString().lowercase()
        val isXz = fileName.endsWith(".xz")
        val isGz = fileName.endsWith(".gz")

        val fileStream = Files.newInputStream(path)
        val bufferedStream = java.io.BufferedInputStream(fileStream, 65536)

        val uncompressedStream = when {
            isXz -> org.tukaani.xz.XZInputStream(bufferedStream)
            isGz -> java.util.zip.GZIPInputStream(bufferedStream)
            else -> bufferedStream
        }

        return BufferedReader(InputStreamReader(uncompressedStream, StandardCharsets.UTF_8), 65536)
    }

    private fun downloadFile(urlString: String, outputPath: Path) {
        val parent = outputPath.parent
        if (parent != null) Files.createDirectories(parent)

        var url = URI.create(urlString).toURL()
        var conn = url.openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Mozilla/5.0")

        var status = conn.responseCode
        while (status == HttpURLConnection.HTTP_MOVED_TEMP
            || status == HttpURLConnection.HTTP_MOVED_PERM
            || status == HttpURLConnection.HTTP_SEE_OTHER
        ) {
            val redirectUrl = conn.getHeaderField("Location")
            url = URI.create(redirectUrl).toURL()
            conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            status = conn.responseCode
        }

        if (status != HttpURLConnection.HTTP_OK) {
            throw IOException("Download failed with HTTP status: $status ($urlString)")
        }

        conn.inputStream.use { input ->
            Files.newOutputStream(outputPath).use { output ->
                val buffer = ByteArray(16384)
                var read: Int
                while (input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                }
            }
        }
        println("  Download completed: ${outputPath.fileName}")
    }
}
