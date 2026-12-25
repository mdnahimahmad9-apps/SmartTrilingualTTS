package com.smarttrilingual.tts

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/**
 * Launcher screen and TTS engine settings screen.
 * - Shows model / espeak-ng-data / CATT diacritization status
 * - Imports custom .onnx + tokens.txt through the Storage Access Framework
 * - Imports starter-models.zip (all models + espeak-ng-data + CATT) in one step
 * - Downloads starter models from BuildConfig.STARTER_MODELS_URL
 * - Tests mixed-script speech through the Android TextToSpeech client
 * - Opens the system TTS settings
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var statusEn: TextView
    private lateinit var statusBn: TextView
    private lateinit var statusAr: TextView
    private lateinit var statusEspeak: TextView
    private lateinit var statusCatt: TextView
    private lateinit var messageView: TextView
    private lateinit var testInput: EditText
    private lateinit var importButton: Button
    private lateinit var downloadButton: Button
    private lateinit var speakButton: Button

    private var pendingImportLang: String? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var downloading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusEn = findViewById(R.id.tv_status_en)
        statusBn = findViewById(R.id.tv_status_bn)
        statusAr = findViewById(R.id.tv_status_ar)
        statusEspeak = findViewById(R.id.tv_status_espeak)
        statusCatt = findViewById(R.id.tv_status_catt)
        messageView = findViewById(R.id.tv_message)
        testInput = findViewById(R.id.et_test)
        importButton = findViewById(R.id.btn_import)
        downloadButton = findViewById(R.id.btn_download)
        speakButton = findViewById(R.id.btn_speak)

        importButton.setOnClickListener { chooseImportLanguage() }
        downloadButton.setOnClickListener { downloadStarterModels() }
        speakButton.setOnClickListener { speakTestText() }
        findViewById<Button>(R.id.btn_speak_mixed).setOnClickListener {
            testInput.setText(R.string.test_text_mixed)
            testInput.setSelection(testInput.text?.length ?: 0)
            speakTestText()
        }
        findViewById<Button>(R.id.btn_stop).setOnClickListener {
            tts?.stop()
            messageView.text = "Stopped."
        }
        findViewById<Button>(R.id.btn_tts_settings).setOnClickListener { openTtsSettings() }

        TtsEngineManager.init(applicationContext)
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        super.onDestroy()
        tts?.stop()
        tts?.shutdown()
        tts = null
        worker.shutdownNow()
    }

    // ---------------------------------------------------------------- status

    private fun refreshStatus() {
        worker.execute {
            val status = TtsEngineManager.status(applicationContext)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                val byLang = status.languages.associateBy { it.lang }
                statusEn.text = describe(byLang[TtsEngineManager.EN])
                statusBn.text = describe(byLang[TtsEngineManager.BN])
                statusAr.text = describe(byLang[TtsEngineManager.AR])
                statusEspeak.text = if (status.espeakPresent) {
                    "espeak-ng-data: INSTALLED\n  ${status.espeakPath}"
                } else {
                    "espeak-ng-data: MISSING\n  Import starter-models.zip (All-in-One) or install starter models."
                }
                statusCatt.text = if (status.cattPresent) {
                    val loadState = if (status.cattLoaded) "loaded in memory" else "not loaded yet"
                    "Arabic Tashkeel (CATT): INSTALLED\n  encoder.onnx + decoder.onnx ($loadState)\n  ${status.cattPath}"
                } else {
                    "Arabic Tashkeel (CATT): MISSING\n  Install starter models or import encoder.onnx + decoder.onnx."
                }
            }
        }
    }

    private fun describe(langStatus: TtsEngineManager.LangStatus?): String {
        if (langStatus == null) return "Model: MISSING"
        val head = "${langStatus.displayName}: "
        if (!langStatus.installed) {
            val hint = if (langStatus.onnxName != null) " (tokens.txt missing)" else ""
            return head + "MISSING" + hint
        }
        val loadState = if (langStatus.loaded) "loaded in memory" else "not loaded yet"
        return head + "INSTALLED\n  ${langStatus.onnxName} + tokens.txt ($loadState)"
    }

    // ---------------------------------------------------------------- import

    private fun chooseImportLanguage() {
        val langs = TtsEngineManager.LANGUAGES
        val targets = langs + TARGET_CATT + TARGET_STARTER
        val labels = langs.map { TtsEngineManager.displayName(it) } +
            "Arabic Tashkeel (CATT: encoder.onnx + decoder.onnx)" +
            "Import starter-models.zip (All-in-One)"
        AlertDialog.Builder(this)
            .setTitle("Import custom models for…")
            .setItems(labels.toTypedArray()) { _, which ->
                pendingImportLang = targets[which]
                launchModelPicker()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun launchModelPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        try {
            startActivityForResult(intent, REQUEST_IMPORT)
        } catch (t: Throwable) {
            messageView.text = "No file picker found on this device."
        }
    }

    @Deprecated("Uses the Activity result API available since API 1")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_IMPORT) return
        val lang = pendingImportLang ?: return
        if (resultCode != RESULT_OK || data == null) return

        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
        } else {
            data.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return

        val targetLabel = when (lang) {
            TARGET_CATT -> "Arabic Tashkeel (CATT)"
            TARGET_STARTER -> "starter-models.zip"
            else -> TtsEngineManager.displayName(lang)
        }
        setImportBusy(true)
        messageView.text = "Importing $targetLabel files…"
        worker.execute {
            val result = try {
                when (lang) {
                    TARGET_CATT -> ModelRepository.importCattFromUris(applicationContext, uris)
                    TARGET_STARTER -> ModelRepository.importStarterZipFromUri(
                        applicationContext,
                        uris[0],
                    ) { progress ->
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) messageView.text = progress
                        }
                    }
                    else -> ModelRepository.importFromUris(applicationContext, lang, uris)
                }
            } catch (t: Throwable) {
                ModelRepository.ImportResult(false, "Import failed: ${t.message ?: t.javaClass.simpleName}")
            }
            if (result.success) TtsEngineManager.reload()
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                setImportBusy(false)
                messageView.text = result.message
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                refreshStatus()
                if (result.success) {
                    // Warm up in the background so the next test has no cold start.
                    TtsEngineManager.warmUp(applicationContext)
                }
            }
        }
    }

    private fun setImportBusy(busy: Boolean) {
        importButton.isEnabled = !busy
        downloadButton.isEnabled = !busy && !downloading
    }

    // -------------------------------------------------------------- download

    private fun downloadStarterModels() {
        if (downloading) return
        downloading = true
        downloadButton.isEnabled = false
        importButton.isEnabled = false
        messageView.text = "Starting download…"
        val url = BuildConfig.STARTER_MODELS_URL

        worker.execute {
            val result = try {
                val summary = ModelRepository.downloadStarterModels(applicationContext, url) { progress ->
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) messageView.text = progress
                    }
                }
                TtsEngineManager.reload()
                TtsEngineManager.warmUp(applicationContext)
                "Success: $summary"
            } catch (t: Throwable) {
                "Download failed: ${t.message ?: t.javaClass.simpleName}\nURL: $url"
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                downloading = false
                downloadButton.isEnabled = true
                importButton.isEnabled = true
                messageView.text = result
                refreshStatus()
            }
        }
    }

    // ----------------------------------------------------------------- speak

    private fun speakTestText() {
        val text = testInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            Toast.makeText(this, "Type some text first.", Toast.LENGTH_SHORT).show()
            return
        }
        val existing = tts
        if (existing != null && ttsReady) {
            speakWith(existing, text)
            return
        }
        messageView.text = "Starting engine…"
        ttsReady = false
        speakButton.isEnabled = false

        tts = TextToSpeech(applicationContext, { status ->
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                speakButton.isEnabled = true
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    messageView.text = "Engine ready."
                    val current = tts
                    if (current != null) speakWith(current, text)
                } else {
                    ttsReady = false
                    messageView.text = "Could not start SmartTrilingualTTS. Open Android TTS Settings and select it as the preferred engine."
                }
            }
        }, packageName)
    }

    private fun speakWith(engine: TextToSpeech, text: String) {
        val result = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "smart-trilingual-test")
        messageView.text = if (result == TextToSpeech.SUCCESS) {
            "Speaking: $text"
        } else {
            "Speak request failed. Check the engine status above."
        }
    }

    // --------------------------------------------------------------- settings

    private fun openTtsSettings() {
        val candidates = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(android.provider.Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                return
            } catch (_: Throwable) {
                // Try the next candidate.
            }
        }
        messageView.text = "Could not open Android TTS Settings on this device. Open Settings > System > Languages & input > Text-to-speech output."
    }

    companion object {
        private const val REQUEST_IMPORT = 1001
        private const val TARGET_CATT = "catt"
        private const val TARGET_STARTER = "starter"
    }
}
