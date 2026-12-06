package io.github.kachaya.ime.dictionary

import io.github.kachaya.ime.AssetLoader
import io.github.kachaya.ime.engine.RomajiConverter
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipInputStream

/**
 * アセットから展開される読み取り専用の「システム辞書」を管理・検索するクラスです。
 * Pure Kotlin / JVM 互換 (Android 依存なし)
 */
class SystemDictionary(val context: Any? = null) {

    companion object {
        private const val SYSTEM_DICT = "system_dict"
    }

    private val mFilesDirPath: String = getContextFilesDir(context)?.absolutePath ?: File("output").absolutePath
    private var mAndroidDb: Any? = null
    private var mPosArray: Array<String>? = null
    private var mMatrixArray: ShortArray? = null
    private var mLeftSize: Int = 0
    private var mRightSize: Int = 0

    init {
        if (context != null) {
            try {
                copySystemDict(context, force = false)
                val path = "$mFilesDirPath/$SYSTEM_DICT.db"
                var db = openAndroidDb(path)

                if (isLegacyDb(db)) {
                    closeAndroidDb(db)
                    copySystemDict(context, force = true)
                    db = openAndroidDb(path)
                }
                mAndroidDb = db
            } catch (_: Throwable) {
                mAndroidDb = null
            }
        }
    }

    private fun getContextFilesDir(ctx: Any?): File? {
        if (ctx == null) return null
        return try {
            ctx.javaClass.getMethod("getFilesDir").invoke(ctx) as? File
        } catch (_: Throwable) {
            null
        }
    }

    private fun openAndroidDb(path: String): Any? {
        return try {
            val dbClass = Class.forName("android.database.sqlite.SQLiteDatabase")
            val openMethod = dbClass.methods.firstOrNull { it.name == "openDatabase" && it.parameterCount == 3 }
            openMethod?.invoke(null, path, null, 1)
        } catch (_: Throwable) {
            null
        }
    }

    private fun rawQueryAndroid(db: Any, sql: String, selectionArgs: Array<String>): Any? {
        return try {
            val rawQueryMethod = db.javaClass.methods.firstOrNull { it.name == "rawQuery" && it.parameterCount == 2 }
            rawQueryMethod?.invoke(db, sql, selectionArgs)
        } catch (_: Throwable) {
            null
        }
    }

    private fun closeAndroidDb(db: Any?) {
        if (db == null) return
        try {
            db.javaClass.getMethod("close").invoke(db)
        } catch (_: Throwable) {
        }
    }

