package io.github.kachaya.ime

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStreamReader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Objects
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * すべての辞書生成パイプライン (TSV構築 -> CC100コスト再計算 -> SQLite DBコンパイル & アセット配備) を
 * 1つのコマンド実行で完結させる統合 DictBuilder クラスです。
 */
class DictBuilder constructor(
    private val workPath: Path = Paths.get("work"),
    private val dataPath: Path = workPath.resolve("mecab-ipadic"),
    private val maxCorpusLines: Long = 0L
) {

    private val skippedWriters: MutableMap<String, BufferedWriter> = LinkedHashMap()
    private val skippedCounts: MutableMap<String, Long> = LinkedHashMap()

    @Throws(IOException::class)
    fun build() {
        println("==================================================")
        println("      JapaneseIME In-Memory Unified Pipeline")
        println("==================================================")

        Files.createDirectories(workPath)

        val posSet = LinkedHashSet<String>()
        val posDefPath = workPath.resolve("pos-id.def")

        // STEP 1: In-Memory Sudachi V1 TSV & POS Definitions
        println("\n[STEP 1/3] Processing Sudachi V1 CSV Archives in Memory...")
        val tsvBuilder = SudachiDictTsvBuilder(
            workDir = workPath.resolve("sudachidict-raw-v1"),
            posDefPath = posDefPath,
            posBinPath = Paths.get(ASSETS_DIR).resolve(POS_ID_BIN_OUTPUT_FILENAME)
        )
        var parsedEntries = tsvBuilder.buildInMemory(posSet)
        val posToIdMap = tsvBuilder.savePosDefinitions(posSet)

        // STEP 2: In-Memory CC100 Corpus Cost Recalculation (if corpus is present)
        val xzInDownloads = Paths.get("downloads", "ja.txt.xz")
        val xzInWork = workPath.resolve("ja.txt.xz")
        val txtInWork = workPath.resolve("cc100_ja.txt")

        if (Files.exists(xzInDownloads) || Files.exists(xzInWork) || Files.exists(txtInWork)) {
            println("\n[STEP 2/3] Recalculating Word Costs & Learning POS Transition Matrix with CC100 Corpus ($maxCorpusLines lines)...")
            val costCalculator = Cc100CostCalculator(maxCorpusLines = maxCorpusLines)
            parsedEntries = costCalculator.recalculateParsedEntriesInMemory(
                entries = parsedEntries,
                tagToIdMap = posToIdMap,
                matrixOutputPath = Paths.get(ASSETS_DIR).resolve(MATRIX_OUTPUT_FILENAME)
            )
        } else {
            println("\n[STEP 2/3] Corpus file not found, using default Sudachi costs.")
        }

        // STEP 3: In-Memory Entries -> SQLite System Dictionary Compilation & Asset Deployment
        println("\n[STEP 3/3] Compiling SQLite System Dictionary ($SYSTEM_DICT_NAME.db) & Deploying Assets...")
        val dbPath = workPath.resolve("$SYSTEM_DICT_NAME.db")
        buildSqliteFromParsedEntries(parsedEntries, posToIdMap, dbPath)

        val assetsPath = Paths.get(ASSETS_DIR)
        val zipOutputFile = assetsPath.resolve("$SYSTEM_DICT_NAME.db.zip")
        zipAndChecksumDatabase(dbPath, zipOutputFile, assetsPath.resolve("dict_checksum.txt"))

        val dumpTsvPath = workPath.resolve(DB_DUMP_FILENAME)
        dumpDbToTsv(dbPath, dumpTsvPath)

        processLeftIdDef()
        processEmojiData()

        println("\n==================================================")
        println("      Unified Dictionary Building Completed!")
        println("==================================================")
        println("  SQLite DB: ${dbPath.toAbsolutePath()}")
        println("  Asset Zip: ${zipOutputFile.toAbsolutePath()}")
        println("==================================================")
    }

    @Throws(IOException::class)
    private fun buildSqliteFromParsedEntries(
        parsedEntries: List<SudachiDictTsvBuilder.ParsedEntry>,
        posToIdMap: Map<String, Int>,
        dbPath: Path
    ) {
        println("Grouping ${parsedEntries.size} in-memory entries by reading and saving to SQLite database...")
        val groupedEntries = LinkedHashMap<String, MutableList<Entry>>()
        for (pe in parsedEntries) {
            val pid = posToIdMap[pe.posStr] ?: 49
            val cost = pe.cost.toIntOrNull() ?: 5000
            groupedEntries.computeIfAbsent(pe.reading) { ArrayList() }.add(Entry(pe.surface, pid, cost))
        }

        val parent = dbPath.parent
        if (parent != null) Files.createDirectories(parent)
        try {
            Files.deleteIfExists(dbPath)
        } catch (_: IOException) {}

        println("Creating SQLite database at: ${dbPath.toAbsolutePath()}")
        val url = "jdbc:sqlite:${dbPath.toAbsolutePath()}"

        try {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("PRAGMA journal_mode = OFF;")
                    stmt.execute("PRAGMA synchronous = OFF;")
                }
                conn.autoCommit = false

                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE TABLE IF NOT EXISTS dictionary (`key` TEXT PRIMARY KEY, `value` BLOB NOT NULL) WITHOUT ROWID;")
                }

                val insertSql = "INSERT INTO dictionary (`key`, `value`) VALUES (?, ?);"
                conn.prepareStatement(insertSql).use { pstmt ->
                    for ((reading, list) in groupedEntries) {
                        val bytes = serialize(list)
                        pstmt.setString(1, reading)
                        pstmt.setBytes(2, bytes)
                        pstmt.addBatch()
                    }
                    pstmt.executeBatch()
                }
                conn.commit()
            }
        } catch (e: SQLException) {
            throw IOException("Failed to create SQLite database at $dbPath", e)
        }
        println("SQLite database successfully saved to: ${dbPath.toAbsolutePath()}")
    }

    @Throws(IOException::class)
    private fun loadEntries(posStatsMap: MutableMap<Int, PosStats>): List<DictEntry> {
        val rawEntries = ArrayList<DictEntry>()
        val sudachiTsvPath = workPath.resolve("sudachi_dict_v1.tsv")
        val posDefPath = workPath.resolve("pos-id.def")

        if (Files.exists(sudachiTsvPath) && Files.exists(posDefPath)) {
            println("Loading entries from Sudachi TSV: ${sudachiTsvPath.toAbsolutePath()}")
            val posToIdMap = HashMap<String, Int>()
            Files.newBufferedReader(posDefPath, StandardCharsets.UTF_8).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line?.trim() ?: continue
                    val parts = l.split("\t")
                    if (parts.size >= 2) {
                        val pid = parts[0].toIntOrNull() ?: continue
                        posToIdMap[parts[1]] = pid
                    }
                }
            }

            Files.newBufferedReader(sudachiTsvPath, StandardCharsets.UTF_8).use { reader ->
                var line: String?
                var lineCount = 0L
                while (reader.readLine().also { line = it } != null) {
                    lineCount++
                    val l = line?.trim() ?: continue
                    if (l.isEmpty() || l.startsWith("#")) continue
                    val parts = l.split("\t")
                    if (parts.size >= 4) {
                        val reading = parts[0]
                        val surface = parts[1]
                        val posStr = parts[2]
                        val cost = parts[3].toIntOrNull() ?: 5000
                        val posId = posToIdMap[posStr] ?: 49

                        val entry = DictEntry(
                            surface = surface,
                            leftId = posId,
                            rightId = posId,
                            cost = cost,
                            pos = posStr,
                            pos1 = posStr,
                            pos2 = "*",
                            pos3 = "*",
                            ctype = "*",
                            cform = "*",
                            base = surface,
                            reading = reading,
                            rawReading = reading,
                            fileName = "sudachi_dict_v1.tsv",
                            originalLine = l,
                            lineNumber = lineCount
                        )
                        rawEntries.add(entry)
                        val stats = posStatsMap.computeIfAbsent(posId) { PosStats() }
                        stats.add(cost)
                    }
                }
            }
            println("Total loaded entries from Sudachi TSV: ${rawEntries.size}")
            return rawEntries
        }

        System.err.println("Error: sudachi_dict_v1.tsv or pos-id.def not found in ${workPath.toAbsolutePath()}")
        return emptyList()
    }



    @Throws(IOException::class)
    private fun buildSqliteDatabase(entries: List<DictEntry>, dbPath: Path) {
        println("Grouping entries by reading and saving to SQLite database...")
        val groupedEntries = LinkedHashMap<String, MutableList<DictEntry>>()
        for (entry in entries) {
            groupedEntries.computeIfAbsent(entry.reading) { ArrayList() }.add(entry)
        }

        val parent = dbPath.parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        try {
            Files.deleteIfExists(dbPath)
        } catch (_: IOException) {
        }

        println("Creating SQLite database at: ${dbPath.toAbsolutePath()}")
        val url = "jdbc:sqlite:${dbPath.toAbsolutePath()}"

        try {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute("PRAGMA journal_mode = OFF;")
                    stmt.execute("PRAGMA synchronous = OFF;")
                }

                conn.autoCommit = false

                conn.createStatement().use { stmt ->
                    stmt.execute("CREATE TABLE IF NOT EXISTS dictionary (`key` TEXT PRIMARY KEY, `value` BLOB NOT NULL) WITHOUT ROWID;")
                }

                val insertSql = "INSERT INTO dictionary (`key`, `value`) VALUES (?, ?);"
                conn.prepareStatement(insertSql).use { pstmt ->
                    for ((reading, list) in groupedEntries) {
                        val dictSerializationEntries = ArrayList<Entry>()
                        for (e in list) {
                            dictSerializationEntries.add(Entry(e.surface, e.leftId, e.cost))
                        }
                        val bytes = serialize(dictSerializationEntries)

                        pstmt.setString(1, reading)
                        pstmt.setBytes(2, bytes)
                        pstmt.addBatch()
                    }
                    pstmt.executeBatch()
                }

                conn.commit()
            }
        } catch (e: SQLException) {
            throw IOException("Failed to create SQLite database at $dbPath", e)
        }

        println("SQLite database successfully saved to: ${dbPath.toAbsolutePath()}")
    }

    @Throws(IOException::class)
    private fun zipAndChecksumDatabase(sourceDbFile: Path, zipOutputFile: Path, checksumFile: Path) {
        if (zipOutputFile.parent != null) {
            Files.createDirectories(zipOutputFile.parent)
        }
        println("Zipping database to: ${zipOutputFile.toAbsolutePath()}")
        ZipOutputStream(Files.newOutputStream(zipOutputFile)).use { zos ->
            Files.newInputStream(sourceDbFile).use { `is` ->
                val entry = ZipEntry(sourceDbFile.fileName.toString())
                zos.putNextEntry(entry)
                val buf = ByteArray(16 * 1024)
                var len: Int
                while (`is`.read(buf).also { len = it } > 0) {
                    zos.write(buf, 0, len)
                }
                zos.closeEntry()
            }
        }
        println("Database successfully zipped and saved to assets.")

        try {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(zipOutputFile).use { fis ->
                val buffer = ByteArray(8192)
                var read: Int
                while (fis.read(buffer).also { read = it } != -1) {
                    digest.update(buffer, 0, read)
                }
            }
            val hashBytes = digest.digest()
            val sb = StringBuilder()
            for (b in hashBytes) {
                sb.append(String.format("%02x", b))
            }
            val checksum = sb.toString()

            if (checksumFile.parent != null) {
                Files.createDirectories(checksumFile.parent)
            }
            Files.write(checksumFile, checksum.toByteArray(StandardCharsets.UTF_8))
            println("Dict checksum (SHA-256) written to: ${checksumFile.toAbsolutePath()}")
        } catch (e: NoSuchAlgorithmException) {
            System.err.println("Failed to compute SHA-256 checksum: ${e.message}")
        }
    }

    private fun processLeftIdDef() {
        val posDefPath = workPath.resolve("pos-id.def")
        val inputLeftIdDefPath = if (Files.exists(posDefPath)) posDefPath else dataPath.resolve("left-id.def")
        if (Files.exists(inputLeftIdDefPath)) {
            try {
                val outputIdDefBinPath = Paths.get(ASSETS_DIR).resolve(POS_ID_BIN_OUTPUT_FILENAME)
                convertLeftIdDefToBinary(inputLeftIdDefPath, outputIdDefBinPath)
            } catch (e: Exception) {
                System.err.println("Failed to process pos-id.def to binary: ${e.message}")
                e.printStackTrace()
            }
        } else {
            println("Source pos-id.def not found at: ${inputLeftIdDefPath.toAbsolutePath()}")
        }
    }

    private fun processMatrixDef() {
        val inputMatrixDefPath = dataPath.resolve("matrix.def")
        val outputMatrixPath = Paths.get(ASSETS_DIR).resolve(MATRIX_OUTPUT_FILENAME)
        if (Files.exists(inputMatrixDefPath)) {
            try {
                convertMatrixDefToBigEndianBin(inputMatrixDefPath, outputMatrixPath)
            } catch (e: Exception) {
                System.err.println("Failed to process matrix.def: ${e.message}")
                e.printStackTrace()
            }
        } else {
            println("Source matrix.def not found at: ${inputMatrixDefPath.toAbsolutePath()}")
        }
    }

    private fun processEmojiData() {
        var inputEmojiPath = workPath.resolve("downloads").resolve("emoji-test.txt")
        if (!Files.exists(inputEmojiPath)) {
            inputEmojiPath = workPath.resolve("emoji-test.txt")
        }
        val outputEmojiPath = Paths.get(ASSETS_DIR).resolve("emoji.txt")
        if (Files.exists(inputEmojiPath)
            || Files.exists(File("${ASSETS_DIR}emojis.json").toPath())
            || Files.exists(File("app/src/main/assets/emojis.json").toPath())
        ) {
            try {
                convertEmoji(inputEmojiPath, outputEmojiPath)
            } catch (e: Exception) {
                System.err.println("Failed to process emoji data: ${e.message}")
                e.printStackTrace()
            }
        } else {
            println("Source emoji-test.txt not found at: ${inputEmojiPath.toAbsolutePath()}")
        }
    }

    companion object {
        const val SYSTEM_DICT_NAME = "system_dict"

        private const val ASSETS_DIR = "app/src/main/assets/dictionary/"
        private const val MATRIX_OUTPUT_FILENAME = "pos_matrix.bin"
        private const val POS_ID_BIN_OUTPUT_FILENAME = "pos_id.bin"

        private const val TSV_OUTPUT_FILENAME = "dict_entries.tsv"
        private const val DB_DUMP_FILENAME = "system_dict_dump.tsv"

        @Throws(IOException::class)
        fun serialize(entries: List<Entry>): ByteArray {
            val baos = ByteArrayOutputStream()
            DataOutputStream(baos).use { dos ->
                dos.writeInt(entries.size)
                for (e in entries) {
                    dos.writeUTF(e.surface)
                    dos.writeShort(e.posId)
                    dos.writeShort(e.cost)
                }
            }
            return baos.toByteArray()
        }

        @Throws(IOException::class)
        fun deserialize(data: ByteArray?): List<Entry> {
            val entries = ArrayList<Entry>()
            if (data == null) return entries
            DataInputStream(ByteArrayInputStream(data)).use { dis ->
                val count = dis.readInt()
                for (i in 0..<count) {
                    val surface = dis.readUTF()
                    val posId = dis.readShort().toInt()
                    val cost = dis.readShort().toInt()
                    entries.add(Entry(surface, posId, cost))
                }
            }
            return entries
        }

        @JvmStatic
        fun main(args: Array<String>) {
            try {
                val maxLines = if (args.isNotEmpty()) args[0].toLongOrNull() ?: 0L else 0L
                val builder = DictBuilder(maxCorpusLines = maxLines)
                builder.build()
            } catch (e: Exception) {
                System.err.println("Error in DictBuilder: ${e.message}")
                e.printStackTrace()
            }
        }
    }



        @Throws(IOException::class)
        fun convertLeftIdDefToBinary(inputDefPath: Path, outputPath: Path) {
            println("Converting POS ID def to binary pos_id.bin: ${inputDefPath.toAbsolutePath()}")
            if (!Files.exists(inputDefPath)) {
                throw FileNotFoundException("pos-id.def not found at: ${inputDefPath.toAbsolutePath()}")
            }

            val charset = try {
                Files.readAllLines(inputDefPath, StandardCharsets.UTF_8)
                StandardCharsets.UTF_8
            } catch (_: Exception) {
                Charset.forName("EUC-JP")
            }

            val lines = Files.readAllLines(inputDefPath, charset)
            val idMap = HashMap<Int, String>()
            var maxId = -1

            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("品詞ID")) {
                    continue
                }
                val parts = trimmed.split(Regex("[\\s\\t]+"), limit = 2)
                if (parts.size >= 2) {
                    try {
                        val id = parts[0].trim().toInt()
                        val posStr = parts[1].trim()
                        idMap[id] = posStr
                        if (id > maxId) {
                            maxId = id
                        }
                    } catch (_: NumberFormatException) {
                    }
                }
            }

            val size = maxId + 1
            val posArray = Array(size) { i -> idMap.getOrDefault(i, "") }

            val baos = ByteArrayOutputStream()
            DataOutputStream(baos).use { dos ->
                dos.writeShort(size)
                for (i in 0 until size) {
                    dos.writeUTF(posArray[i])
                }
            }

            if (outputPath.parent != null) {
                Files.createDirectories(outputPath.parent)
            }
            try {
                Files.deleteIfExists(outputPath)
            } catch (_: IOException) {
            }
            Files.write(outputPath, baos.toByteArray())
            println("Successfully saved binary pos_id.bin (${size} tags) to: ${outputPath.toAbsolutePath()}")
        }

        @Throws(IOException::class)
        fun convertMatrixDefToBigEndianBin(inputDefPath: Path, outputPath: Path) {
            println("Converting matrix.def to Big Endian matrix.bin: ${inputDefPath.toAbsolutePath()}")
            if (!Files.exists(inputDefPath)) {
                throw FileNotFoundException("matrix.def not found at: ${inputDefPath.toAbsolutePath()}")
            }

            val rows: Int
            val cols: Int
            val matrix: Array<ShortArray>

            BufferedReader(InputStreamReader(Files.newInputStream(inputDefPath), StandardCharsets.UTF_8)).use { reader ->
                val line = reader.readLine() ?: throw IllegalArgumentException("matrix.def is empty")
                val dims = line.trim().split("\\s+".toRegex())
                if (dims.size < 2) {
                    throw IllegalArgumentException("Invalid matrix.def header: $line")
                }
                rows = dims[0].toInt()
                cols = dims[1].toInt()

                matrix = Array(rows) { ShortArray(cols) }

                var l: String?
                while (reader.readLine().also { l = it } != null) {
                    val trimmed = l?.trim() ?: continue
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                        continue
                    }
                    val parts = trimmed.split("\\s+".toRegex())
                    if (parts.size < 3) {
                        continue
                    }
                    val r = parts[0].toInt()
                    val c = parts[1].toInt()
                    val cost = parts[2].toShort()
                    if (r in 0..<rows && c in 0..<cols) {
                        matrix[r][c] = cost
                    }
                }
            }

            val requiredLength = 4 + rows * cols * 2
            val outBuffer = ByteBuffer.allocate(requiredLength)
            outBuffer.order(ByteOrder.BIG_ENDIAN)
            outBuffer.putShort(rows.toShort())
            outBuffer.putShort(cols.toShort())

            for (r in 0..<rows) {
                for (c in 0..<cols) {
                    outBuffer.putShort(matrix[r][c])
                }
            }

            if (outputPath.parent != null) {
                Files.createDirectories(outputPath.parent)
            }
            try {
                Files.deleteIfExists(outputPath)
            } catch (_: IOException) {
            }
            Files.write(outputPath, outBuffer.array())
            println("Successfully saved Big Endian matrix.bin to: ${outputPath.toAbsolutePath()}")
        }

        @Throws(IOException::class)
        fun convertEmoji(inputPath: Path, outputTxtPath: Path) {
            println("Converting emoji data to: ${outputTxtPath.toAbsolutePath()}")
            val groupMap = LinkedHashMap<String, MutableList<String>>()

            var jsonFile = File("${ASSETS_DIR}emojis.json")
            if (!jsonFile.exists()) {
                jsonFile = File("app/src/main/assets/emojis.json")
            }
            if (jsonFile.exists()) {
                val jsonContent = String(Files.readAllBytes(jsonFile.toPath()), StandardCharsets.UTF_8)
                BufferedReader(StringReader(jsonContent)).use { reader ->
                    var line: String?
                    var currentGroup = "Smileys & Emotion"
                    while (reader.readLine().also { line = it } != null) {
                        val l = line?.trim() ?: continue
                        if (l.endsWith("\": [")) {
                            val quote1 = l.indexOf('"')
                            val quote2 = l.indexOf('"', quote1 + 1)
                            if (quote1 != -1 && quote2 != -1) {
                                currentGroup = l.substring(quote1 + 1, quote2)
                            }
                        } else if (l.contains("\"emoji\":")) {
                            val idx = l.indexOf("\"emoji\"")
                            val quote3 = l.indexOf('"', l.indexOf(':', idx))
                            val quote4 = l.indexOf('"', quote3 + 1)
                            if (quote3 != -1 && quote4 != -1) {
                                val emoji = l.substring(quote3 + 1, quote4)
                                groupMap.computeIfAbsent(currentGroup) { ArrayList() }.add(emoji)
                            }
                        }
                    }
                }
            }

            if (groupMap.isEmpty()) {
                val lines = ArrayList<String>()
                if (Files.exists(inputPath)) {
                    BufferedReader(InputStreamReader(Files.newInputStream(inputPath), StandardCharsets.UTF_8)).use { reader ->
                        var fileLine: String?
                        while (reader.readLine().also { fileLine = it } != null) {
                            if (fileLine != null) lines.add(fileLine)
                        }
                    }
                }

                val componentCodePoints = HashSet<String>()
                var currentGroup = "Smileys & Emotion"
                for (txtLine in lines) {
                    val trimmed = txtLine.trim()
                    if (trimmed.isEmpty()) continue

                    if (trimmed.startsWith("# group:")) {
                        currentGroup = trimmed.substring(8).trim()
                        continue
                    }

                    if (trimmed.startsWith("#")) {
                        continue
                    }

                    val semicolonIdx = trimmed.indexOf(';')
                    if (semicolonIdx != -1) {
                        if (currentGroup.equalsIgnoreCase("Component") || currentGroup.lowercase().contains("component")) {
                            val codePointsPart = trimmed.substring(0, semicolonIdx).trim()
                            for (cp in codePointsPart.split("\\s+".toRegex())) {
                                if (cp.isNotEmpty()) {
                                    componentCodePoints.add(cp)
                                }
                            }
                        }
                    }
                }

                currentGroup = "Smileys & Emotion"
                for (txtLine in lines) {
                    val trimmed = txtLine.trim()
                    if (trimmed.isEmpty()) continue

                    if (trimmed.startsWith("# group:")) {
                        currentGroup = trimmed.substring(8).trim()
                        continue
                    }

                    if (trimmed.startsWith("#")) {
                        continue
                    }

                    val semicolonIdx = trimmed.indexOf(';')
                    if (semicolonIdx != -1 && trimmed.contains("fully-qualified")) {
                        if (currentGroup.equalsIgnoreCase("Component") || currentGroup.lowercase().contains("component")) {
                            continue
                        }

                        val codePointsPart = trimmed.substring(0, semicolonIdx).trim()
                        var containsComponentCode = false
                        for (cp in codePointsPart.split("\\s+".toRegex())) {
                            if (componentCodePoints.contains(cp)) {
                                containsComponentCode = true
                                break
                            }
                        }
                        if (containsComponentCode) {
                            continue
                        }

                        val hashIdx = trimmed.indexOf('#')
                        if (hashIdx != -1) {
                            val commentPart = trimmed.substring(hashIdx + 1).trim()
                            val parts = commentPart.split("\\s+".toRegex(), 3)
                            if (parts.isNotEmpty()) {
                                val emoji = parts[0]
                                groupMap.computeIfAbsent(currentGroup) { ArrayList() }.add(emoji)
                            }
                        }
                    }
                }
            }

            if (groupMap.isEmpty()) {
                val smileys = ArrayList<String>()
                smileys.add("😀")
                smileys.add("😂")
                smileys.add("😍")
                smileys.add("👍")
                smileys.add("❤️")
                groupMap["Smileys & Emotion"] = smileys
            }

            val sb = StringBuilder()
            for ((key, value) in groupMap) {
                sb.append("# ").append(key).append("\n")
                for (emoji in value) {
                    sb.append(emoji).append("\n")
                }
            }

            if (outputTxtPath.parent != null) {
                Files.createDirectories(outputTxtPath.parent)
            }
            try {
                Files.deleteIfExists(outputTxtPath)
            } catch (_: IOException) {
            }
            Files.write(outputTxtPath, sb.toString().toByteArray(StandardCharsets.UTF_8))
            println("Successfully generated emoji.txt at: ${outputTxtPath.toAbsolutePath()}")
        }

        @Throws(IOException::class)
        fun dumpDbToTsv(dbPath: Path, outputTsvPath: Path) {
            val dbFile = if (dbPath.fileName.toString().endsWith(".db")) dbPath else dbPath.resolveSibling("${dbPath.fileName}.db")
            if (!Files.exists(dbFile)) {
                System.err.println("DB file not found for dump: $dbFile")
                return
            }

            val idMap = HashMap<Int, String>()
            val posDefPath = dbPath.resolveSibling("pos-id.def")
            val mecabDefPath = dbPath.resolveSibling("mecab-ipadic").resolve("left-id.def")
            val defPath = if (Files.exists(posDefPath)) posDefPath else mecabDefPath

            if (Files.exists(defPath)) {
                try {
                    val charset = if (defPath == posDefPath) StandardCharsets.UTF_8 else Charset.forName("EUC-JP")
                    val lines = Files.readAllLines(defPath, charset)
                    for (line in lines) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                        val parts = trimmed.split("\t")
                        if (parts.size >= 2) {
                            val id = parts[0].toIntOrNull() ?: continue
                            val posTag = parts[1]
                            idMap[id] = posTag
                        } else {
                            val spaceIdx = trimmed.indexOf(' ')
                            if (spaceIdx != -1) {
                                try {
                                    val id = trimmed.substring(0, spaceIdx).trim().toInt()
                                    val posStr = trimmed.substring(spaceIdx + 1).trim()
                                    idMap[id] = posStr
                                } catch (_: NumberFormatException) {}
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            println("Dumping DB to TSV: ${outputTsvPath.toAbsolutePath()}")
            val url = "jdbc:sqlite:${dbFile.toAbsolutePath()}"

            try {
                DriverManager.getConnection(url).use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("SELECT `key`, `value` FROM dictionary ORDER BY `key` ASC").use { rs ->
                            Files.newBufferedWriter(outputTsvPath, StandardCharsets.UTF_8).use { writer ->
                                var totalEntries = 0L
                                while (rs.next()) {
                                    val reading = rs.getString(1)
                                    val valueBytes = rs.getBytes(2)

                                    try {
                                        val entries = deserialize(valueBytes)
                                        for (e in entries) {
                                            writer.write(reading)
                                            writer.write("\t")
                                            writer.write(e.surface)
                                            writer.write("\t")
                                            val posString = idMap[e.posId] ?: e.posId.toString()
                                            writer.write(posString)
                                            writer.write("\t")
                                            writer.write(e.cost.toString())
                                            writer.newLine()
                                            totalEntries++
                                        }
                                    } catch (_: IOException) {
                                        System.err.println("Error reading DB entries for reading: $reading")
                                    }
                                }
                                println("Dump completed. Total entries written: $totalEntries")
                            }
                        }
                    }
                }
            } catch (e: SQLException) {
                throw IOException("Failed to dump SQLite DB to TSV", e)
            }
        }

        fun toHiragana(s: String?): String? {
            if (s == null) return null
            val sb = StringBuilder()
            for (c in s.toCharArray()) {
                if (c in 'ァ'..'ヶ' || c == 'ヽ' || c == 'ヾ') {
                    sb.append((c.code - 'ァ'.code + 'ぁ'.code).toChar())
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun getScriptRank(s: String?): Int {
            if (s == null) return 0
            return if (isValidReading(s)) {
                2
            } else if (isKatakanaOnly(s)) {
                1
            } else {
                0
            }
        }

        fun isKatakanaOnly(s: String?): Boolean {
            return s != null && s.matches("^[\\p{IsKatakana}ー]+$".toRegex())
        }

        fun hasKatakana(s: String?): Boolean {
            return s != null && s.matches(".*[\\p{IsKatakana}ー].*".toRegex())
        }

        fun isValidBase(s: String?): Boolean {
            if (s == null) return false
            if (s.matches(".*[0-9A-Za-z:].*".toRegex())) return false
            return true
        }

        fun isValidReading(s: String?): Boolean {
            return s != null && s.matches("^[ぁ-ゖー]+$".toRegex())
        }

        fun isValidSurface(s: String?): Boolean {
            return s != null && s.matches("^[\\p{IsHan}\\p{IsKatakana}\\p{IsHiragana}ー〆々\\p{So}]+$".toRegex())
        }

        @Throws(IOException::class)
        fun serialize(entries: List<Entry>): ByteArray {
            val baos = ByteArrayOutputStream()
            DataOutputStream(baos).use { dos ->
                dos.writeInt(entries.size)
                for (e in entries) {
                    dos.writeUTF(e.surface)
                    dos.writeShort(e.posId)
                    dos.writeShort(e.cost)
                }
            }
            return baos.toByteArray()
        }

        @Throws(IOException::class)
        fun deserialize(data: ByteArray?): List<Entry> {
            val entries = ArrayList<Entry>()
            if (data == null) return entries
            DataInputStream(ByteArrayInputStream(data)).use { dis ->
                val count = dis.readInt()
                for (i in 0..<count) {
                    val surface = dis.readUTF()
                    val posId = dis.readShort().toInt()
                    val cost = dis.readShort().toInt()
                    entries.add(Entry(surface, posId, cost))
                }
            }
            return entries
        }

        private fun String.equalsIgnoreCase(other: String): Boolean = this.equals(other, ignoreCase = true)
    }

    class PosStats {
        var min: Int = Int.MAX_VALUE
        var max: Int = Int.MIN_VALUE
        var sum: Long = 0
        var count: Int = 0

        fun add(cost: Int) {
            if (cost < min) min = cost
            if (cost > max) max = cost
            sum += cost.toLong()
            count++
        }
    }

    class ReadingPosKey(
        val reading: String,
        val leftId: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ReadingPosKey) return false
            return leftId == other.leftId && reading == other.reading
        }

        override fun hashCode(): Int {
            return Objects.hash(reading, leftId)
        }
    }

    class DictEntry(
        val surface: String,
        val leftId: Int,
        val rightId: Int,
        val cost: Int,
        val pos: String,
        val pos1: String,
        val pos2: String,
        val pos3: String,
        val ctype: String,
        val cform: String,
        val base: String,
        val reading: String,
        val rawReading: String,
        val fileName: String,
        val originalLine: String,
        val lineNumber: Long
    ) {
        fun withCost(newCost: Int): DictEntry {
            return DictEntry(
                surface, leftId, rightId, newCost,
                pos, pos1, pos2, pos3,
                ctype, cform, base,
                reading, rawReading, fileName, originalLine, lineNumber
            )
        }

        fun toFeatureString(): String {
            return listOf(pos, pos1, pos2, pos3, ctype, cform, base, reading).joinToString(",")
        }
    }

    class Entry(
        val surface: String,
        val posId: Int,
        val cost: Int
    )
