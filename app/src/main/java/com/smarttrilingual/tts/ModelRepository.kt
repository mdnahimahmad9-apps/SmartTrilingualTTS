package com.smarttrilingual.tts

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * File operations for models: SAF import and starter-model download/unzip.
 */
object ModelRepository {

    private const val ESPEAK_DIR_NAME = "espeak-ng-data"

    /** Result of a custom-model import. */
    data class ImportResult(val success: Boolean, val message: String)

    /**
     * Copies the picked files into filesDir/models/<lang>/.
     * - any *.onnx file replaces the old onnx model
     * - tokens.txt (or *tokens*.txt) is stored as tokens.txt
     * - other .json / .txt files (for example lexicon.txt) are kept as-is
     */
    fun importFromUris(context: Context, lang: String, uris: List<Uri>): ImportResult {
        if (uris.isEmpty()) return ImportResult(false, "No files selected.")
        val dir = TtsEngineManager.langDir(context, lang).apply { mkdirs() }
        val resolver = context.contentResolver

        val picked = uris.mapNotNull { uri ->
            val name = displayName(context, uri)
            if (name.isNullOrBlank()) null else name to uri
        }
        if (picked.isEmpty()) return ImportResult(false, "Could not read the selected files.")

        val hasOnnx = picked.any { it.first.endsWith(".onnx", ignoreCase = true) }
        if (hasOnnx) {
            // Remove the old model so only one *.onnx stays in the folder.
            dir.listFiles { f -> f.isFile && f.name.endsWith(".onnx", ignoreCase = true) }
                ?.forEach { it.delete() }
        }

        var onnxCopied = false
        var tokensCopied = false
        var otherCopied = 0
        var failed = 0

        for ((originalName, uri) in picked) {
            val lower = originalName.lowercase()
            val targetName = when {
                lower.endsWith(".onnx") -> sanitizeFileName(originalName)
                lower.endsWith(".json") -> sanitizeFileName(originalName)
                lower == "tokens.txt" || (lower.endsWith(".txt") && lower.contains("token")) -> "tokens.txt"
                lower.endsWith(".txt") -> sanitizeFileName(originalName)
                else -> continue // ignore unrelated files
            }
            try {
                val target = File(dir, targetName)
                val tmp = File(dir, "$targetName.part")
                resolver.openInputStream(uri).use { input ->
                    if (input == null) throw IOException("Cannot open $originalName")
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (tmp.length() == 0L) {
                    tmp.delete()
                    throw IOException("$originalName is empty")
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) throw IOException("Cannot write $targetName")
                when (targetName) {
                    "tokens.txt" -> tokensCopied = true
                    else -> if (targetName.endsWith(".onnx", ignoreCase = true)) onnxCopied = true else otherCopied++
                }
            } catch (t: Throwable) {
                failed++
            }
        }

        val onnx = TtsEngineManager.findOnnx(dir)
        val tokens = TtsEngineManager.findTokens(dir)
        if (onnx == null) {
            return ImportResult(false, "No .onnx model was imported for ${TtsEngineManager.displayName(lang)}.")
        }
        if (tokens == null) {
            return ImportResult(
                false,
                "Imported ${onnx.name}, but tokens.txt is missing. Pick the model's tokens.txt too."
            )
        }
        val extra = buildString {
            if (onnxCopied) append("model ${onnx.name}")
            if (tokensCopied) append(if (isNotEmpty()) " + " else "").append("tokens.txt")
            if (otherCopied > 0) append(if (isNotEmpty()) " + " else "").append("$otherCopied extra file(s)")
            if (failed > 0) append(if (isNotEmpty()) ", " else "").append("$failed file(s) failed")
        }
        return ImportResult(
            true,
            "Imported ${TtsEngineManager.displayName(lang)}: $extra. Engines reloaded."
        )
    }

    /**
     * Copies a CATT diacritization model (encoder.onnx + decoder.onnx) into
     * filesDir/catt/. Files are matched by name first, then by size (the
     * encoder is much larger than the decoder).
     */
    fun importCattFromUris(context: Context, uris: List<Uri>): ImportResult {
        if (uris.isEmpty()) return ImportResult(false, "No files selected.")
        val dir = TtsEngineManager.cattDir(context).apply { mkdirs() }
        val resolver = context.contentResolver

        val picked = uris.mapNotNull { uri ->
            val name = displayName(context, uri)
            if (name.isNullOrBlank() || !name.endsWith(".onnx", ignoreCase = true)) null else name to uri
        }
        if (picked.isEmpty()) {
            return ImportResult(false, "Pick the CATT encoder.onnx and decoder.onnx files.")
        }

        // Decide the target name for each picked file.
        val assignments = ArrayList<Pair<Uri, String>>()
        for ((name, uri) in picked) {
            val lower = name.lowercase()
            val target = when {
                lower.contains("encoder") -> "encoder.onnx"
                lower.contains("decoder") -> "decoder.onnx"
                else -> ""
            }
            assignments.add(uri to target)
        }
        val unnamed = picked.filter { p ->
            val l = p.first.lowercase()
            !l.contains("encoder") && !l.contains("decoder")
        }
        if (unnamed.isNotEmpty()) {
            // Fall back to size: the larger ONNX file is the encoder.
            val sized = unnamed.map { (name, uri) ->
                val size = runCatching {
                    resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
                }.getOrDefault(0L)
                Triple(name, uri, size)
            }.sortedByDescending { it.third }
            if (sized.size >= 2) {
                assignments.removeAll { it.second.isEmpty() }
                assignments.add(sized[0].second to "encoder.onnx")
                assignments.add(sized[1].second to "decoder.onnx")
            } else if (sized.size == 1) {
                val existingEncoder = TtsEngineManager.findCattFile(dir, "encoder")
                val target = if (existingEncoder == null) "encoder.onnx" else "decoder.onnx"
                assignments.removeAll { it.second.isEmpty() }
                assignments.add(sized[0].second to target)
            }
        }

        var failed = 0
        for ((uri, targetName) in assignments) {
            if (targetName.isEmpty()) continue
            try {
                val target = File(dir, targetName)
                val tmp = File(dir, "$targetName.part")
                resolver.openInputStream(uri).use { input ->
                    if (input == null) throw IOException("Cannot open $uri")
                    FileOutputStream(tmp).use { output -> input.copyTo(output) }
                }
                if (tmp.length() == 0L) {
                    tmp.delete()
                    throw IOException("$targetName is empty")
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) throw IOException("Cannot write $targetName")
            } catch (t: Throwable) {
                failed++
            }
        }

        val encoder = TtsEngineManager.findCattFile(dir, "encoder")
        val decoder = TtsEngineManager.findCattFile(dir, "decoder")
        if (encoder == null || decoder == null) {
            val missing = buildList {
                if (encoder == null) add("encoder.onnx")
                if (decoder == null) add("decoder.onnx")
            }.joinToString(" and ")
            return ImportResult(false, "CATT import incomplete: $missing missing.")
        }
        val note = if (failed > 0) " ($failed file(s) failed)" else ""
        return ImportResult(
            true,
            "Imported CATT diacritization: encoder.onnx + decoder.onnx$note. Engines reloaded."
        )
    }

    /**
     * Downloads starter-models.zip from [url] and unpacks it:
     *   espeak-ng-data/ -> filesDir/espeak-ng-data/
     *   en/ bn/ ar/     -> filesDir/models/<lang>/
     *   catt/           -> filesDir/catt/
     */
    fun downloadStarterModels(
        context: Context,
        url: String,
        onProgress: (String) -> Unit,
    ): String {
        if (url.isBlank()) throw IOException("Starter model URL is empty.")
        val cacheZip = File(context.cacheDir, "starter-models.zip")
        if (cacheZip.exists()) cacheZip.delete()

        onProgress("Connecting to $url")
        var connection: HttpURLConnection? = null
        try {
            var current = URL(url)
            var redirects = 0
            var response = 0
            while (true) {
                connection = (current.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    setRequestProperty("User-Agent", "SmartTrilingualTTS")
                }
                response = connection.responseCode
                if (response in 300..399) {
                    val location = connection.getHeaderField("Location")
                    connection.disconnect()
                    if (location.isNullOrBlank() || redirects++ > 5) throw IOException("Too many redirects.")
                    current = URL(current, location)
                    continue
                }
                break
            }
            if (response !in 200..299) throw IOException("HTTP $response from $url")

            val total = connection.contentLengthLong
            var downloaded = 0L
            var lastReported = -1
            connection.inputStream.use { input ->
                FileOutputStream(cacheZip).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val percent = if (total > 0) ((downloaded * 100) / total).toInt() else -1
                        if (percent != lastReported) {
                            lastReported = percent
                            val mb = downloaded / (1024 * 1024)
                            val totalMb = if (total > 0) (total / (1024 * 1024)).toString() else "?"
                            onProgress(if (percent >= 0) "Downloading… $percent% ($mb / $totalMb MB)" else "Downloading… $mb MB")
                        }
                    }
                }
            }
        } finally {
            connection?.disconnect()
        }

