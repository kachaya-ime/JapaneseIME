package io.github.kachaya.ime

import io.github.kachaya.ime.dictionary.Dictionary
import io.github.kachaya.ime.viterbi.ViterbiDecoder

/**
 * app モジュール本番の ViterbiDecoder および SystemDictionary を直接使用してテストを実行する
 * Standalone PC JVM 用 2-Stage Viterbi 変換エンジンテストプログラムです。
 */
object ViterbiEngineTest {

    @JvmStatic
    fun main(args: Array<String>) {
        println("==================================================")
        println("  2-Stage Viterbi Conversion Engine Test (App Engine)")
        println("==================================================")

        val dictionary = Dictionary(context = null)
        val decoder = ViterbiDecoder(dictionary, mNBest = 10)

        val testSentences = if (args.isNotEmpty()) args.toList() else listOf(
            "よろしくおねがいします",
            "いつもおせわになっております",
            "きょうはいいてんきですね",
            "じんこうちのうのはってん",
            "とうきょうとにすむ",
            "わたしのなまえはなかのです"
        )

        for ((index, text) in testSentences.withIndex()) {
            println("--------------------------------------------------")
            println("Query [${index + 1}]: $text")
            val startTime = System.nanoTime()

            val candidates = decoder.decode(text, boundaryIndices = null)

            val elapsedMs = (System.nanoTime() - startTime) / 1_000_000.0
            println("Execution Time: %.2f ms".format(elapsedMs))
            println("Top Candidates ($text):")

            if (candidates.isEmpty()) {
                println("  (No conversion candidates found)")
            } else {
                for ((rank, cand) in candidates.withIndex()) {
                    println("  [%2d] %s".format(rank + 1, cand.candidate))
                }
            }
            println()
        }
    }
}
