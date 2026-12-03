package io.github.kachaya.ime.dictionary

import io.github.kachaya.ime.engine.RomajiConverter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.Locale

/**
 * ユーザーの登録・単語学習内容を保持する「学習辞書」をバイナリ形式（surface, posId, cost）のBLOB配列として管理・検索するクラスです。
 * Pure Kotlin / JVM 互換 (Android 依存なし)
 */
class LearningDictionary(val context: Any? = null) {

    companion object {
        private const val LEARNING_DICT = "learning_dict"
        private const val CREATE_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS dictionary (`key` TEXT PRIMARY KEY, `value` BLOB NOT NULL) WITHOUT ROWID;"

        private fun serializeEntries(entries: List<LearningDictEntry>): ByteArray {
            try {
                ByteArrayOutputStream().use { baos ->
                    DataOutputStream(baos).use { dos ->
                        dos.writeInt(entries.size)
                        for (e in entries) {
                            dos.writeUTF(e.surface)
                            dos.writeShort(e.posId)
                            dos.writeShort(e.cost)
                        }
                        dos.flush()
                        return baos.toByteArray()
                    }
                }
            } catch (_: Exception) {
                return ByteArray(0)
            }
        }

        private fun deserializeEntries(data: ByteArray?): List<LearningDictEntry> {
            val entries = ArrayList<LearningDictEntry>()
            if (data == null || data.isEmpty()) return entries
            try {
                DataInputStream(ByteArrayInputStream(data)).use { dis ->
                    val count = dis.readInt()
                    for (i in 0 until count) {
                        val surface = dis.readUTF()
                        val posId = dis.readShort().toInt() and 0xFFFF
                        val cost = dis.readShort().toInt()
                        entries.add(LearningDictEntry(surface, posId, cost))
                    }
                }
            } catch (_: Exception) {
            }
            return entries
        }
    }

    private val mFilesDirPath: String = getFilesDir(context)?.absolutePath ?: File("work").absolutePath
    private var mAndroidDb: Any? = null

    init {
        if (context != null) {
            try {
                val path = "$mFilesDirPath/$LEARNING_DICT.db"
                mAndroidDb = openAndroidDb(path)
            } catch (_: Throwable) {
                mAndroidDb = null
            }
        }
    }

