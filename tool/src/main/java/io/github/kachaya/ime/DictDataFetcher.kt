package io.github.kachaya.ime

import java.io.BufferedInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipInputStream

/**
 * 辞書データおよび補助リソース（emoji-test.txt, left-id.def）のダウンロードと準備を担当するクラスです。
 */
class DictDataFetcher(
    private val workPath: Path,
    private val dataPath: Path
) {

    /**
     * emoji-test.txt および UniDic left-id.def を準備します。
     */
    @Throws(IOException::class)
    fun prepareData() {
        Files.createDirectories(workPath)
        Files.createDirectories(dataPath)
        val downloadDir = workPath.resolve("downloads")
        Files.createDirectories(downloadDir)

        val emojiTestPath = downloadDir.resolve("emoji-test.txt")
        if (!Files.exists(emojiTestPath)) {
            try {
                downloadFile("https://raw.githubusercontent.com/unicode-org/unicodetools/refs/heads/main/unicodetools/data/emoji/dev/emoji-test.txt", emojiTestPath)
            } catch (e: Exception) {
                println("Failed to download emoji-test.txt: ${e.message}")
            }
        }

        val leftIdPath = dataPath.resolve("left-id.def")
        if (!Files.exists(leftIdPath)) {
            val unidicZipPath = downloadDir.resolve("unidic-mecab-2.1.2_src.zip")
            if (!Files.exists(unidicZipPath)) {
                try {
                    downloadFile("https://clrd.ninjal.ac.jp/unidic_archive/cwj/2.1.2/unidic-mecab-2.1.2_src.zip", unidicZipPath)
                } catch (e: Exception) {
                    println("Failed to download unidic-mecab archive: ${e.message}")
                }
            }

            if (Files.exists(unidicZipPath)) {
                println("Extracting left-id.def from ${unidicZipPath.fileName}...")
                Files.newInputStream(unidicZipPath).use { fis ->
                    BufferedInputStream(fis).use { bis ->
                        ZipInputStream(bis).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                val entryName = entry.name.replace("\\", "/")
                                if (entryName.endsWith("left-id.def") || entryName == "left-id.def") {
                                    Files.newOutputStream(leftIdPath).use { os ->
                                        val buffer = ByteArray(16384)
                                        var read: Int
                                        while (zis.read(buffer).also { read = it } != -1) {
                                            os.write(buffer, 0, read)
                                        }
                                    }
                                    break
                                }
                                entry = zis.nextEntry
                            }
                        }
                    }
                }
                println("Extracted left-id.def successfully to: ${leftIdPath.toAbsolutePath()}")
            }
        }
    }

    companion object {
        /**
         * 指定されたURLからファイルをダウンロードします（HTTPリダイレクト対応）。
         */
        @Throws(IOException::class)
        fun downloadFile(urlString: String, outputPath: Path) {
            println("Downloading $urlString to ${outputPath.toAbsolutePath()}")
            val parent = outputPath.parent
            if (parent != null) {
                Files.createDirectories(parent)
            }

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
                throw IOException("Failed to download: HTTP status $status")
            }

            conn.inputStream.use { inputStream ->
                Files.newOutputStream(outputPath).use { out ->
                    val buffer = ByteArray(8192)
                    var read: Int
                    while (inputStream.read(buffer).also { read = it } != -1) {
                        out.write(buffer, 0, read)
                    }
                }
            }
            println("Downloaded successfully.")
        }
    }
}
