package com.example.shootingtimer

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.LayoutInflater
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private val toneGen by lazy { ToneGenerator(AudioManager.STREAM_ALARM, 100) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingCallback: (() -> Unit)? = null

    private lateinit var statusText: TextView
    private lateinit var countdownText: TextView
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var presetSpinner: Spinner

    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val prefs by lazy { getSharedPreferences("shooting_timer", Context.MODE_PRIVATE) }
    private val presets = mutableListOf<Preset>()
    private var currentPreset: Preset = Preset("Default", 60, 7, 10, "10 seconds series")

    data class Preset(
        val name: String,
        val prepTimeSec: Int,
        val attentionTimeSec: Int,
        val seriesTimeSec: Int,
        val seriesLabel: String
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        countdownText = findViewById(R.id.countdownText)
        startButton = findViewById(R.id.startButton)
        cancelButton = findViewById(R.id.cancelButton)
        presetSpinner = findViewById(R.id.presetSpinner)

        initTts()
        loadPresets()
        setupPresetSpinner()

        startButton.setOnClickListener { startSequence() }
        cancelButton.setOnClickListener { cancelSequence() }
        findViewById<Button>(R.id.savePresetButton).setOnClickListener { showSavePresetDialog() }
        cancelButton.isEnabled = false
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts.setLanguage(Locale.US)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.getDefault()
                }
                tts.setSpeechRate(1.0f)
                ttsReady = true
            }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    pendingCallback?.invoke()
                    pendingCallback = null
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post { pendingCallback?.invoke(); pendingCallback = null }
            }
            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post { pendingCallback?.invoke(); pendingCallback = null }
            }
        })
    }

    private suspend fun speakAndWait(text: String, timeoutMs: Long = 8000) {
        if (!ttsReady) { delay(500); return }
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                pendingCallback = { if (cont.isActive) cont.resume(Unit) }
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                cont.invokeOnCancellation { pendingCallback = null }
            }
        }
    }

    private fun startSequence() {
        if (job?.isActive == true) return
        startButton.isEnabled = false
        cancelButton.isEnabled = true
        job = scope.launch {
            try {
                runSequence(currentPreset)
                statusText.text = "Complete"
                countdownText.text = "Done"
            } catch (e: CancellationException) {
                statusText.text = "Cancelled"
                countdownText.text = "—"
                throw e
            } finally {
                startButton.isEnabled = true
                cancelButton.isEnabled = false
            }
        }
    }

    private fun cancelSequence() {
        job?.cancel()
        tts.stop()
        toneGen.stopTone()
        pendingCallback = null
        statusText.text = "Cancelled"
        countdownText.text = "—"
        startButton.isEnabled = true
        cancelButton.isEnabled = false
    }

    private suspend fun runSequence(p: Preset) {
        // Preparation
        statusText.text = "Preparation"
        speakAndWait(p.seriesLabel)
        speakAndWait("Load")
        countdown(p.prepTimeSec)

        // Attention — speak and countdown concurrently
        statusText.text = "Attention"
        if (ttsReady) tts.speak("Attention", TextToSpeech.QUEUE_FLUSH, null,
            UUID.randomUUID().toString())
        countdown(p.attentionTimeSec)

        // Series
        statusText.text = "Series"
        toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 500)
        countdown(p.seriesTimeSec)
        toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 500)
        delay(500)

        // Unload
        speakAndWait("Unload")
    }

    /** Accurate countdown: adjusts each tick against wall-clock to avoid drift. */
    private suspend fun countdown(seconds: Int) {
        val startTime = System.currentTimeMillis()
        for (i in seconds downTo 1) {
            countdownText.text = i.toString()
            val target = startTime + (seconds - i + 1) * 1000L
            val wait = target - System.currentTimeMillis()
            if (wait > 0) delay(wait)
        }
        countdownText.text = "0"
    }

    // ---------- Preset management ----------

    private fun loadPresets() {
        presets.clear()
        prefs.getString("presets", null)?.let { saved ->
            try {
                val arr = JSONArray(saved)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    presets.add(Preset(
                        o.getString("name"),
                        o.getInt("prepTimeSec"),
                        o.getInt("attentionTimeSec"),
                        o.getInt("seriesTimeSec"),
                        o.getString("seriesLabel")
                    ))
                }
            } catch (_: Exception) {}
        }
        if (presets.isEmpty()) {
            presets.add(Preset("Default", 60, 7, 10, "10 seconds series"))
        }
        currentPreset = presets[0]
    }

    private fun savePresets() {
        val arr = JSONArray()
        presets.forEach { p ->
            arr.put(JSONObject().apply {
                put("name", p.name)
                put("prepTimeSec", p.prepTimeSec)
                put("attentionTimeSec", p.attentionTimeSec)
                put("seriesTimeSec", p.seriesTimeSec)
                put("seriesLabel", p.seriesLabel)
            })
        }
        prefs.edit().putString("presets", arr.toString()).apply()
    }

    private fun setupPresetSpinner() {
        val adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_item, presets.map { it.name }
        )
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        presetSpinner.adapter = adapter
        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?,
                                        position: Int, id: Long) {
                if (position in presets.indices) currentPreset = presets[position]
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun showSavePresetDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_save_preset, null)
        val nameInput = view.findViewById<EditText>(R.id.nameInput)
        val prepInput = view.findViewById<EditText>(R.id.prepInput)
        val attentionInput = view.findViewById<EditText>(R.id.attentionInput)
        val seriesInput = view.findViewById<EditText>(R.id.seriesInput)
        val labelInput = view.findViewById<EditText>(R.id.labelInput)

        prepInput.setText(currentPreset.prepTimeSec.toString())
        attentionInput.setText(currentPreset.attentionTimeSec.toString())
        seriesInput.setText(currentPreset.seriesTimeSec.toString())
        labelInput.setText(currentPreset.seriesLabel)

        AlertDialog.Builder(this)
            .setTitle("Save Preset")
            .setView(view)
            .setPositiveButton("Save") { _, _ ->
                val name = nameInput.text.toString().ifBlank { "Custom ${presets.size + 1}" }
                val preset = Preset(
                    name,
                    prepInput.text.toString().toIntOrNull() ?: 60,
                    attentionInput.text.toString().toIntOrNull() ?: 7,
                    seriesInput.text.toString().toIntOrNull() ?: 10,
                    labelInput.text.toString().ifBlank { "10 seconds series" }
                )
                val idx = presets.indexOfFirst { it.name == name }
                if (idx >= 0) presets[idx] = preset else presets.add(preset)
                savePresets()
                setupPresetSpinner()
                val pos = presets.indexOfFirst { it.name == name }
                if (pos >= 0) presetSpinner.setSelection(pos)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onDestroy() {
        super.onDestroy()
        job?.cancel()
        scope.cancel()
        tts.shutdown()
        toneGen.release()
    }
}
