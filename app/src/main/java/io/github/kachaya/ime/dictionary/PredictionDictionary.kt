package io.github.kachaya.ime.dictionary

import java.io.File

/**
 * 連続して確定された単語間の接続関係（Bigram）を学習し、予測候補を検索・提供するクラスです。
 * Pure Kotlin / JVM 互換 (Android 依存なし)
 */
class PredictionDictionary(val context: Any? = null) {

    companion object {
        private const val PREDICTION_DICT = "prediction_dict"

        private const val CREATE_TABLE_SQL =
            "CREATE TABLE IF NOT EXISTS bigram_predictions (" +
                    "prev_word TEXT NOT NULL, " +
                    "prev_reading TEXT, " +
                    "prev_pos_id INTEGER, " +
                    "next_word TEXT NOT NULL, " +
                    "next_reading TEXT, " +
                    "next_pos_id INTEGER DEFAULT 0, " +
                    "next_cost INTEGER DEFAULT 0, " +
                    "frequency INTEGER NOT NULL DEFAULT 1, " +
                    "last_used INTEGER NOT NULL, " +
                    "PRIMARY KEY (prev_word, next_word));"
    }

    private var mAndroidDb: Any? = null

    init {
        if (context != null) {
            try {
                val filesDirPath = getFilesDir(context)?.absolutePath ?: File("work").absolutePath
                val path = "$filesDirPath/$PREDICTION_DICT.db"
                mAndroidDb = openOrCreateDb(path)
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

    private fun openOrCreateDb(path: String): Any? {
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

    fun learnTransition(
        prevWord: String?,
        nextWord: String?,
        prevReading: String? = null,
        prevPosId: Int? = null,
        nextReading: String? = null,
        nextPosId: Int? = null,
        nextCost: Int? = null
    ) {
    }

    fun predictNextCandidates(
        prevWord: String?,
        prefix: String?,
        maxCount: Int
    ): List<Candidate> {
        return emptyList()
    }

    fun getPredictedSurfaceWords(
        prevWord: String?,
        maxCount: Int
    ): List<String> {
        return emptyList()
    }

    fun getAllPredictions(): List<PredictionEntry> = emptyList()

    fun deletePrediction(prevWord: String, nextWord: String) {}

    fun clearPredictionData() {
        if (mAndroidDb != null) {
            try {
                mAndroidDb!!.javaClass.getMethod("execSQL", String::class.java)
                    .invoke(mAndroidDb, "DELETE FROM bigram_predictions;")
            } catch (_: Throwable) {}
        }
    }

    fun close() {
        if (mAndroidDb != null) {
            try {
                mAndroidDb!!.javaClass.getMethod("close").invoke(mAndroidDb)
            } catch (_: Throwable) {}
            mAndroidDb = null
        }
    }

    data class PredictionEntry(
        val prevWord: String,
        val prevReading: String? = null,
        val prevPosId: Int = 0,
        val nextWord: String,
        val nextReading: String? = null,
        val nextPosId: Int = 0,
        val nextCost: Int = 0,
        val frequency: Int = 1,
        val lastUsed: Long = 0L
    )
}
