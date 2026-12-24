package com.smarttrilingual.tts

import android.content.Context
import android.util.Log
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
 *     models/
 *       espeak-ng-data/      <- optional alternate location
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
    private const val MODELS_DIR_NAME = "models"

    private lateinit var appContext: Context

    @Volatile
    private var initialized = false

    private val engines = ConcurrentHashMap<String, OfflineTts>()
    private val loadLock = Any()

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
     * Loads every installed language in the background so all three models are
     * resident before the first synthesis request arrives.
     */
    fun warmUp(context: Context) {
        init(context)
        Thread({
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

    /** Drops all loaded engines. The next [getEngine] call reloads from disk. */
    fun reload() {
        synchronized(loadLock) {
            for (engine in engines.values) {
                runCatching { engine.release() }
            }
            engines.clear()
        }
    }

    fun isLoaded(lang: String): Boolean = engines.containsKey(lang)

    fun status(context: Context): EngineStatus {
        val espeakDir = espeakDataDir(context)
        val espeakPresent = espeakDir.isDirectory && (espeakDir.list()?.isNotEmpty() == true)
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
            languages = languages,
        )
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
        if (target.isDirectory && target.list()?.isNotEmpty() == true) return
        try {
            val children = context.assets.list(ESPEAK_DIR_NAME) ?: return
            if (children.isEmpty()) return
            copyAssetDir(context, ESPEAK_DIR_NAME, target)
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
