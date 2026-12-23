package inc.`fun`.joyride.wake

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import inc.`fun`.joyride.agent.*
import inc.`fun`.joyride.island.IslandSession
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Foreground, answer-only invocation. Android handles keyguard before capture starts. */
class VoiceQuestionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var status: TextView
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private var started = false
    private var ownsSession = false
    private var stopListener: RestStopListener? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        status = TextView(this).apply { textSize = 20f; text = "Preparing voice assistance…" }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
            addView(status)
            addView(Button(context).apply { text = "Stop"; setOnClickListener { finish() } })
        })
        speech = TextToSpeech(this) { speechReady = it == TextToSpeech.SUCCESS }
        speech?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(id: String?) = Unit
            override fun onDone(id: String?) { runOnUiThread { finish() } }
            @Deprecated("Android TTS callback")
            override fun onError(id: String?) { runOnUiThread { stopListener?.close() } }
        })
    }

    override fun onResume() {
        super.onResume()
        if (started || getSystemService(KeyguardManager::class.java).isDeviceLocked) return
        started = true
        if (AgentForeground.active != null) { finish(); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        else listen()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, permissions, grants)
        if (code == 1 && grants.firstOrNull() == PackageManager.PERMISSION_GRANTED && !isFinishing) listen()
        else finish()
    }

    private fun listen() {
        if (getSystemService(KeyguardManager::class.java).isDeviceLocked || AgentForeground.active != null) { finish(); return }
        val selected = AgentSettings.provider(this)
        val key = AgentSettings.apiKey(this, selected.id)
        if (key.isBlank()) { WakeEngine.onSessionHalted(this); status.text = "Add your provider key in FreeRide settings."; return }
        val provider = if (Providers.usesGeminiLive(this)) Providers.GEMINI else selected
        val model = if (Providers.usesGeminiLive(this)) provider.defaultModel else AgentSettings.model(this, provider.id)
        WakeEngine.onSessionStartRequested(this)
        ownsSession = true
        val name = AgentSettings.assistantName(this)
        val tuning = WakeTuning.forSensitivity(AgentSettings.wakeSensitivity(this))
        scope.launch {
            try {
                val wav = withContext(Dispatchers.IO) {
                    StopStream(assets, name, tuning).use { stop ->
                        withContext(Dispatchers.Main) {
                            status.text = "Listening…"
                            val recorder = WakeEngine.claimCommandRecorder()
                            try {
                                VoiceRecorder.record(IslandSession(), recorder) { pcm, size ->
                                    stop.accept(FloatArray(size) { pcm[it] / 32768f })
                                }
                            } finally {
                                recorder?.release()
                            }
                        }
                    }
                }
                stopListener = RestStopListener(this@VoiceQuestionActivity, name, tuning) { finish() }.also { it.start() }
                status.text = "Understanding…"
                val question = withContext(Dispatchers.IO) { ModelClient.transcribe(provider, key, model, wav) }
                val messages = JSONArray().put(JSONObject().put("role","system").put("content",
                    "Answer the spoken question concisely for text to speech. You cannot control the device in this mode."))
                    .put(JSONObject().put("role","user").put("content", question))
                val answer = withContext(Dispatchers.IO) { ModelClient.chat(provider, key, model, messages) }
                status.text = answer
                if (!speechReady || speech?.speak(answer.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "answer") != TextToSpeech.SUCCESS)
                    stopListener?.close()
            } catch (e: CancellationException) { throw e }
            catch (e: LocalStopDetected) { finish() }
            catch (e: Exception) {
                stopListener?.close()
                status.text = "Voice request failed. Check the microphone, connection and model settings."
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (ownsSession) { scope.cancel(); speech?.stop(); stopListener?.close(); finish() }
    }

    override fun onDestroy() {
        scope.cancel()
        speech?.shutdown()
        stopListener?.close()
        if (ownsSession) WakeEngine.onSessionEnded(this)
        super.onDestroy()
    }
}