    private fun getFilesDir(ctx: Any?): File? {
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
            val openMethod = dbClass.getMethod(
                "openOrCreateDatabase",
                String::class.java,
                Class.forName("android.database.sqlite.SQLiteDatabase\$CursorFactory")
            )
            val db = openMethod.invoke(null, path, null)
            if (db != null) {
                db.javaClass.getMethod("execSQL", String::class.java).invoke(db, CREATE_TABLE_SQL)
            }
            db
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

    fun getLearningDictEntry(key: String?): Entry? {
        val list = getLearningDictEntries(key)
        if (list.isEmpty()) return null
        val entries = ArrayList<LearningDictEntry>(list.size)
        for (w in list) {
            entries.add(LearningDictEntry(w.surface, w.posId, w.cost))
        }
        return Entry(entries)
    }

    fun getLearningDictEntries(key: String?): List<WordEntry> {
        if (key.isNullOrEmpty()) return emptyList()

        if (mAndroidDb != null) {
            try {
                val rawQueryMethod = mAndroidDb!!.javaClass.getMethod("rawQuery", String::class.java, Array<String>::class.java)
                val cursor = rawQueryMethod.invoke(mAndroidDb, "SELECT `value` FROM dictionary WHERE `key` = ?", arrayOf(key))
                if (cursor != null) {
                    val moveToFirst = cursor.javaClass.getMethod("moveToFirst").invoke(cursor) as Boolean
                    if (moveToFirst) {
                        val blob = cursor.javaClass.getMethod("getBlob", Int::class.javaPrimitiveType).invoke(cursor, 0) as? ByteArray
                        cursor.javaClass.getMethod("close").invoke(cursor)
                        val list = deserializeEntries(blob)
                        val wordEntries = ArrayList<WordEntry>(list.size)
                        for (e in list) {
                            val we = WordEntry(key, e.surface, e.posId, e.cost)
                            we.type = Candidate.Type.LEARNING
                            wordEntries.add(we)
                        }
                        return wordEntries
                    } else {
                        cursor.javaClass.getMethod("close").invoke(cursor)
                    }
                }
            } catch (_: Throwable) {
            }
            return emptyList()
        }

        // Desktop PC JVM Fallback using SQLite JDBC
        val dbFile = File("$mFilesDirPath/$LEARNING_DICT.db").takeIf { it.exists() }
            ?: File("work/$LEARNING_DICT.db").takeIf { it.exists() }
        if (dbFile != null) {
            try {
                val url = "jdbc:sqlite:${dbFile.absolutePath}"
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.prepareStatement("SELECT `value` FROM dictionary WHERE `key` = ?").use { pstmt ->
                        pstmt.setString(1, key)
                        pstmt.executeQuery().use { rs ->
                            if (rs.next()) {
                                val blob = rs.getBytes(1)
                                val list = deserializeEntries(blob)
                                val wordEntries = ArrayList<WordEntry>(list.size)
                                for (e in list) {
                                    val we = WordEntry(key, e.surface, e.posId, e.cost)
                                    we.type = Candidate.Type.LEARNING
                                    wordEntries.add(we)
                                }
                                return wordEntries
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
        return emptyList()
    }

    fun addEntry(key: String, surface: String, posId: Int, cost: Int) {
        if (key.isBlank() || surface.isBlank()) return
        val currentEntries = getLearningDictEntries(key).map { LearningDictEntry(it.surface, it.posId, it.cost) }.toMutableList()
        currentEntries.removeAll { it.surface == surface && (it.posId == posId || posId == 0) }
        currentEntries.add(0, LearningDictEntry(surface, posId, cost))

        val blob = serializeEntries(currentEntries)
        saveEntriesBlob(key, blob)
    }

    fun removeEntry(key: String, surface: String) {
        if (key.isBlank() || surface.isBlank()) return
        val currentEntries = getLearningDictEntries(key).map { LearningDictEntry(it.surface, it.posId, it.cost) }.toMutableList()
        currentEntries.removeAll { it.surface == surface }
        if (currentEntries.isEmpty()) {
            deleteEntry(key)
        } else {
            val blob = serializeEntries(currentEntries)
            saveEntriesBlob(key, blob)
        }
    }

    fun deleteEntry(key: String) {
        if (key.isBlank()) return
        if (mAndroidDb != null) {
            try {
                mAndroidDb!!.javaClass.getMethod("execSQL", String::class.java, Array<Any>::class.java)
                    .invoke(mAndroidDb, "DELETE FROM dictionary WHERE `key` = ?", arrayOf(key))
            } catch (_: Throwable) {}
        }
    }

    private fun saveEntriesBlob(key: String, blob: ByteArray) {
        if (mAndroidDb != null) {
            try {
                mAndroidDb!!.javaClass.getMethod("execSQL", String::class.java, Array<Any>::class.java)
                    .invoke(mAndroidDb, "INSERT OR REPLACE INTO dictionary (`key`, `value`) VALUES (?, ?)", arrayOf(key, blob))
            } catch (_: Throwable) {}
        }
    }

    fun findKeys(key: String, limit: Int): List<String> {
        return emptyList()
    }

    fun getLearningDictionaryName(): String = LEARNING_DICT

    fun clearLearningDictionary() {
        if (mAndroidDb != null) {
            try {
                mAndroidDb!!.javaClass.getMethod("execSQL", String::class.java)
                    .invoke(mAndroidDb, "DELETE FROM dictionary;")
            } catch (_: Throwable) {}
        }
    }

    fun reloadLearningDictionary() {}

    fun importLearningDictionary(entries: List<String>) {}

    fun close() {
        if (mAndroidDb != null) {
            closeAndroidDb(mAndroidDb)
            mAndroidDb = null
        }
    }

    fun exportLearningDictionary(): List<String> = emptyList()

    fun getAllRecords(): List<Record> = emptyList()

    open class LearningDictEntry(
        val surface: String,
        val posId: Int,
        val cost: Int
    )

    open class Entry(var entries: MutableList<LearningDictEntry>?)

    data class Record(
        val key: String,
        val surface: String,
        val posId: Int = 0,
        val cost: Int = 0,
        val entries: List<LearningDictEntry> = emptyList()
    )
}
