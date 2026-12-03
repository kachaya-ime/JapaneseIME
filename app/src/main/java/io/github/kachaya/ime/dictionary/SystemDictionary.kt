package io.github.kachaya.ime.dictionary

import io.github.kachaya.ime.AssetLoader
import io.github.kachaya.ime.engine.RomajiConverter
import java.io.BufferedReader
import java.io.ByteArrayInputStream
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

        private fun deserializeSystemDictBlob(data: ByteArray?): List<SystemDictEntry> {
            val entries = ArrayList<SystemDictEntry>()
            if (data == null || data.isEmpty()) return entries
            try {
                DataInputStream(ByteArrayInputStream(data)).use { dis ->
                    val count = dis.readInt()
                    for (i in 0 until count) {
                        val surface = dis.readUTF()
                        val posId = dis.readShort().toInt() and 0xFFFF
                        val cost = dis.readShort().toInt()
                        entries.add(SystemDictEntry(surface, posId, cost))
                    }
                }
            } catch (_: Exception) {
            }
            return entries
        }
    }

    private val mFilesDirPath: String = getContextFilesDir(context)?.absolutePath ?: File("work").absolutePath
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
            val cursor = rawQueryAndroid(db, "SELECT `value` FROM dictionary WHERE `key` = ? LIMIT 1", arrayOf("の"))
            if (cursor != null) {
                val moveToFirstMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToFirst" }
                val getBlobMethod = cursor.javaClass.methods.firstOrNull { it.name == "getBlob" }
                val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                val moveToFirst = moveToFirstMethod?.invoke(cursor) as? Boolean ?: false
                if (moveToFirst) {
                    val getBlob = getBlobMethod?.invoke(cursor, 0) as? ByteArray
                    closeMethod?.invoke(cursor)
                    val entries = deserializeSystemDictBlob(getBlob)
                    for (e in entries) {
                        if (e.posId > 200) {
                            return true
                        }
                    }
                } else {
                    closeMethod?.invoke(cursor)
                }
            }
        } catch (_: Throwable) {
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
            if (e.surface.isNotEmpty()) {
                surfaces.add(e.surface)
            }
        }
        return surfaces
    }

    fun getSystemDictEntries(key: String?): List<SystemDictEntry> {
        if (key.isNullOrEmpty()) return emptyList()

        if (mAndroidDb != null) {
            try {
                val cursor = rawQueryAndroid(mAndroidDb!!, "SELECT `value` FROM dictionary WHERE `key` = ?", arrayOf(key))
                if (cursor != null) {
                    val moveToFirstMethod = cursor.javaClass.methods.firstOrNull { it.name == "moveToFirst" }
                    val getBlobMethod = cursor.javaClass.methods.firstOrNull { it.name == "getBlob" }
                    val closeMethod = cursor.javaClass.methods.firstOrNull { it.name == "close" }

                    val moveToFirst = moveToFirstMethod?.invoke(cursor) as? Boolean ?: false
                    if (moveToFirst) {
                        val getBlob = getBlobMethod?.invoke(cursor, 0) as? ByteArray
                        closeMethod?.invoke(cursor)
                        return deserializeSystemDictBlob(getBlob)
                    } else {
                        closeMethod?.invoke(cursor)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("work/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement("SELECT `value` FROM dictionary WHERE `key` = ?").use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.executeQuery().use { rs ->
                            if (rs.next()) {
                                val blob = rs.getBytes(1)
                                return deserializeSystemDictBlob(blob)
                            }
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
        val entries = getSystemDictEntries(key)
        if (entries.isEmpty()) return emptyList()

        val groupMap = HashMap<Int, Int>()
        for (e in entries) {
            val currentMin = groupMap[e.posId] ?: Int.MAX_VALUE
            if (e.cost < currentMin) {
                groupMap[e.posId] = e.cost
            }
        }
        val result = ArrayList<ReadingPosGroup>(groupMap.size)
        for ((posId, minCost) in groupMap) {
            result.add(ReadingPosGroup(posId, minCost))
        }
        return result
    }

    fun getCandidateSurfaces(key: String?, posId: Int): List<String> {
        val entries = getSystemDictEntries(key)
        if (entries.isEmpty()) return emptyList()

        val surfaces = ArrayList<String>()
        for (e in entries) {
            if (e.posId == posId && e.surface.isNotEmpty() && !surfaces.contains(e.surface)) {
                surfaces.add(e.surface)
            }
        }
        return surfaces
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

        if (mAndroidDb != null) {
            try {
                val list = ArrayList<String>()
                val upperBound = key.substring(0, key.length - 1) + (key[key.length - 1].code + 1).toChar()
                val rawQueryMethod = mAndroidDb!!.javaClass.getMethod("rawQuery", String::class.java, Array<String>::class.java)
                val cursor = rawQueryMethod.invoke(mAndroidDb, "SELECT `key` FROM dictionary WHERE `key` >= ? AND `key` < ? ORDER BY `key` ASC", arrayOf(key, upperBound))
                if (cursor != null) {
                    val moveToNextMethod = cursor.javaClass.getMethod("moveToNext")
                    val getStringMethod = cursor.javaClass.getMethod("getString", Int::class.javaPrimitiveType)
                    while ((moveToNextMethod.invoke(cursor) as Boolean) && list.size < limit) {
                        val str = getStringMethod.invoke(cursor, 0) as String
                        if (RomajiConverter.isAlphabet(str[str.length - 1].code) && !RomajiConverter.isAlphabet(str[0].code)) {
                            continue
                        }
                        list.add(str)
                    }
                    cursor.javaClass.getMethod("close").invoke(cursor)
                    return list
                }
            } catch (_: Throwable) {
            }
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("work/system_dict.db").takeIf { it.exists() }
            ?: File("$mFilesDirPath/system_dict.db").takeIf { it.exists() }
            ?: File("app/src/main/assets/dictionary/system_dict.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val list = ArrayList<String>()
                val upperBound = key.substring(0, key.length - 1) + (key[key.length - 1].code + 1).toChar()
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement("SELECT `key` FROM dictionary WHERE `key` >= ? AND `key` < ? ORDER BY `key` ASC").use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.setString(2, upperBound)
                        pstmt.executeQuery().use { rs ->
                            while (rs.next() && list.size < limit) {
                                val str = rs.getString(1)
                                if (RomajiConverter.isAlphabet(str[str.length - 1].code) && !RomajiConverter.isAlphabet(str[0].code)) {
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
