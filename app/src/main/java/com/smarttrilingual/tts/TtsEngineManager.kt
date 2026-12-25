package com.smarttrilingual.tts

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineDiacritization
import com.k2fsa.sherpa.onnx.OfflineDiacritizationConfig
import com.k2fsa.sherpa.onnx.OfflineDiacritizationModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Thread-safe singleton that keeps one [OfflineTts] instance per language
 * (en, bn, ar) in memory. Once loaded, an engine is never unloaded until
 * [reload] is called, so synthesis starts without a cold start.
 *
 * On-disk layout (under filesDir):
 *
 *   filesDir/
 *     espeak-ng-data/        <- shared espeak-ng phonemizer data (dataDir)
 *     catt/                  <- CATT Arabic diacritization (encoder.onnx + decoder.onnx)
 *     models/
 *       espeak-ng-data/      <- optional alternate location
 *       catt/                <- optional alternate location
 *       en/  *.onnx + tokens.txt
 *       bn/  *.onnx + tokens.txt
 *       ar/  *.onnx + tokens.txt
 */
object TtsEngineManager {

    private const val TAG = "TtsEngineManager"

    const val TARGET_SAMPLE_RATE = 22050

    const val EN = "en"
    const val BN = "bn"
    const val AR = "ar"
    val LANGUAGES = listOf(EN, BN, AR)

    private const val ESPEAK_DIR_NAME = "espeak-ng-data"
    private const val ESPEAK_MARKER_FILE = "phontab"
    private const val MODELS_DIR_NAME = "models"
    const val CATT_DIR_NAME = "catt"

    private lateinit var appContext: Context

    @Volatile
    private var initialized = false

    private val engines = ConcurrentHashMap<String, OfflineTts>()
    private val loadLock = Any()

    @Volatile
    private var diacritizer: OfflineDiacritization? = null
    private var diacritizerUnavailable = false
    private val diacritizeLock = Any()

    data class LangStatus(
        val lang: String,
        val displayName: String,
        val installed: Boolean,
        val onnxName: String?,
        val tokensPresent: Boolean,
        val loaded: Boolean,
    )

    data class EngineStatus(
        val espeakPresent: Boolean,
        val espeakPath: String?,
        val cattPresent: Boolean,
        val cattPath: String?,
        val cattLoaded: Boolean,
        val languages: List<LangStatus>,
    )

    fun displayName(lang: String): String = when (lang) {
        EN -> "English (en)"
        BN -> "Bengali (bn)"
        AR -> "Arabic (ar)"
        else -> lang
    }

    /** Copies bundled espeak-ng-data from assets on first use (if present). */
    fun init(context: Context) {
        if (initialized) return
        synchronized(loadLock) {
            if (initialized) return
            appContext = context.applicationContext
            copyEspeakDataFromAssets(appContext)
            initialized = true
        }
    }

    fun modelsDir(context: Context): File = File(context.filesDir, MODELS_DIR_NAME)

    fun langDir(context: Context, lang: String): File = File(modelsDir(context), lang)

    /** Primary location is filesDir/espeak-ng-data; models/espeak-ng-data is the fallback. */
    fun espeakDataDir(context: Context): File {
        val primary = File(context.filesDir, ESPEAK_DIR_NAME)
        if (primary.isDirectory) return primary
        val alternate = File(modelsDir(context), ESPEAK_DIR_NAME)
        if (alternate.isDirectory) return alternate
        return primary
    }

    /** Primary location is filesDir/catt; models/catt is the fallback. */
    fun cattDir(context: Context): File {
        val primary = File(context.filesDir, CATT_DIR_NAME)
        if (primary.isDirectory) return primary
        val alternate = File(modelsDir(context), CATT_DIR_NAME)
        if (alternate.isDirectory) return alternate
        return primary
    }

