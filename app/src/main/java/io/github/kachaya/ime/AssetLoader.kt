package io.github.kachaya.ime

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * アセットフォルダからのデータ読み込みを担当するユーティリティクラスです。
 * Pure Kotlin / JVM 互換 (Android 依存なし)
 */
object AssetLoader {

    /**
     * 指定されたアセットファイルを UTF-8 文字列として読み込みます。
     *
     * @param context コンテキスト
     * @param fileName アセット内のファイル名（パス）
     * @return ファイルの内容。エラーが発生した場合は null。
     */
    @JvmStatic
    fun loadAssetString(context: Any?, fileName: String): String? {
        var inputStream: InputStream? = null
        if (context != null) {
            try {
                val assets = context.javaClass.getMethod("getAssets").invoke(context)
                if (assets != null) {
                    inputStream = assets.javaClass.getMethod("open", String::class.java).invoke(assets, fileName) as? InputStream
                }
            } catch (_: Throwable) {
            }
        }
        if (inputStream == null) {
            val classLoader = AssetLoader::class.java.classLoader
            if (classLoader != null) {
                inputStream = classLoader.getResourceAsStream("assets/$fileName")
                    ?: classLoader.getResourceAsStream(fileName)
            }
        }
        if (inputStream == null) {
            var file = File("src/main/assets/$fileName")
            if (!file.exists()) {
                file = File("app/src/main/assets/$fileName")
            }
            if (file.exists()) {
                try {
                    inputStream = FileInputStream(file)
                } catch (_: Exception) {
                }
            }
        }
        if (inputStream == null) {
            return null
        }
        val sb = StringBuilder()
        try {
            BufferedReader(InputStreamReader(inputStream, StandardCharsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    sb.append(line).append("\n")
                }
            }
        } catch (_: Exception) {
            return null
        }
        return sb.toString()
    }
}
