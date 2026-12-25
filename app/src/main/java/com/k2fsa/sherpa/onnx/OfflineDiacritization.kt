package com.k2fsa.sherpa.onnx

import android.content.res.AssetManager

/**
 * Kotlin bridge for the CATT Arabic diacritization API.
 *
 * sherpa-onnx v1.13.8 ships the native `OfflineDiacritization` JNI methods in
 * `libsherpa-onnx-jni.so`, but the JitPack AAR's `classes.jar` does not include
 * the matching Java classes. The native code looks up these exact class,
 * field and method names in package `com.k2fsa.sherpa.onnx`, so this file
 * mirrors the v1.13.8 API:
 *
 *   OfflineDiacritizationModelConfig(cattEncoder, cattDecoder, numThreads, debug, provider)
 *   OfflineDiacritizationConfig(model)
 *   OfflineDiacritization(assetManager? = null, config).addDiacritics(text)
 */
data class OfflineDiacritizationModelConfig(
    var cattEncoder: String = "",
    var cattDecoder: String = "",
    var numThreads: Int = 1,
    var debug: Boolean = false,
    var provider: String = "cpu",
)

data class OfflineDiacritizationConfig(
    var model: OfflineDiacritizationModelConfig = OfflineDiacritizationModelConfig(),
)

class OfflineDiacritization(
    assetManager: AssetManager? = null,
    config: OfflineDiacritizationConfig,
) {
    private var ptr: Long = 0

    init {
        ptr = if (assetManager != null) {
            newFromAsset(assetManager, config)
        } else {
            newFromFile(config)
        }
        if (ptr == 0L) {
            throw IllegalArgumentException(
                "Invalid OfflineDiacritizationConfig: failed to create native OfflineDiacritization"
            )
        }
    }

    /** Returns [text] with Arabic diacritics (tashkeel) added. */
    fun addDiacritics(text: String): String = addDiacritics(ptr, text)

    fun release() {
        if (ptr != 0L) {
            delete(ptr)
            ptr = 0L
        }
    }

    private external fun delete(ptr: Long)

    private external fun addDiacritics(ptr: Long, text: String): String

    private external fun newFromAsset(
        assetManager: AssetManager,
        config: OfflineDiacritizationConfig,
    ): Long

    private external fun newFromFile(config: OfflineDiacritizationConfig): Long

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}