    /** Finds the CATT encoder/decoder ONNX file inside [dir]. */
    fun findCattFile(dir: File, kind: String): File? {
        if (!dir.isDirectory) return null
        val exact = File(dir, "$kind.onnx")
        if (exact.isFile) return exact
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".onnx", ignoreCase = true) }
            ?: return null
        return files.sortedBy { it.name }.firstOrNull { it.name.contains(kind, ignoreCase = true) }
    }

    /** Returns the first *.onnx file in [dir], or null. */
    fun findOnnx(dir: File): File? {
        if (!dir.isDirectory) return null
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".onnx", ignoreCase = true) }
            ?: return null
        return files.sortedBy { it.name }.firstOrNull()
    }

    fun findTokens(dir: File): File? = File(dir, "tokens.txt").takeIf { it.isFile }

    /** Loads and caches the engine for [lang]. Returns null when the model is missing or invalid. */
    fun getEngine(context: Context, lang: String): OfflineTts? {
        init(context)
        engines[lang]?.let { return it }
        synchronized(loadLock) {
            engines[lang]?.let { return it }
            val engine = loadEngine(context, lang) ?: return null
            engines[lang] = engine
            return engine
        }
    }

    /**
     * Loads every installed language and the CATT diacritizer in the background
     * so all models are resident before the first synthesis request arrives.
     */
    fun warmUp(context: Context) {
        init(context)
        Thread({
            try {
                getDiacritizer(context)
            } catch (t: Throwable) {
                Log.e(TAG, "Warm-up failed for CATT diacritizer", t)
            }
            for (lang in LANGUAGES) {
                if (engines.containsKey(lang)) continue
                try {
                    getEngine(context, lang)
                } catch (t: Throwable) {
                    Log.e(TAG, "Warm-up failed for $lang", t)
                }
            }
        }, "tts-warmup").start()
    }

    /** Drops all loaded engines and the diacritizer. The next call reloads from disk. */
    fun reload() {
        synchronized(loadLock) {
            for (engine in engines.values) {
                runCatching { engine.release() }
            }
            engines.clear()
            runCatching { diacritizer?.release() }
            diacritizer = null
            diacritizerUnavailable = false
        }
    }

    /**
     * Loads the CATT diacritizer once and caches it. Returns null when the
     * encoder/decoder files are missing or cannot be loaded, so callers fall
     * back to direct Arabic TTS.
     */
    fun getDiacritizer(context: Context): OfflineDiacritization? {
        init(context)
        diacritizer?.let { return it }
        synchronized(loadLock) {
            diacritizer?.let { return it }
            if (diacritizerUnavailable) return null
            val loaded = loadDiacritizer(context)
            if (loaded != null) {
                diacritizer = loaded
            } else {
                diacritizerUnavailable = true
            }
            return loaded
        }
    }

    /**
     * 2-mode Arabic Tashkeel:
     *  - text with harakat is returned exactly as given;
     *  - plain Arabic text gets offline CATT harakat inserted before TTS;
     *  - if the CATT model is missing, the plain text is returned unchanged.
     */
    fun diacritizeArabic(context: Context, text: String): String {
        if (text.isBlank()) return text
        if (ArabicDiacritizer.hasDiacritics(text)) {
            Log.d(TAG, "Arabic text already has tashkeel; leaving it untouched")
            return text
        }
        if (!ArabicDiacritizer.hasArabicLetters(text)) return text
        val engine = getDiacritizer(context) ?: run {
            Log.w(TAG, "CATT diacritizer not available; using plain Arabic text")
            return text
        }
        synchronized(diacritizeLock) {
            val chunks = ArabicDiacritizer.splitIntoChunks(text)
            if (chunks.isEmpty()) return text
            val out = StringBuilder()
            for (chunk in chunks) {
                val marked = try {
                    engine.addDiacritics(chunk)
                } catch (t: Throwable) {
                    Log.e(TAG, "CATT diacritization failed for a chunk", t)
                    chunk
                }
                if (marked.isBlank()) {
                    if (out.isNotEmpty()) out.append(' ')
                    out.append(chunk)
                } else {
                    if (out.isNotEmpty()) out.append(' ')
                    out.append(marked.trim())
                }
            }
            val result = out.toString().trim()
            return result.ifEmpty { text }
        }
    }

    fun isLoaded(lang: String): Boolean = engines.containsKey(lang)

    fun status(context: Context): EngineStatus {
        val espeakDir = espeakDataDir(context)
        val espeakPresent = espeakDir.isDirectory && (espeakDir.list()?.isNotEmpty() == true)
        val catt = cattDir(context)
        val cattEncoder = findCattFile(catt, "encoder")
        val cattDecoder = findCattFile(catt, "decoder")
        val cattPresent = cattEncoder != null && cattDecoder != null
        val languages = LANGUAGES.map { lang ->
            val dir = langDir(context, lang)
            val onnx = findOnnx(dir)
            val tokens = findTokens(dir)
            LangStatus(
                lang = lang,
                displayName = displayName(lang),
                installed = onnx != null && tokens != null,
                onnxName = onnx?.name,
                tokensPresent = tokens != null,
                loaded = engines.containsKey(lang),
            )
        }
        return EngineStatus(
            espeakPresent = espeakPresent,
            espeakPath = if (espeakPresent) espeakDir.absolutePath else null,
            cattPresent = cattPresent,
            cattPath = if (cattPresent) catt.absolutePath else null,
            cattLoaded = diacritizer != null,
            languages = languages,
        )
    }

    private fun loadDiacritizer(context: Context): OfflineDiacritization? {
        val dir = cattDir(context)
        val encoder = findCattFile(dir, "encoder")
        val decoder = findCattFile(dir, "decoder")
        if (encoder == null || decoder == null) {
            Log.w(TAG, "CATT diacritization model is not installed (${dir.absolutePath})")
            return null
        }
        val config = OfflineDiacritizationConfig(
            model = OfflineDiacritizationModelConfig(
                cattEncoder = encoder.absolutePath,
                cattDecoder = decoder.absolutePath,
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
                debug = false,
                provider = "cpu",
            )
        )
        return try {
            val started = System.currentTimeMillis()
            val engine = OfflineDiacritization(config = config)
            Log.i(
                TAG,
                "Loaded CATT diacritizer (${encoder.name} + ${decoder.name}) in ${System.currentTimeMillis() - started} ms"
            )
            engine
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load CATT diacritizer from ${dir.absolutePath}", t)
            null
        }
    }

    private fun loadEngine(context: Context, lang: String): OfflineTts? {
        val dir = langDir(context, lang)
        val onnx = findOnnx(dir)
        val tokens = findTokens(dir)
        if (onnx == null || tokens == null) {
            Log.w(TAG, "Model for $lang is not installed (${dir.absolutePath})")
            return null
        }

        val espeakDir = espeakDataDir(context)
        val hasEspeakData = espeakDir.isDirectory && (espeakDir.list()?.isNotEmpty() == true)
        val lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }

        // A Piper model without espeak-ng-data would make the native layer exit
        // the process, so refuse to load it instead.
        if (!hasEspeakData && lexicon == null) {
            Log.w(TAG, "espeak-ng-data is missing; cannot load $lang")
            return null
        }

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    lexicon = lexicon?.absolutePath ?: "",
                    tokens = tokens.absolutePath,
                    dataDir = if (hasEspeakData) espeakDir.absolutePath else "",
                ),
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            maxNumSentences = 1,
        )

        return try {
            val started = System.currentTimeMillis()
            val engine = OfflineTts(config = config)
            Log.i(TAG, "Loaded $lang model ${onnx.name} in ${System.currentTimeMillis() - started} ms (sr=${engine.sampleRate()})")
            engine
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to load $lang model ${onnx.absolutePath}", t)
            null
        }
    }

    private fun copyEspeakDataFromAssets(context: Context) {
        val target = File(context.filesDir, ESPEAK_DIR_NAME)
        // A complete copy always has phontab. Anything less is a partial copy.
        if (File(target, ESPEAK_MARKER_FILE).isFile) return
        try {
            val children = context.assets.list(ESPEAK_DIR_NAME) ?: return
            if (children.isEmpty()) return
            // Extract into a temporary folder first, then move it into place,
            // so a stopped copy never looks like a complete folder.
            val tmp = File(context.filesDir, "$ESPEAK_DIR_NAME.tmp")
            if (tmp.exists()) tmp.deleteRecursively()
            tmp.mkdirs()
            copyAssetDir(context, ESPEAK_DIR_NAME, tmp)
            if (!File(tmp, ESPEAK_MARKER_FILE).isFile) {
                tmp.deleteRecursively()
                Log.w(TAG, "Bundled espeak-ng-data in assets is incomplete")
                return
            }
            if (target.exists()) target.deleteRecursively()
            if (!tmp.renameTo(target)) {
                tmp.copyRecursively(target, overwrite = true)
                tmp.deleteRecursively()
            }
            Log.i(TAG, "Copied espeak-ng-data from assets to ${target.absolutePath}")
        } catch (t: Throwable) {
            Log.w(TAG, "No bundled espeak-ng-data in assets", t)
        }
    }

    private fun copyAssetDir(context: Context, assetPath: String, target: File) {
        val children = context.assets.list(assetPath) ?: return
        if (children.isEmpty()) {
            // Leaf asset file.
            target.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
            return
        }
        target.mkdirs()
        for (child in children) {
            copyAssetDir(context, "$assetPath/$child", File(target, child))
        }
    }
}
