package io.github.kachaya.ime

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.DriverManager
import java.sql.SQLException

/**
 * SQLite データベース辞書 (system_dict.db) を解析し、
 * 人間が読みやすい「読み\t表記\t品詞タグ\t単語生起コスト」形式の TSV ファイルとしてダンプ出力するツールクラスです。
 */
class DbTsvExporter(
    private val dbPath: Path = Paths.get("work", "system_dict.db"),
    private val posDefPath: Path = Paths.get("work", "pos-id.def"),
    private val outputTsvPath: Path = Paths.get("work", "system_dict_dump.tsv")
) {

    data class ExportEntry(
        val reading: String,
        val surface: String,
        val posTag: String,
        val cost: Int
    ) {
        fun toTsvString(): String = "$reading\t$surface\t$posTag\t$cost"
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            val dbFile = if (args.isNotEmpty()) Paths.get(args[0]) else Paths.get("work", "system_dict.db")
            val posDefFile = if (args.size > 1) Paths.get(args[1]) else Paths.get("work", "pos-id.def")
            val outputTsvFile = if (args.size > 2) Paths.get(args[2]) else Paths.get("work", "system_dict_dump.tsv")

            val exporter = DbTsvExporter(dbFile, posDefFile, outputTsvFile)
            exporter.export()
        }
    }

    fun export() {
        println("==================================================")
        println("      SQLite System Dictionary DB TSV Exporter")
        println("==================================================")
        println("Target DB Path: ${dbPath.toAbsolutePath()}")
        println("POS Def Path: ${posDefPath.toAbsolutePath()}")
        println("Output TSV Path: ${outputTsvPath.toAbsolutePath()}")

        if (!Files.exists(dbPath)) {
            System.err.println("Error: Target SQLite database file not found at: ${dbPath.toAbsolutePath()}")
            return
        }

        // 1. Load POS ID Mapping
        val idToPosMap = HashMap<Int, String>()
        if (Files.exists(posDefPath)) {
            println("\n1. Loading POS ID definitions...")
            Files.newBufferedReader(posDefPath, StandardCharsets.UTF_8).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line?.trim() ?: continue
                    if (l.isEmpty() || l.startsWith("#") || l.startsWith("品詞ID")) continue
                    val parts = l.split(Regex("[\\s\\t]+"), limit = 2)
                    if (parts.size >= 2) {
                        val id = parts[0].toIntOrNull() ?: continue
                        val tag = parts[1]
                        idToPosMap[id] = tag
                    }
                }
            }
            println("   Loaded ${idToPosMap.size} POS ID definitions.")
        } else {
            println("\n1. POS ID definition file not found. POS IDs will be formatted as numbers.")
        }

        // 2. Query SQLite DB and Extract Entries
        println("\n2. Querying SQLite database and deserializing binary entries...")
        val entries = ArrayList<ExportEntry>()
        val url = "jdbc:sqlite:${dbPath.toAbsolutePath()}"
        var totalReadings = 0L

        try {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT `key`, `value` FROM dictionary ORDER BY `key` ASC").use { rs ->
                        while (rs.next()) {
                            totalReadings++
                            val reading = rs.getString(1)
                            val blobBytes = rs.getBytes(2)

                            try {
                                val deserialized = deserializeBlob(blobBytes)
                                for (e in deserialized) {
                                    val posTag = idToPosMap[e.posId] ?: e.posId.toString()
                                    entries.add(ExportEntry(reading, e.surface, posTag, e.cost))
                                }
                            } catch (ex: Exception) {
                                System.err.println("   Warning: Failed to deserialize entries for reading '$reading': ${ex.message}")
                            }
                        }
                    }
                }
            }
        } catch (e: SQLException) {
            System.err.println("Error reading SQLite database: ${e.message}")
            return
        }

        println("   Extracted ${entries.size} surface entries across $totalReadings unique readings.")

        // 3. Sort Entries (Cost -> Reading -> Surface -> POS)
        println("\n3. Sorting entries by lowest cost (Cost -> Reading -> Surface -> POS)...")
        entries.sortWith(
            compareBy<ExportEntry> { it.cost }
                .thenBy { it.reading }
                .thenBy { it.surface }
                .thenBy { it.posTag }
        )

        // 4. Write TSV File
        println("\n4. Exporting TSV file...")
        val parentOut = outputTsvPath.parent
        if (parentOut != null) Files.createDirectories(parentOut)

        Files.newBufferedWriter(outputTsvPath, StandardCharsets.UTF_8).use { writer ->
            writer.write("Reading\tSurface\tPOS\tCost")
            writer.newLine()
            for (entry in entries) {
                writer.write(entry.toTsvString())
                writer.newLine()
            }
        }

        val fileSizeMb = Files.size(outputTsvPath) / (1024.0 * 1024.0)
        println("--------------------------------------------------")
        println("Export completed successfully!")
        println("  Total Readings: $totalReadings")
        println("  Total Surface Entries: ${entries.size}")
        println("  Output TSV File: ${outputTsvPath.toAbsolutePath()} (%.2f MB)".format(fileSizeMb))
        println("==================================================")
    }

    private data class SerializedEntry(
        val surface: String,
        val posId: Int,
        val cost: Int
    )

    @Throws(IOException::class)
    private fun deserializeBlob(data: ByteArray?): List<SerializedEntry> {
        val list = ArrayList<SerializedEntry>()
        if (data == null || data.isEmpty()) return list

        DataInputStream(ByteArrayInputStream(data)).use { dis ->
            val count = dis.readInt()
            for (i in 0 until count) {
                val surface = dis.readUTF()
                val posId = dis.readShort().toInt() and 0xFFFF
                val cost = dis.readShort().toInt()
                list.add(SerializedEntry(surface, posId, cost))
            }
        }
        return list
    }
}
