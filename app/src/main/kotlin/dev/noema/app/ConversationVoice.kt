package dev.noema.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.noema.agent.ModelCapabilities
import dev.noema.design.NoemaIcon
import dev.noema.storage.MaxTurnImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

private enum class Capture { Dictate, Record }

internal fun pcmWave(pcm: ByteArray): ByteArray {
    require(pcm.isNotEmpty() && pcm.size % 2 == 0 && pcm.size <= MaxVoiceBytes)
    return ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".encodeToByteArray()).putInt(pcm.size + 36).put("WAVEfmt ".encodeToByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        .put("data".encodeToByteArray()).putInt(pcm.size).put(pcm).array()
}

internal const val MaxVoiceBytes = 16_000 * 2 * 120

private class VoiceCapture(val context: Context, private val temporary: Boolean) {
    var active by mutableStateOf<Capture?>(null)
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var discard = false

    fun finish() {
        recognizer?.stopListening()
        recorder?.let { runCatching { it.stop() } }
    }

    fun cancel() {
        discard = true
        recognizer?.let { it.cancel(); it.destroy() }
        recognizer = null
        active = null
        finish()
    }

    fun dictate(output: (String) -> Unit, failed: () -> Unit) {
        if (temporary || Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) {
            failed()
            return
        }
        val service = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = service
        active = Capture.Dictate
        fun close() {
            if (recognizer === service) { recognizer = null; active = null; service.destroy() }
        }
        service.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                if (recognizer !== service) return
                val transcript = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                close()
                if (!transcript.isNullOrBlank()) output(transcript) else failed()
            }
            override fun onError(error: Int) { if (recognizer === service) { close(); failed() } }
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onPartialResults(partialResults: Bundle?) = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        service.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(
            RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM))
    }

    @SuppressLint("MissingPermission") // Called only after the visible user's RECORD_AUDIO grant is checked.
    suspend fun record(): ByteArray? {
        check(recorder == null && active == null)
        val channel = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val size = AudioRecord.getMinBufferSize(16_000, channel, format)
        require(size > 0)
        val device = AudioRecord(MediaRecorder.AudioSource.MIC, 16_000, channel, format, maxOf(size, 8192))
        discard = false
        recorder = device
        try {
            require(device.state == AudioRecord.STATE_INITIALIZED)
            device.startRecording()
            require(device.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            active = Capture.Record
            return withContext(Dispatchers.IO) {
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (!discard && out.size() < MaxVoiceBytes && device.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    ensureActive()
                    val n = device.read(buffer, 0, minOf(buffer.size, MaxVoiceBytes - out.size()))
                    if (n <= 0) {
                        check(discard || device.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                        break
                    }
                    out.write(buffer, 0, n)
                }
                if (discard || out.size() == 0) null else pcmWave(out.toByteArray())
            }
        } finally {
            runCatching { device.stop() }
            device.release()
            recorder = null
            active = null
        }
    }
}

@Composable
internal fun VoiceComposerAction(draft: TextFieldState, photos: DraftPhotos, model: ModelCapabilities?,
    temporary: Boolean, enabled: Boolean, menu: Boolean, setMenu: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val input = remember(temporary) { VoiceCapture(context.applicationContext, temporary) }
    var pending by remember { mutableStateOf<Capture?>(null) }
    LifecycleStartEffect(input) { onStopOrDispose { pending = null; input.cancel() } }
    val offline = remember(menu, temporary) { !temporary && Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }
    val canRecord = supportsUserAttachment("audio/wav", model) && photos.images.size < MaxTurnImages
    if (temporary && !canRecord && input.active == null) return
    val begin: (Capture) -> Unit = { selected ->
        if (enabled && !photos.loading && input.active == null) scope.launch {
            try {
                when (selected) {
                    Capture.Dictate -> if (!temporary && offline) input.dictate(draft::prefill) { photos.message = context.getString(R.string.sys_voice_failed) }
                    Capture.Record -> if (canRecord) {
                        photos.loading = true
                        try { input.record()?.let { bytes ->
                            photos.images += ConversationImage("audio/wav", bytes, context.getString(R.string.sys_recorded_name))
                        } } finally { photos.loading = false }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { input.cancel(); photos.message = context.getString(R.string.sys_mic_failed) }
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val choice = pending
        pending = null
        if (granted && choice != null) begin(choice) else if (!granted) photos.message = context.getString(R.string.sys_mic_failed)
    }
    fun select(action: Capture) {
        setMenu(false)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin(action)
        else { pending = action; launcher.launch(Manifest.permission.RECORD_AUDIO) }
    }
    Box {
        if (input.active != null) ConversationIconButton(NoemaIcon.Stop, stringResource(R.string.sys_stop_mic)) { input.finish() }
        else ConversationIconButton(NoemaIcon.Microphone, stringResource(R.string.sys_mic_menu)) { if (enabled) setMenu(true) }
        DropdownMenu(expanded = menu, onDismissRequest = { setMenu(false) }) {
            if (!temporary) DropdownMenuItem(text = { Text(stringResource(if (offline) R.string.sys_dictate else R.string.sys_offline_recognizer)) },
                enabled = offline, onClick = { select(Capture.Dictate) })
            if (canRecord) DropdownMenuItem(text = { Text(stringResource(R.string.sys_record)) }, onClick = { select(Capture.Record) })
        }
    }
}

internal class MessageReader(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var generation = 0L
    var speaking by mutableStateOf<String?>(null)
        private set

    fun stop() {
        generation++
        speaking = null
        engine?.stop()
        engine?.shutdown()
        engine = null
    }

    fun toggle(id: String, text: String) {
        val already = speaking == id
        stop()
        if (already || text.isBlank()) return
        speaking = id
        val revision = generation
        fun error() {
            if (generation == revision) {
                stop()
                Toast.makeText(context, R.string.sys_tts_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
        try {
            engine = TextToSpeech(context) { status -> main.post {
                if (revision != generation) return@post
                val tts = engine
                if (tts == null || status != TextToSpeech.SUCCESS) { error(); return@post }
                val localVoices = tts.voices.orEmpty().filterNot { it.isNetworkConnectionRequired ||
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED in it.features.orEmpty() }
                val language = context.resources.configuration.locales[0] ?: Locale.getDefault()
                val voice = localVoices.firstOrNull { it.locale == language } ?: localVoices.firstOrNull { it.locale.language == language.language }
                if (voice == null || tts.setVoice(voice) == TextToSpeech.ERROR) { error(); return@post }
                val parts = text.chunked(TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(1))
                val last = parts.lastIndex.toString()
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == last) main.post { if (revision == generation) stop() }
                    }
                    @Deprecated("Platform callback") override fun onError(utteranceId: String?) { main.post { error() } }
                })
                for ((index, part) in parts.withIndex()) {
                    if (tts.speak(part, TextToSpeech.QUEUE_ADD, null, index.toString()) == TextToSpeech.ERROR) { error(); break }
                }
            } }
        } catch (_: RuntimeException) { error() }
    }
}