    private fun isLegacyDb(db: Any?): Boolean {
        if (db == null) return false
        try {
            val cursor = rawQueryAndroid(db, "SELECT 1 FROM sqlite_master WHERE type='table' AND name='reading_pos'", emptyArray())
            if (cursor != null) {
                val moveToFirstMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToFirst" }
                val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }
                val hasTable = moveToFirstMethod?.invoke(cursor) as? Boolean ?: false
                closeMethod?.invoke(cursor)
                if (!hasTable) {
                    return true
                }
            }
        } catch (_: Throwable) {
            return true
        }
        return false
    }

    private fun copySystemDict(context: Any?, force: Boolean = false) {
        if (context == null) return
        val dbFileName = "$mFilesDirPath/$SYSTEM_DICT.db"
        val dbFile = File(dbFileName)

        val checksumFileName = "$mFilesDirPath/${SYSTEM_DICT}_checksum.txt"
        val checksumFile = File(checksumFileName)

        var assetChecksum = AssetLoader.loadAssetString(context, "dictionary/dict_checksum.txt")
        if (assetChecksum != null) {
            assetChecksum = assetChecksum.trim()
        }

        if (!force && dbFile.exists() && dbFile.length() > 0 && checksumFile.exists() && assetChecksum != null) {
            try {
                BufferedReader(InputStreamReader(FileInputStream(checksumFile), StandardCharsets.UTF_8)).use { reader ->
                    val localChecksum = reader.readLine()
                    if (localChecksum != null && localChecksum.trim() == assetChecksum) {
                        return
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (force) {
            try { dbFile.delete() } catch (_: Exception) {}
            try { checksumFile.delete() } catch (_: Exception) {}
        }

        var extracted = false
        try {
            val assetStream = openAssetStream(context, "dictionary/system_dict.db.zip")
            assetStream?.use { zipAssetStream ->
                ZipInputStream(zipAssetStream).use { zis ->
                    FileOutputStream(dbFile).use { os ->
                        val entry = zis.nextEntry
                        if (entry != null) {
                            val buf = ByteArray(16 * 1024)
                            var len: Int
                            while (zis.read(buf).also { len = it } > 0) {
                                os.write(buf, 0, len)
                            }
                            os.flush()
                            extracted = true
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        if (extracted && assetChecksum != null) {
            try {
                FileOutputStream(checksumFile).use { fos ->
                    fos.write(assetChecksum.toByteArray(StandardCharsets.UTF_8))
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun openAssetStream(ctx: Any?, path: String): InputStream? {
        if (ctx != null) {
            try {
                val assets = ctx.javaClass.getMethod("getAssets").invoke(ctx)
                if (assets != null) {
                    return assets.javaClass.getMethod("open", String::class.java).invoke(assets, path) as? InputStream
                }
            } catch (_: Throwable) {
            }
        }
        val f = File("app/src/main/assets/$path").takeIf { it.exists() }
            ?: File("src/main/assets/$path").takeIf { it.exists() }
            ?: File(path).takeIf { it.exists() }
        if (f != null) {
            return FileInputStream(f)
        }
        return null
    }

    fun getSystemDictCandidates(key: String?): List<String> {
        val list = getSystemDictEntries(key)
        if (list.isEmpty()) return emptyList()
        val surfaces = ArrayList<String>(list.size)
        for (e in list) {
            if (e.surface.isNotEmpty() && !surfaces.contains(e.surface)) {
                surfaces.add(e.surface)
            }
        }
        return surfaces
    }

    fun getSystemDictEntries(key: String?): List<SystemDictEntry> {
        if (key.isNullOrEmpty()) return emptyList()

        if (mAndroidDb != null) {
            try {
                val cursor = rawQueryAndroid(
                    mAndroidDb!!,
                    "SELECT sc.surface, rp.pos_id, rp.word_cost FROM reading_pos rp INNER JOIN surface_candidates sc ON rp.reading = sc.reading AND rp.pos_id = sc.pos_id WHERE rp.reading = ? ORDER BY sc.score DESC, sc.surface ASC",
                    arrayOf(key)
                )
                if (cursor != null) {
                    val moveToNextMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToNext" }
                    val getStringMethod = cursor.javaClass.methods.firstOrNull { it.name == "getString" }
                    val getIntMethod = cursor.javaClass.methods.firstOrNull { it.name == "getInt" }
                    val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                    val list = ArrayList<SystemDictEntry>()
                    while ((moveToNextMethod?.invoke(cursor) as? Boolean) == true) {
                        val surface = getStringMethod?.invoke(cursor, 0) as? String ?: ""
                        val posId = getIntMethod?.invoke(cursor, 1) as? Int ?: 0
                        val cost = getIntMethod?.invoke(cursor, 2) as? Int ?: 0
                        list.add(SystemDictEntry(surface, posId, cost))
                    }
                    closeMethod?.invoke(cursor)
                    if (list.isNotEmpty()) return list
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("output/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement(
                        "SELECT sc.surface, rp.pos_id, rp.word_cost FROM reading_pos rp INNER JOIN surface_candidates sc ON rp.reading = sc.reading AND rp.pos_id = sc.pos_id WHERE rp.reading = ? ORDER BY sc.score DESC, sc.surface ASC"
                    ).use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.executeQuery().use { rs ->
                            val list = ArrayList<SystemDictEntry>()
                            while (rs.next()) {
                                val surface = rs.getString(1) ?: ""
                                val posId = rs.getInt(2)
                                val cost = rs.getInt(3)
                                list.add(SystemDictEntry(surface, posId, cost))
                            }
                            if (list.isNotEmpty()) return list
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    data class ReadingPosGroup(
        val posId: Int,
        val minCost: Int
    )

    fun getReadingPosGroups(key: String?): List<ReadingPosGroup> {
        if (key.isNullOrEmpty()) return emptyList()

        if (mAndroidDb != null) {
            try {
                val cursor = rawQueryAndroid(
                    mAndroidDb!!,
                    "SELECT pos_id, word_cost FROM reading_pos WHERE reading = ?",
                    arrayOf(key)
                )
                if (cursor != null) {
                    val moveToNextMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToNext" }
                    val getIntMethod = cursor.javaClass.methods.firstOrNull { it.name == "getInt" }
                    val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                    val list = ArrayList<ReadingPosGroup>()
                    while ((moveToNextMethod?.invoke(cursor) as? Boolean) == true) {
                        val posId = getIntMethod?.invoke(cursor, 0) as? Int ?: 0
                        val minCost = getIntMethod?.invoke(cursor, 1) as? Int ?: 0
                        list.add(ReadingPosGroup(posId, minCost))
                    }
                    closeMethod?.invoke(cursor)
                    if (list.isNotEmpty()) return list
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("output/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement("SELECT pos_id, word_cost FROM reading_pos WHERE reading = ?").use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.executeQuery().use { rs ->
                            val list = ArrayList<ReadingPosGroup>()
                            while (rs.next()) {
                                list.add(ReadingPosGroup(rs.getInt(1), rs.getInt(2)))
                            }
                            if (list.isNotEmpty()) return list
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    fun getCandidateSurfaces(key: String?, posId: Int): List<String> {
        if (key.isNullOrEmpty()) return emptyList()

        if (mAndroidDb != null) {
            try {
                val cursor = rawQueryAndroid(
                    mAndroidDb!!,
                    "SELECT surface FROM surface_candidates WHERE reading = ? AND pos_id = ? ORDER BY score DESC, surface ASC",
                    arrayOf(key, posId.toString())
                )
                if (cursor != null) {
                    val moveToNextMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToNext" }
                    val getStringMethod = cursor.javaClass.methods.firstOrNull { it.name == "getString" }
                    val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                    val list = ArrayList<String>()
                    while ((moveToNextMethod?.invoke(cursor) as? Boolean) == true) {
                        val surface = getStringMethod?.invoke(cursor, 0) as? String ?: ""
                        if (surface.isNotEmpty() && !list.contains(surface)) {
                            list.add(surface)
                        }
                    }
                    closeMethod?.invoke(cursor)
                    if (list.isNotEmpty()) return list
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("output/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement(
                        "SELECT surface FROM surface_candidates WHERE reading = ? AND pos_id = ? ORDER BY score DESC, surface ASC"
                    ).use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.setInt(2, posId)
                        pstmt.executeQuery().use { rs ->
                            val list = ArrayList<String>()
                            while (rs.next()) {
                                val surface = rs.getString(1) ?: ""
                                if (surface.isNotEmpty() && !list.contains(surface)) {
                                    list.add(surface)
                                }
                            }
                            if (list.isNotEmpty()) return list
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    fun getSystemDictWordEntries(key: String?): List<WordEntry> {
        if (key.isNullOrEmpty()) return emptyList()
        val list = getSystemDictEntries(key)
        if (list.isEmpty()) {
            return emptyList()
        }
        val wordEntries = ArrayList<WordEntry>(list.size)
        for (e in list) {
            val we = WordEntry(key, e.surface, e.posId, e.cost)
            we.type = Candidate.Type.SYSTEM
            wordEntries.add(we)
        }
        return wordEntries
    }

    fun findSystemDictId(key: String?, surface: String?): Int {
        val entries = getSystemDictEntries(key)
        for (e in entries) {
            if (e.surface == surface) {
                return e.posId
            }
        }
        return 0
    }

    @Synchronized
    private fun loadMatrix(context: Any?) {
        if (mMatrixArray != null) return
        try {
            val inputStream = openAssetStream(context, "dictionary/pos_matrix.bin")
            inputStream?.use { `is` ->
                DataInputStream(`is`).use { dis ->
                    val leftSize = dis.readShort().toInt() and 0xFFFF
                    val rightSize = dis.readShort().toInt() and 0xFFFF
                    mLeftSize = leftSize
                    mRightSize = rightSize
                    val total = leftSize * rightSize
                    val array = ShortArray(total)
                    for (i in 0 until total) {
                        array[i] = dis.readShort()
                    }
                    mMatrixArray = array
                }
            }
        } catch (_: Throwable) {
            mMatrixArray = ShortArray(0)
        }
    }

    fun getConnectionCost(prevPosId: Int, posId: Int): Int {
        loadMatrix(context)
        val matrix = mMatrixArray
        val cols = mRightSize
        if (matrix != null && cols > 0 && prevPosId in 0 until mLeftSize && posId in 0 until mRightSize) {
            return matrix[prevPosId * cols + posId].toInt()
        }
        if (prevPosId == 0 || posId == 0) {
            return 100
        }
        return 200
    }

    fun findKeys(key: String?, limit: Int): List<String> {
        if (key.isNullOrEmpty()) return emptyList()

        val upperBound = key.substring(0, key.length - 1) + (key[key.length - 1].code + 1).toChar()

        if (mAndroidDb != null) {
            try {
                val cursor = rawQueryAndroid(
                    mAndroidDb!!,
                    "SELECT DISTINCT reading FROM reading_pos WHERE reading >= ? AND reading < ? ORDER BY reading ASC LIMIT ?",
                    arrayOf(key, upperBound, limit.toString())
                )
                if (cursor != null) {
                    val moveToNextMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToFirst" }
                    val getStringMethod = cursor.javaClass.methods.firstOrNull { it.name == "getString" }
                    val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                    val list = ArrayList<String>()
                    while ((moveToNextMethod?.invoke(cursor) as? Boolean) == true && list.size < limit) {
                        val str = getStringMethod?.invoke(cursor, 0) as? String ?: ""
                        if (str.isNotEmpty() && RomajiConverter.isAlphabet(str[str.length - 1].code) && !RomajiConverter.isAlphabet(str[0].code)) {
                            continue
                        }
                        list.add(str)
                    }
                    closeMethod?.invoke(cursor)
                    return list
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("output/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val list = ArrayList<String>()
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement("SELECT DISTINCT reading FROM reading_pos WHERE reading >= ? AND reading < ? ORDER BY reading ASC LIMIT ?").use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.setString(2, upperBound)
                        pstmt.setInt(3, limit)
                        pstmt.executeQuery().use { rs ->
                            while (rs.next() && list.size < limit) {
                                val str = rs.getString(1) ?: ""
                                if (str.isNotEmpty() && RomajiConverter.isAlphabet(str[str.length - 1].code) && !RomajiConverter.isAlphabet(str[0].code)) {
                                    continue
                                }
                                list.add(str)
                            }
                        }
                    }
                }
                return list
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    fun getMainDictCandidates(key: String?): Array<String>? {
        val cands = getSystemDictCandidates(key)
        if (cands.isEmpty()) {
            return null
        }
        return cands.toTypedArray()
    }

    @Synchronized
    fun close() {
        if (mAndroidDb != null) {
            closeAndroidDb(mAndroidDb)
            mAndroidDb = null
        }
    }

    @Synchronized
    private fun loadPosArray(context: Any?) {
        if (mPosArray != null) return
        try {
            val inputStream = openAssetStream(context, "dictionary/pos_id.bin")
            inputStream?.use { `is` ->
                DataInputStream(`is`).use { dis ->
                    val size = dis.readShort().toInt() and 0xFFFF
                    val array = Array(size) { "" }
                    for (i in 0 until size) {
                        array[i] = dis.readUTF()
                    }
                    mPosArray = array
                }
            }
        } catch (_: Throwable) {
            mPosArray = emptyArray()
        }
    }

    fun getPosString(posId: Int): String {
        loadPosArray(context)
        val array = mPosArray
        if (array != null && posId in array.indices) {
            val s = array[posId]
            return if (s.isNotEmpty()) s else posId.toString()
        }
        return posId.toString()
    }

    open class SystemDictEntry(
        val surface: String,
        val posId: Int,
        val cost: Int
    )
}
