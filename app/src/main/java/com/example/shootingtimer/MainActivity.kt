package com.example.shootingtimer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.*
import androidx.annotation.RawRes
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

    // ---- TTS fallback (only for exotic custom labels) ----

    private suspend fun speakAndWait(text: String, timeoutMs: Long = 8000) {
        if (!ttsReady) { delay(300); return }
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                pendingCallback = { if (cont.isActive) cont.resume(Unit) }
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, UUID.randomUUID().toString())
                cont.invokeOnCancellation { pendingCallback = null }
            }
        }
    }

    // ---- Pre-recorded audio playback ----

    private val audioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private suspend fun beepAndWait() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val origVol = am.getStreamVolume(AudioManager.STREAM_ALARM)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
        if (origVol < maxVol) {
            am.setStreamVolume(AudioManager.STREAM_ALARM, maxVol, 0)
        }
        try {
            playAndWait(R.raw.cmd_beep)
        } finally {
            if (am.getStreamVolume(AudioManager.STREAM_ALARM) != origVol) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, origVol, 0)
            }
        }
    }

    private suspend fun playAndWait(@RawRes resId: Int, timeoutMs: Long = 8000) {
    withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine<Unit> { cont ->
            val mp = MediaPlayer.create(this@MainActivity, resId, audioAttributes, 0)
            if (mp == null) {
                if (cont.isActive) cont.resume(Unit)
            } else {
                mp.setOnCompletionListener {
                    it.release()
                    if (cont.isActive) cont.resume(Unit)
                }
                mp.setOnErrorListener { _, _, _ ->
                    mp.release()
                    if (cont.isActive) cont.resume(Unit)
                    true
                }
                try {
                    mp.start()
                } catch (e: Exception) {
                    mp.release()
                    if (cont.isActive) cont.resume(Unit)
                }
                cont.invokeOnCancellation { runCatching { mp.release() } }
            }
        }
    }
}

    private fun play(@RawRes resId: Int) {
        val mp = MediaPlayer.create(this, resId, audioAttributes, 0) ?: return
        mp.setOnCompletionListener { it.release() }
        mp.start()
    }

    private fun seriesLabelToRes(label: String): Int? {
        return when (label.trim().lowercase()) {
            "5 seconds series"  -> R.raw.cmd_series_5s
            "10 seconds series" -> R.raw.cmd_series_10s
            "15 seconds series" -> R.raw.cmd_series_15s
            "20 seconds series" -> R.raw.cmd_series_20s
            "30 seconds series" -> R.raw.cmd_series_30s
            else -> null
        }
    }

    // ---- Sequence control ----

    private fun startSequence() {
        if (job?.isActive == true) return
        startButton.isEnabled = false
        cancelButton.isEnabled = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                startButton.isEnabled = true
                cancelButton.isEnabled = false
            }
        }
    }

    private fun cancelSequence() {
        job?.cancel()
        tts.stop()
        pendingCallback = null
        statusText.text = "Cancelled"
        countdownText.text = "—"
        startButton.isEnabled = true
        cancelButton.isEnabled = false
    }

    private suspend fun runSequence(p: Preset) {
        // Preparation
        statusText.text = "Preparation"

        // Series label — pre-recorded if we have a match, else TTS, else tiny pause
        val seriesRes = seriesLabelToRes(p.seriesLabel)
        if (seriesRes != null) {
            playAndWait(seriesRes)
        } else if (ttsReady) {
            speakAndWait(p.seriesLabel)
        } else {
            delay(300)
        }

        // Load — always pre-recorded
        playAndWait(R.raw.cmd_load)

        countdown(p.prepTimeSec)

        // Attention — audio plays concurrently with the countdown
        statusText.text = "Attention"
        play(R.raw.cmd_attention)
        countdown(p.attentionTimeSec)

        // Series
        statusText.text = "Series"
        beepAndWait()
        countdown(p.seriesTimeSec)
        beepAndWait()

        // Unload — always pre-recorded
        playAndWait(R.raw.cmd_unload)
    }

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

    // ---- Preset persistence (unchanged) ----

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
    }
}
