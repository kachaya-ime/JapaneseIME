package io.github.kachaya.ime

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipInputStream

/**
 * Sudachi 辞書の生テキスト CSV (V1 フォーマット専用: small_lex, core_lex, notcore_lex) をダウンロード・統合し、
 * 「読み\t表記\t品詞\tコスト」形式の TSV ファイルを生成するツールクラスです。
 * 日本語 IME で不要なエントリをフィルタリングし、除外されたエントリは理由付きでデバッグ用ファイルに記録します。
 */
class SudachiDictTsvBuilder(
    private val workDir: Path = Paths.get("work", "sudachidict-raw-v1"),
    private val outputTsvPath: Path = Paths.get("work", "sudachi_dict_v1.tsv"),
    private val debugTsvPath: Path = Paths.get("work", "sudachi_skipped_entries.tsv"),
    private val posDefPath: Path = Paths.get("work", "pos-id.def"),
    private val posBinPath: Path = Paths.get("app", "src", "main", "assets", "dictionary", "pos_id.bin"),
    private val version: String = DEFAULT_VERSION
) {

    /**
     * Sudachi V1 形式の解析済みエントリ構造体。
     * フィールド名および構成は Sudachi V1 ユーザー辞書フォーマット仕様に準拠しています。
     */
    data class ParsedEntry(
        val indexForm: String = "",       // 0 Index_Form: 解析用表記
        val leftId: Int = 0,               // 1 Left_Id: 左連接 ID
        val rightId: Int = 0,              // 2 Right_Id: 右連接 ID
        val cost: String = "",             // 3 Cost: コスト
        val headword: String = "",         // 4 Headword: 見出し表記
        val pos1: String = "*",            // 5 POS1: 品詞 1
        val pos2: String = "*",            // 6 POS2: 品詞 2
        val pos3: String = "*",            // 7 POS3: 品詞 3
        val pos4: String = "*",            // 8 POS4: 品詞 4
        val pos5: String = "*",            // 9 POS5: 品詞 (活用型)
        val pos6: String = "*",            // 10 POS6: 品詞 (活用形)
        val readingForm: String = "",     // 11 Reading_Form: 読み (全角カタカナ)
        val normalizedForm: String = "",  // 12 Normalized_Form: 正規化形情報
        val dictionaryForm: String = "",  // 13 Dictionary_Form: 辞書形情報
        val mode: String = "",            // 14 Mode: 分割タイプ
        val splitA: String = "",          // 15 Split_A: A 単位分割情報
        val splitB: String = "",          // 16 Split_B: B 単位分割情報
        val wordStructure: String = "",   // 17 Word_Structure: 語構成情報
        val synonymGroups: String = "",   // 18 Synonym_Groups: 同義語グループ ID 情報
        val splitC: String = "",          // 19 Split_C: C 単位分割情報
        val userData: String = "",        // 20 User_Data: ユーザーデータ
        val posId: String = "",           // 21 POS_Id: 品詞 ID
        val referenceId: String = "",     // 22 Reference_Id: 参照 ID

        // --- IME ビルド用の動的計算プロパティ (二重保持防止) ---
        val explicitSurface: String = ""  // 大文字補完等で指定された優先表記
    ) {
        /** 表示用見出し語 (優先表記 ➔ Headword ➔ IndexForm) */
        val surface: String get() {
            if (explicitSurface.isNotBlank()) return explicitSurface
            if (headword.isNotBlank() && headword != "*") return headword
            return indexForm
        }

        /** ひらがな読み (Reading_Form から動的に変換) */
        val reading: String get() {
            val raw = readingForm.ifBlank { surface }
            return katakanaToHiragana(raw)
        }

        /** 集約品詞タグ (POS1〜POS6 から動的に計算) */
        val posStr: String get() = getInflectedPos(listOf(pos1, pos2, pos3, pos4, pos5, pos6))
        /** 構成単語数 (SplitA, SplitB, WordStructure のスラッシュ区切り構成要素数) */
        val componentCount: Int get() {
            val partsA = splitA.split("/").filter { it.isNotBlank() && it != "*" }
            val partsB = splitB.split("/").filter { it.isNotBlank() && it != "*" }
            val partsStruct = wordStructure.split("/").filter { it.isNotBlank() && it != "*" }
            return maxOf(partsA.size, partsB.size, partsStruct.size)
        }

        fun toTsvString(): String = "$reading\t$surface\t$posStr\t$cost"
    }

    companion object {
        const val DEFAULT_VERSION = "20261015"
        const val BASE_URL = "http://sudachi.s3-website-ap-northeast-1.amazonaws.com/sudachidict-raw/v1"
        const val UNIDIC_212_URL = "https://clrd.ninjal.ac.jp/unidic_archive/cwj/2.1.2/unidic-mecab-2.1.2_src.zip"

        private val TARGET_ARCHIVES = listOf(
            "small_lex.zip",
            "core_lex.zip",
            "notcore_lex.zip"
        )

        /**
         * エントリの除外判定を行い、不要な場合は除外理由を返します。
         * 有効なエントリの場合は null を返します。
         */
        fun getDiscardReason(entry: ParsedEntry): String? {
            // 記号・補助記号の基本判定
            if (entry.pos1 == "記号" || entry.pos1 == "補助記号") {
                if (entry.pos1 == "補助記号" && entry.pos2 == "ＡＡ") return "補助記号-ＡＡ"
                return null
            }

            // 空白品詞の除外
            if (entry.pos1 == "空白") return "空白品詞"

            // ルール 1: 4個以上の構成要素からなる長大複合語の除外 (2〜3要素の標準語句「名前」「東京都」等は保持)
            if (entry.componentCount >= 4) {
                return "4個以上の長大複合語"
            }

            // ルール 2: 感動詞-フィラー / 形状詞-タリ の除外
            if (entry.pos1 == "感動詞" && entry.pos2 == "フィラー") return "感動詞-フィラー"
            if (entry.pos1 == "形状詞" && entry.pos2 == "タリ") return "形状詞-タリ"

            // ルール 3: 古語活用(文語)・已然形・ク語法の文法要素除外
            if (entry.pos5.contains("文語")) return "古語活用(文語)"
            if (entry.pos6.startsWith("已然形") || entry.pos6.startsWith("ク語法")) return "古語活用形(已然形/ク語法)"

            // ルール 4: 用言 (動詞・形容詞・助動詞) のダミー定義 (活用形未指定) 除外
            if (entry.pos1 in setOf("動詞", "形容詞", "助動詞") && entry.pos6 == "*") {
                return "用言ダミー定義(活用形未指定)"
            }

            // ルール 5: 付属語・機能語 (助詞・助動詞・連体詞・接頭辞・接続詞) へのカタカナ・長音混入除外
            if (entry.pos1 in setOf("助詞", "助動詞", "連体詞", "接頭辞", "接続詞") && containsKatakanaOrProlonged(entry.surface)) {
                return "付属語・機能語へのカタカナ・長音混入"
            }

            // ルール 6: 表記と読みが仮名・長音のみで構成され、カタカナ化した表記と読み(カタカナ)が一致しない場合
            val katakanaReading = entry.readingForm.ifBlank { hiraganaToKatakana(entry.reading) }
            if (isAllKanaAndProlonged(entry.surface) && isAllKanaAndProlonged(katakanaReading)) {
                val surfaceKatakana = hiraganaToKatakana(entry.surface)
                if (surfaceKatakana != katakanaReading) {
                    return "仮名表記と読みの不一致"
                }
            }

            // ルール 7: 人名で 2 個以上の構成要素(姓+名等)に分割可能なフルネーム結合語を除外
            if ((entry.pos2 == "人名" || entry.pos3 == "人名") && entry.componentCount >= 2) {
                return "人名フルネーム(姓+名)"
            }

            // ルール 8: 活用語 (動詞・形容詞・助動詞等) のうち、
            // 辞書形 (DictionaryForm) と正規化辞書形 (NormalizedForm) の漢字構成が同じで、
            // 送り仮名表記のみが不一致の誤り・非標準送り仮名表記を除外 (※ 名詞の送り仮名省略「引越」「受付」等は許容)
            val isInflectedPos = entry.pos1 == "動詞" ||
                    entry.pos1 == "形容詞" ||
                    entry.pos1 == "助動詞" ||
                    (entry.pos1 == "接尾辞" && (entry.pos2 == "動詞的" || entry.pos2 == "形容詞的"))

            if (isInflectedPos && containsKanji(entry.surface) && entry.normalizedForm.isNotBlank() && entry.normalizedForm != "*") {
                val normalizedTarget = entry.normalizedForm.split(",")[0].trim().removeSurrounding("\"")
                val baseForm = entry.dictionaryForm.ifBlank { entry.surface }.split(",")[0].trim().removeSurrounding("\"")

                if (containsKanji(normalizedTarget) && normalizedTarget != "*") {
                    val baseKanji = extractKanji(baseForm)
                    val targetKanji = extractKanji(normalizedTarget)
                    if (baseKanji.isNotEmpty() && baseKanji == targetKanji && !baseForm.equals(normalizedTarget, ignoreCase = true)) {
                        return "非標準送り仮名(正規化形不一致)"
                    }
                }
            }

            return null
        }

        /**
         * 品詞タプル (POS1..POS6) から集約済みの品詞＋活用型＋基本活用形タグを生成します。
         */
        fun getInflectedPos(posTuple: List<String>): String {
            if (posTuple.isEmpty()) return "名詞-普通名詞"
            val major = posTuple.getOrElse(0) { "*" }.trim()
            val sub1 = posTuple.getOrElse(1) { "*" }.trim()
            val inflType = posTuple.getOrElse(4) { "*" }.trim()
            val rawInflForm = posTuple.getOrElse(5) { "*" }.trim()

            val baseInflForm = when (val form = rawInflForm.split("-")[0]) {
                "終止形", "連体形" -> "終止連体形"
                else -> form
            }

            // 1. 単一タグ品詞
            when (major) {
                "代名詞" -> return "代名詞"
                "副詞" -> return "副詞"
                "形状詞" -> return "形状詞"
                "感動詞" -> return "感動詞"
                "接続詞" -> return "接続詞"
                "接頭辞" -> return "接頭辞"
                "補助記号" -> return "補助記号"
                "記号" -> return "記号"
                "連体詞" -> return "連体詞"
            }

            // 2. 名詞
            if (major == "名詞") {
                return when (sub1) {
                    "助動詞語幹" -> "名詞-助動詞語幹"
                    "固有名詞" -> "名詞-固有名詞"
                    "数詞" -> "名詞-数詞"
                    else -> "名詞-普通名詞"
                }
            }

            // 3. 助詞
            if (major == "助詞") {
                return if (sub1.isNotBlank() && sub1 != "*") "助詞-$sub1" else "助詞-格助詞"
            }

            // 4. 接尾辞
            if (major == "接尾辞") {
                if (sub1 == "名詞的") return "接尾辞-名詞的"
                if (sub1 == "形状詞的") return "接尾辞-形状詞的"
                if (sub1 == "動詞的") {
                    val baseType = when {
                        inflType.startsWith("上一段") || inflType.startsWith("下一段") -> "一段"
                        else -> "五段"
                    }
                    return "接尾辞-動詞的-$baseType-$baseInflForm"
                }
                if (sub1 == "形容詞的") {
                    return "接尾辞-形容詞的-$baseInflForm"
                }
                return "接尾辞-名詞的"
            }

            // 5. 動詞
            if (major == "動詞") {
                val baseType = when {
                    inflType.startsWith("カ行変格") || inflType.startsWith("カ変") -> "カ変"
                    inflType.startsWith("サ行変格") || inflType.startsWith("サ変") -> "サ変"
                    inflType.startsWith("上一段") || inflType.startsWith("下一段") -> "一段"
                    else -> "五段"
                }
                return "動詞-$baseType-$baseInflForm"
            }

            // 6. 形容詞
            if (major == "形容詞") {
                return "形容詞-$baseInflForm"
            }

            // 7. 助動詞
            if (major == "助動詞") {
                val baseType = when {
                    inflType.contains("タ") && !inflType.contains("タイ") -> "タ"
                    inflType.contains("タイ") -> "タイ"
                    inflType.contains("ダ") -> "ダ"
                    inflType.contains("デス") -> "デス"
                    inflType.contains("ナイ") -> "ナイ"
                    inflType.contains("ヌ") -> "ヌ"
                    inflType.contains("マス") -> "マス"
                    inflType.contains("ラシイ") -> "ラシイ"
                    inflType.contains("レル") || inflType.contains("ラレル") -> "レル"
                    inflType.startsWith("五段") -> "連用五段"
                    else -> "連用一段"
                }
                return "助動詞-$baseType-$baseInflForm"
            }

            // フォールバック
            return "名詞-普通名詞"
        }

        /**
         * 16進数 Unicode エスケープ文字列 (\uXXXX) を対応する文字に復元・デコードします。
         */
        fun unescapeUnicode(input: String): String {
            if (!input.contains("\\u")) return input
            val sb = StringBuilder(input.length)
            var i = 0
            while (i < input.length) {
                if (i + 5 < input.length && input[i] == '\\' && input[i + 1] == 'u') {
                    val hex = input.substring(i + 2, i + 6)
                    try {
                        val code = hex.toInt(16)
                        sb.append(code.toChar())
                        i += 6
                        continue
                    } catch (_: NumberFormatException) {
                        // 16進数パース失敗時はフォールバック
                    }
                }
                sb.append(input[i])
                i++
            }
            return sb.toString()
        }

        private fun sanitizeTsvField(text: String): String {
            return unescapeUnicode(text)
                .replace("\uFEFF", "")
                .replace("\t", " ")
                .replace("\r", "")
                .replace("\n", "")
                .trim()
        }

        /**
         * 全角カタカナを全角ひらがなに変換します。
         */
        fun katakanaToHiragana(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text) {
                if (ch in '\u30A1'..'\u30F6') { // ァ .. ヶ
                    sb.append((ch.code - 0x60).toChar())
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        /**
         * 全角ひらがなを全角カタカナに変換します。
         */
        fun hiraganaToKatakana(text: String): String {
            val sb = StringBuilder(text.length)
            for (ch in text) {
                if (ch in '\u3041'..'\u3096') { // ぁ .. ゖ
                    sb.append((ch.code + 0x60).toChar())
                } else {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        /**
         * 文字列から漢字 (Kanji) のみを抽出します。
         */
        fun extractKanji(text: String): String {
            val sb = StringBuilder()
            for (ch in text) {
                if (ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF') {
                    sb.append(ch)
                }
            }
            return sb.toString()
        }

        /**
         * 文字列がひらがな、カタカナ、および長音符 (ー) のみで構成されているか判定します。
         */
        fun isAllKanaAndProlonged(text: String): Boolean {
            if (text.isEmpty()) return false
            for (ch in text) {
                val isHiragana = ch in '\u3041'..'\u3096' || ch in '\u309D'..'\u309E'
                val isKatakana = ch in '\u30A1'..'\u30F6' || ch in '\u30FE'..'\u30FF'
                val isProlonged = ch == 'ー'
                if (!isHiragana && !isKatakana && !isProlonged) {
                    return false
                }
            }
            return true
        }

        /**
         * 文字列にカタカナまたは長音符 (ー) が含まれているか判定します。
         */
        fun containsKatakanaOrProlonged(text: String): Boolean {
            for (ch in text) {
                if (ch in '\u30A1'..'\u30F6' || ch in '\u30FE'..'\u30FF' || ch == 'ー') {
                    return true
                }
            }
            return false
        }

        /**
         * 文字列に漢字が含まれているか判定します。
         */
        fun containsKanji(text: String): Boolean {
            for (ch in text) {
                if (ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF') {
                    return true
                }
            }
            return false
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val builder = SudachiDictTsvBuilder()
            builder.build()
        }
    }

    /**
     * CSV ファイルをダウンロード・解凍して統合し、有効な ParsedEntry リストをオンメモリで返します。
     */
    fun buildInMemory(posSet: MutableSet<String> = LinkedHashSet()): List<ParsedEntry> {
        Files.createDirectories(workDir)

        val downloadedZips = downloadArchives()
        val (unidicDefPath, unidicMatrixPath) = fetchUnidicDefAndMatrix(posSet)

        val validEntries = ArrayList<ParsedEntry>()
        val discardedCountsByReason = LinkedHashMap<String, Long>()

        val parentDebug = debugTsvPath.parent
        if (parentDebug != null) Files.createDirectories(parentDebug)

        Files.newBufferedWriter(debugTsvPath, StandardCharsets.UTF_8).use { debugWriter ->
            debugWriter.write("Reason\tReading\tSurface\tPOS\tCost")
            debugWriter.newLine()

            for (zipPath in downloadedZips) {
                println("Processing: ${zipPath.fileName} ...")
                processZipFile(zipPath, validEntries, debugWriter, discardedCountsByReason, posSet)
            }
        }

        println("\nDeduplicating entries (Reading, Surface, POS) & selecting minimum cost...")
        val uniqueMap = LinkedHashMap<Triple<String, String, String>, ParsedEntry>()
        for (entry in validEntries) {
            posSet.add(entry.posStr)
            val key = Triple(entry.reading, entry.surface, entry.posStr)
            val existing = uniqueMap[key]
            if (existing == null) {
                uniqueMap[key] = entry
            } else {
                val existingCost = existing.cost.toIntOrNull() ?: Int.MAX_VALUE
                val currentCost = entry.cost.toIntOrNull() ?: Int.MAX_VALUE
                if (currentCost < existingCost) {
                    uniqueMap[key] = entry
                }
            }
        }
        val deduplicatedEntries = ArrayList(uniqueMap.values)

        deduplicatedEntries.sortWith(
            compareBy<ParsedEntry> { it.cost.toIntOrNull() ?: 5000 }
                .thenBy { it.reading }
                .thenBy { it.surface }
                .thenBy { it.posStr }
        )

        val tagToIdMap = savePosDefinitions(posSet)
        val matrixAssetPath = Paths.get("app/src/main/assets/dictionary/pos_matrix.bin")
        buildAggregatedMatrixBin(unidicDefPath, unidicMatrixPath, tagToIdMap, matrixAssetPath)

        return deduplicatedEntries
    }

    /**
     * CSV ファイルをダウンロード・解凍して統合し、TSV ファイルを出力します。
     */
    fun build() {
        println("==================================================")
        println("      Sudachi Dictionary TSV Integration Builder (V1 Text Format)")
        println("==================================================")
        println("Version: $version")
        println("Working Directory: ${workDir.toAbsolutePath()}")
        println("Output TSV Path: ${outputTsvPath.toAbsolutePath()}")
        println("Debug Excluded TSV Path: ${debugTsvPath.toAbsolutePath()}")
        println("POS Definition (def) Path: ${posDefPath.toAbsolutePath()}")
        println("POS Definition (bin) Path: ${posBinPath.toAbsolutePath()}")

        Files.createDirectories(workDir)
        val parentOut = outputTsvPath.parent
        if (parentOut != null) {
            Files.createDirectories(parentOut)
        }
        val parentDebug = debugTsvPath.parent
        if (parentDebug != null) {
            Files.createDirectories(parentDebug)
        }

        val downloadedZips = downloadArchives()

        println("\nStarting CSV reading and filtering integration...")
        var totalLinesProcessed = 0L
        var validEntriesCount = 0L
        var totalDiscardedCount = 0L
        val posSet = LinkedHashSet<String>()
        val deduplicatedEntries = buildInMemory(posSet)

        println("Writing TSV file: ${outputTsvPath.toAbsolutePath()}...")
        Files.newBufferedWriter(outputTsvPath, StandardCharsets.UTF_8).use { validWriter ->
            for (validEntry in deduplicatedEntries) {
                validWriter.write(validEntry.toTsvString())
                validWriter.newLine()
            }
        }

        println("--------------------------------------------------")
        println("Processing completed!")
        println("  Valid entries count: ${deduplicatedEntries.size} entries")
        println("  Output TSV File: ${outputTsvPath.toAbsolutePath()}")
        println("  Debug Excluded File: ${debugTsvPath.toAbsolutePath()}")
        println("==================================================")
    }

    private fun fetchUnidicDefAndMatrix(posSet: MutableSet<String>): Pair<Path, Path> {
        val unidicZipPath = workDir.resolve("unidic-mecab-2.1.2_src.zip")
        val extractedDefPath = workDir.resolve("unidic_left-id.def")
        val extractedMatrixPath = workDir.resolve("unidic_matrix.def")

        if (!Files.exists(extractedDefPath) || !Files.exists(extractedMatrixPath)) {
            if (!Files.exists(unidicZipPath) || Files.size(unidicZipPath) == 0L) {
                println("UniDic 2.1.2 アーカイブをダウンロード中: $UNIDIC_212_URL -> ${unidicZipPath.fileName}")
                downloadFile(UNIDIC_212_URL, unidicZipPath)
            }
            println("UniDic 2.1.2 アーカイブから left-id.def と matrix.def を抽出中...")
            Files.newInputStream(unidicZipPath).use { fis ->
                BufferedInputStream(fis).use { bis ->
                    ZipInputStream(bis).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val entryName = entry.name.replace("\\", "/")
                            if (entryName.endsWith("left-id.def") || entryName == "left-id.def") {
                                Files.newOutputStream(extractedDefPath).use { os ->
                                    val buffer = ByteArray(16384)
                                    var read: Int
                                    while (zis.read(buffer).also { read = it } != -1) os.write(buffer, 0, read)
                                }
                            } else if (entryName.endsWith("matrix.def") || entryName == "matrix.def") {
                                Files.newOutputStream(extractedMatrixPath).use { os ->
                                    val buffer = ByteArray(16384)
                                    var read: Int
                                    while (zis.read(buffer).also { read = it } != -1) os.write(buffer, 0, read)
                                }
                            }
                            entry = zis.nextEntry
                        }
                    }
                }
            }
        }

        if (Files.exists(extractedDefPath) && Files.size(extractedDefPath) > 0L) {
            println("UniDic 2.1.2 の left-id.def を読み込み中: ${extractedDefPath.toAbsolutePath()}")
            var loadedCount = 0
            val charset = try {
                Files.readAllLines(extractedDefPath, StandardCharsets.UTF_8)
                StandardCharsets.UTF_8
            } catch (_: Exception) {
                java.nio.charset.Charset.forName("EUC-JP")
            }

            Files.newBufferedReader(extractedDefPath, charset).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line?.trim() ?: continue
                    if (l.isEmpty() || l.startsWith("#")) continue
                    val parts = l.split(Regex("[\\s\\t]+"), limit = 2)
                    if (parts.size == 2) {
                        val posTuple = parts[1].split(",")
                        val posStr = getInflectedPos(posTuple)
                        if (posStr.isNotBlank()) {
                            posSet.add(posStr)
                            loadedCount++
                        }
                    }
                }
            }
            println("  UniDic 2.1.2 left-id.def から $loadedCount 件の品詞タグを読み込みました。")
        }
        return Pair(extractedDefPath, extractedMatrixPath)
    }

    fun buildAggregatedMatrixBin(
        unidicDefPath: Path,
        unidicMatrixPath: Path,
        tagToIdMap: Map<String, Int>,
        outputPath: Path
    ) {
        val numAggPos = tagToIdMap.size
        println("\n品詞接続マトリクス matrix.bin (${numAggPos}x${numAggPos}) の自動生成を開始します...")
        if (!Files.exists(unidicDefPath) || !Files.exists(unidicMatrixPath)) {
            System.err.println("  警告: UniDic 定義または matrix.def が見つからないため matrix.bin 生成をスキップします。")
            return
        }

        val unidicToAggregatedIdMap = HashMap<Int, Int>()
        val charset = try {
            Files.readAllLines(unidicDefPath, StandardCharsets.UTF_8)
            StandardCharsets.UTF_8
        } catch (_: Exception) {
            java.nio.charset.Charset.forName("EUC-JP")
        }

        Files.newBufferedReader(unidicDefPath, charset).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (l.isEmpty() || l.startsWith("#")) continue
                val parts = l.split(Regex("[\\s\\t]+"), limit = 2)
                if (parts.size == 2) {
                    val unidicId = parts[0].toIntOrNull() ?: continue
                    val posTuple = parts[1].split(",")
                    val posStr = getInflectedPos(posTuple)
                    val aggId = tagToIdMap[posStr] ?: 102
                    unidicToAggregatedIdMap[unidicId] = aggId
                }
            }
        }

        val matrix = Array(numAggPos) { ShortArray(numAggPos) { 20000.toShort() } }

        for (i in 0 until numAggPos) {
            matrix[i][i] = 500.toShort()
            matrix[0][i] = 200.toShort()
            matrix[i][0] = 200.toShort()
        }

        val matrixCharset = try {
            Files.readAllLines(unidicMatrixPath, StandardCharsets.UTF_8)
            StandardCharsets.UTF_8
        } catch (_: Exception) {
            java.nio.charset.Charset.forName("EUC-JP")
        }

        var linesProcessed = 0L
        Files.newBufferedReader(unidicMatrixPath, matrixCharset).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                val l = line?.trim() ?: continue
                if (l.isEmpty() || l.startsWith("#")) continue
                val parts = l.split(Regex("[\\s\\t]+"))
                if (parts.size >= 3) {
                    val u1 = parts[0].toIntOrNull() ?: continue
                    val u2 = parts[1].toIntOrNull() ?: continue
                    val cost = parts[2].toIntOrNull() ?: continue

                    val a1 = unidicToAggregatedIdMap[u1] ?: continue
                    val a2 = unidicToAggregatedIdMap[u2] ?: continue

                    if (a1 in 0 until numAggPos && a2 in 0 until numAggPos) {
                        val currentCost = matrix[a1][a2].toInt()
                        if (cost < currentCost) {
                            matrix[a1][a2] = cost.coerceIn(-32768, 32767).toShort()
                        }
                    }
                    linesProcessed++
                }
            }
        }

        val parentOut = outputPath.parent
        if (parentOut != null) Files.createDirectories(parentOut)

        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { dos ->
            dos.writeShort(numAggPos)
            dos.writeShort(numAggPos)
            for (r in 0 until numAggPos) {
                for (c in 0 until numAggPos) {
                    dos.writeShort(matrix[r][c].toInt())
                }
            }
        }

        val bytes = baos.toByteArray()
        Files.write(outputPath, bytes)
        println("  集約接続マトリクス pos_matrix.bin (${numAggPos}x${numAggPos}) を保存完了: ${outputPath.toAbsolutePath()}")

        val workMatrix = workDir.resolve("pos_matrix.bin")
        Files.write(workMatrix, bytes)
        println("  作業用集約接続マトリクスを保存完了: ${workMatrix.toAbsolutePath()}")
    }

    private fun downloadArchives(): List<Path> {
        val paths = ArrayList<Path>()
        val downloadsDir = Paths.get("downloads", "sudachidict-raw-v1")
        for (archiveName in TARGET_ARCHIVES) {
            val fileInDownloads = downloadsDir.resolve("${version}_$archiveName")
            val fileInWork = workDir.resolve("${version}_$archiveName")

            val targetFile = when {
                Files.exists(fileInDownloads) && Files.size(fileInDownloads) > 0 -> fileInDownloads
                Files.exists(fileInWork) && Files.size(fileInWork) > 0 -> fileInWork
                else -> fileInDownloads
            }

            paths.add(targetFile)

            if (Files.exists(targetFile) && Files.size(targetFile) > 0) {
                println("キャッシュ済みアーカイブを発見: ${targetFile.toAbsolutePath()}")
                continue
            }

            val downloadUrl = "$BASE_URL/$version/$archiveName"
            println("ダウンロード中: $downloadUrl -> ${targetFile.toAbsolutePath()}")
            downloadFile(downloadUrl, targetFile)
        }
        return paths
    }

    private fun downloadFile(urlString: String, outputPath: Path) {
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
        println("  ダウンロード完了: ${outputPath.fileName}")
    }

    private data class ProcessResult(
        val linesProcessed: Long,
        val validCount: Long,
        val discardedCount: Long
    )

    private fun processZipFile(
        zipPath: Path,
        validEntries: MutableList<ParsedEntry>,
        debugWriter: BufferedWriter,
        discardedCountsByReason: MutableMap<String, Long>,
        posSet: MutableSet<String>
    ): ProcessResult {
        var lineCount = 0L
        var validCount = 0L
        var discardedCount = 0L

        Files.newInputStream(zipPath).use { fis ->
            BufferedInputStream(fis).use { bis ->
                ZipInputStream(bis).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (entry.name.endsWith(".csv")) {
                            val reader = BufferedReader(InputStreamReader(zis, StandardCharsets.UTF_8))
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                lineCount++
                                val l = line?.trim() ?: continue
                                if (l.isEmpty() || l.startsWith("#") || l.startsWith("IndexForm,")) continue

                                val parsed = parseCsvLine(l) ?: continue
                                if (parsed.posStr.isNotBlank()) {
                                    posSet.add(parsed.posStr)
                                }

                                val discardReason = getDiscardReason(parsed)

                                if (discardReason != null) {
                                    // 不要エントリをデバッグ用ファイルに出力
                                    debugWriter.write("$discardReason\t${parsed.toTsvString()}")
                                    debugWriter.newLine()
                                    discardedCount++
                                    discardedCountsByReason[discardReason] =
                                        (discardedCountsByReason[discardReason] ?: 0L) + 1L
                                } else {
                                    // 有効エントリをリストに追加 (ソート用)
                                    validEntries.add(parsed)
                                    validCount++
                                }
                            }
                        }
                        entry = zis.nextEntry
                    }
                }
            }
        }
        return ProcessResult(lineCount, validCount, discardedCount)
    }

    fun savePosDefinitions(posSet: Set<String>): Map<String, Int> {
        val aggregatedTagsSet = LinkedHashSet<String>()
        aggregatedTagsSet.add("BOS/EOS")
        aggregatedTagsSet.add("代名詞")
        aggregatedTagsSet.add("副詞")
        aggregatedTagsSet.add("形状詞")
        aggregatedTagsSet.add("感動詞")
        aggregatedTagsSet.add("接続詞")
        aggregatedTagsSet.add("接頭辞")
        aggregatedTagsSet.add("補助記号")
        aggregatedTagsSet.add("記号")
        aggregatedTagsSet.add("連体詞")
        aggregatedTagsSet.add("名詞-普通名詞")
        aggregatedTagsSet.add("名詞-固有名詞")
        aggregatedTagsSet.add("名詞-数詞")
        aggregatedTagsSet.add("名詞-助動詞語幹")
        aggregatedTagsSet.addAll(posSet.filter { it.isNotBlank() && it != "BOS/EOS" }.sorted())

        val aggregatedTagsList = aggregatedTagsSet.toList()
        val tagToIdMap = HashMap<String, Int>()
        println("\nStarting POS ID definition save (Dynamic aggregated tags: ${aggregatedTagsList.size})...")

        // 1. Save text def file
        val parentDef = posDefPath.parent
        if (parentDef != null) Files.createDirectories(parentDef)
        Files.newBufferedWriter(posDefPath, StandardCharsets.UTF_8).use { writer ->
            for ((index, posTag) in aggregatedTagsList.withIndex()) {
                tagToIdMap[posTag] = index
                writer.write("$index\t$posTag")
                writer.newLine()
            }
        }
        println("  Saved text POS definitions: ${posDefPath.toAbsolutePath()}")

        // 2. Save binary pos_id.bin file
        val size = aggregatedTagsList.size
        val baos = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(baos).use { dos ->
            dos.writeShort(size)
            for (posTag in aggregatedTagsList) {
                dos.writeUTF(posTag)
            }
        }
        val bytes = baos.toByteArray()
        val parentBin = posBinPath.parent
        if (parentBin != null) Files.createDirectories(parentBin)
        Files.write(posBinPath, bytes)
        println("  Saved asset binary POS definitions: ${posBinPath.toAbsolutePath()}")

        val workBin = workDir.resolve("pos_id.bin")
        Files.write(workBin, bytes)
        println("  Saved work binary POS definitions: ${workBin.toAbsolutePath()}")

        return tagToIdMap
    }

    /**
     * Sudachi V1 CSV 1 行をパースし、ParsedEntry を生成します。
     */
    private fun parseCsvLine(line: String): ParsedEntry? {
        val cols = splitCsv(line)
        if (cols.size < 12) return null

        val indexForm = sanitizeTsvField(cols[0])
        val leftId = if (cols.size > 1) cols[1].trim().toIntOrNull() ?: 0 else 0
        val rightId = if (cols.size > 2) cols[2].trim().toIntOrNull() ?: 0 else 0
        val cost = if (cols.size > 3) cols[3].trim() else "0"
        val headword = if (cols.size > 4) sanitizeTsvField(cols[4]) else ""

        val pos1 = if (cols.size > 5) sanitizeTsvField(cols[5]) else "*"
        val pos2 = if (cols.size > 6) sanitizeTsvField(cols[6]) else "*"
        val pos3 = if (cols.size > 7) sanitizeTsvField(cols[7]) else "*"
        val pos4 = if (cols.size > 8) sanitizeTsvField(cols[8]) else "*"
        val pos5 = if (cols.size > 9) sanitizeTsvField(cols[9]) else "*"
        val pos6 = if (cols.size > 10) sanitizeTsvField(cols[10]) else "*"

        val readingForm = if (cols.size > 11) sanitizeTsvField(cols[11]) else ""
        val normalizedForm = if (cols.size > 12) cols[12].trim().removeSurrounding("\"") else ""
        val dictionaryForm = if (cols.size > 13) cols[13].trim().removeSurrounding("\"") else ""
        val mode = if (cols.size > 14) sanitizeTsvField(cols[14]) else ""
        val splitA = if (cols.size > 15) sanitizeTsvField(cols[15]) else ""
        val splitB = if (cols.size > 16) sanitizeTsvField(cols[16]) else ""
        val wordStructure = if (cols.size > 17) sanitizeTsvField(cols[17]) else ""
        val synonymGroups = if (cols.size > 18) sanitizeTsvField(cols[18]) else ""
        val splitC = if (cols.size > 19) sanitizeTsvField(cols[19]) else ""
        val userData = if (cols.size > 20) sanitizeTsvField(cols[20]) else ""
        val posId = if (cols.size > 21) sanitizeTsvField(cols[21]) else ""
        val referenceId = if (cols.size > 22) sanitizeTsvField(cols[22]) else ""

        // 表示用見出し語の選択 (Col 4: Headword ➔ Col 12: NormalizedForm ➔ Col 13: DictionaryForm ➔ Col 0: IndexForm)
        var rawSurface = indexForm
        if (headword.isNotEmpty() && headword != "*") {
            rawSurface = headword
        }
        if (rawSurface.all { !it.isLetter() || it.isLowerCase() }) {
            val candidateNorm = normalizedForm.split(",")[0].trim()
            if (candidateNorm.isNotEmpty() && candidateNorm != "*" && candidateNorm.any { it.isUpperCase() }) {
                rawSurface = candidateNorm
            } else if (dictionaryForm.isNotEmpty() && dictionaryForm != "*" && dictionaryForm.any { it.isUpperCase() }) {
                rawSurface = dictionaryForm
            }
        }
        val surface = sanitizeTsvField(rawSurface)
        if (surface.isEmpty()) return null

        val explicitSurface = if (surface != indexForm && surface != headword) surface else ""

        return ParsedEntry(
            indexForm = indexForm,
            leftId = leftId,
            rightId = rightId,
            cost = cost,
            headword = headword,
            pos1 = pos1,
            pos2 = pos2,
            pos3 = pos3,
            pos4 = pos4,
            pos5 = pos5,
            pos6 = pos6,
            readingForm = readingForm,
            normalizedForm = normalizedForm,
            dictionaryForm = dictionaryForm,
            mode = mode,
            splitA = splitA,
            splitB = splitB,
            wordStructure = wordStructure,
            synonymGroups = synonymGroups,
            splitC = splitC,
            userData = userData,
            posId = posId,
            referenceId = referenceId,
            explicitSurface = explicitSurface
        )
    }

    /**
     * カンマ区切りの CSV 行をパースします（ダブルクォート考慮）。
     */
    private fun splitCsv(line: String): List<String> {
        val result = ArrayList<String>()
        val sb = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    sb.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (c == ',' && !inQuotes) {
                result.add(sb.toString())
                sb.setLength(0)
            } else {
                sb.append(c)
            }
            i++
        }
        result.add(sb.toString())
        return result
    }
}
