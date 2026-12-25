package com.smarttrilingual.tts

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android system TTS engine. It exposes ONE unified voice that can read
 * mixed Bengali + English + Arabic text in a single sentence.
 */
class SmartTtsService : TextToSpeechService() {

    private val stopRequested = AtomicBoolean(false)

    /** The single voice this engine presents to the system. */
    private val unifiedVoice: Voice by lazy {
        Voice(
            VOICE_NAME,
            Locale("bn", "BD"),
            Voice.QUALITY_HIGH,
            Voice.LATENCY_LOW,
            false,
            emptySet()
        )
    }

    override fun onCreate() {
        super.onCreate()
        // Copy espeak-ng-data once, then pre-load all installed models in the background.
        TtsEngineManager.init(applicationContext)
        TtsEngineManager.warmUp(applicationContext)
    }

    override fun onDestroy() {
        super.onDestroy()
        TtsEngineManager.reload()
    }

    override fun onGetLanguage(): Array<String> = arrayOf("eng", "USA", "")

    override fun onGetVoices(): MutableList<Voice> = mutableListOf(unifiedVoice)

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        if (availability(lang) == TextToSpeech.LANG_AVAILABLE) unifiedVoice.name else null

    override fun onLoadVoice(voiceName: String?): Int =
        if (voiceName == VOICE_NAME) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onIsValidVoiceName(voiceName: String?): Int =
        if (voiceName == VOICE_NAME) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int =
        availability(lang)

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        availability(lang)

    /** Returns LANG_AVAILABLE for English, Bengali and Arabic, otherwise LANG_NOT_SUPPORTED. */
    private fun availability(lang: String?): Int = when (lang?.lowercase(Locale.ROOT)) {
        "eng", "en" -> TextToSpeech.LANG_AVAILABLE
        "ben", "bn" -> TextToSpeech.LANG_AVAILABLE
        "ara", "ar" -> TextToSpeech.LANG_AVAILABLE
        else -> TextToSpeech.LANG_NOT_SUPPORTED
    }

    override fun onStop() {
        stopRequested.set(true)
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return
        stopRequested.set(false)

        val normalized = TextRouter.normalize(request.text ?: "")
        val runs = TextRouter.split(normalized)
        if (runs.isEmpty()) {
            callback.error()
            return
        }

        val rawRate = request.speechRate
        val speed = if (rawRate <= 0) 1.0f else (rawRate / 100f).coerceIn(0.25f, 4.0f)

        val sampleRate = TtsEngineManager.TARGET_SAMPLE_RATE
        if (callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1) != TextToSpeech.SUCCESS) {
            return
        }

        var producedRuns = 0

        for (run in runs) {
            if (stopRequested.get()) return

            val engine = try {
                TtsEngineManager.getEngine(applicationContext, run.lang)
            } catch (t: Throwable) {
                Log.e(TAG, "Engine load failed for ${run.lang}", t)
                null
            }
            if (engine == null) {
                Log.w(TAG, "Skipping ${run.lang} run, model not ready: ${run.text}")
                continue
            }

            // Arabic 2-mode Tashkeel: keep text that already has harakat as-is;
            // add offline CATT harakat to plain Arabic before synthesis.
            val textToSpeak = if (run.lang == TtsEngineManager.AR) {
                TtsEngineManager.diacritizeArabic(applicationContext, run.text)
            } else {
                run.text
            }
            if (run.lang == TtsEngineManager.AR && textToSpeak != run.text) {
                Log.d(TAG, "Arabic diacritized: $textToSpeak")
            }

            val audio = try {
                engine.generate(text = textToSpeak, sid = 0, speed = speed)
            } catch (t: Throwable) {
                Log.e(TAG, "Synthesis failed for ${run.lang}", t)
                continue
            }
            if (stopRequested.get()) return

            var samples = AudioStitcher.prepare(audio.samples, audio.sampleRate, sampleRate)
            if (samples.isEmpty()) continue

            // Short pause between two language runs so words stay clear.
            if (producedRuns > 0) {
                samples = AudioStitcher.prependSilence(samples, sampleRate, AudioStitcher.INTER_RUN_GAP_MS)
            }

            val pcm = AudioStitcher.toPcm16(samples)
            var offset = 0
            while (offset < pcm.size) {
                if (stopRequested.get()) return
                val length = minOf(CHUNK_BYTES, pcm.size - offset)
                val result = callback.audioAvailable(pcm, offset, length)
                if (result != TextToSpeech.SUCCESS) return
                offset += length
            }
            producedRuns++
        }

        if (stopRequested.get()) return
        if (producedRuns == 0) {
            callback.error()
        } else {
            callback.done()
        }
    }

    companion object {
        private const val TAG = "SmartTtsService"
        private const val VOICE_NAME = "smart-trilingual-unified"
        private const val CHUNK_BYTES = 8192
    }
}