        onProgress("Installing models…")
        val count = extractStarterZip(context, FileInputStream(cacheZip), onProgress)
        cacheZip.delete()
        if (count == 0) throw IOException("The archive did not contain any model files.")
        return "Installed $count files from starter models."
    }

    /**
     * One-tap import of a starter-models.zip picked through the Storage Access
     * Framework. It unpacks the same layout as [downloadStarterModels]:
     * espeak-ng-data/, en/, bn/, ar/ and catt/.
     */
    fun importStarterZipFromUri(
        context: Context,
        uri: Uri,
        onProgress: (String) -> Unit = {},
    ): ImportResult {
        return try {
            onProgress("Reading starter-models.zip…")
            var count = 0
            context.contentResolver.openInputStream(uri).use { input ->
                if (input == null) throw IOException("Cannot open the selected file.")
                count = extractStarterZip(context, input, onProgress)
            }
            if (count == 0) {
                ImportResult(
                    false,
                    "No starter models found in the selected file. Pick starter-models.zip (it must contain espeak-ng-data, en, bn, ar or catt)."
                )
            } else {
                ImportResult(true, "Imported $count files from starter-models.zip. Engines reloaded.")
            }
        } catch (t: Throwable) {
            ImportResult(false, "Starter zip import failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** Unpacks starter-models.zip from [input] into filesDir. Returns the file count. */
    private fun extractStarterZip(
        context: Context,
        input: InputStream,
        onProgress: (String) -> Unit,
    ): Int {
        var count = 0
        val modelsRoot = TtsEngineManager.modelsDir(context).apply { mkdirs() }
        val espeakRoot = File(context.filesDir, ESPEAK_DIR_NAME)
        val cattRoot = File(context.filesDir, TtsEngineManager.CATT_DIR_NAME)
        ZipInputStream(BufferedInputStream(input)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/').trimStart('/')
                val slash = name.indexOf('/')
                if (slash <= 0) continue
                val top = name.substring(0, slash)
                val relative = name.substring(slash + 1)
                if (relative.isEmpty()) continue
                val root = when (top) {
                    ESPEAK_DIR_NAME -> espeakRoot
                    "en", "bn", "ar" -> File(modelsRoot, top)
                    TtsEngineManager.CATT_DIR_NAME -> cattRoot
                    else -> null
                } ?: continue
                val target = File(root, relative)
                // Zip-slip guard: the target must stay inside the root folder.
                if (!target.canonicalPath.startsWith(root.canonicalPath + File.separator)) continue
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { output -> zip.copyTo(output) }
                count++
                onProgress("Installing models… $count files")
            }
        }
        return count
    }

    private fun displayName(context: Context, uri: Uri): String? {
        val resolver = context.contentResolver
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) return cursor.getString(index)
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun sanitizeFileName(name: String): String =
        name.replace('/', '_').replace('\\', '_').trim().ifEmpty { "file" }
}
