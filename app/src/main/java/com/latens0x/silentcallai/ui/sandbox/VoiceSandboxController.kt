package com.latens0x.silentcallai.ui.sandbox

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.latens0x.silentcallai.ai.VoiceAgentEngine
import com.latens0x.silentcallai.ai.audio.AudioResampler
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.core.SettingsRepository
import com.latens0x.silentcallai.data.CallDao
import com.latens0x.silentcallai.data.CallRecordEntity
import com.latens0x.silentcallai.data.ChatTurn
import com.latens0x.silentcallai.notifications.CallNotificationManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class SandboxUiState(
    val isSessionActive: Boolean = false,
    val isMicListening: Boolean = false,
    val isBusy: Boolean = false,
    val statusMessage: String = "Idle (0 MB AI RAM). Tap Start Sandbox to test STT -> Qwen3 -> Kokoro.",
    val transcript: List<ChatTurn> = emptyList(),
    val partialTranscript: String = ""
)

class VoiceSandboxController(
    private val context: Context,
    private val voiceAgentEngine: VoiceAgentEngine,
    private val settingsRepository: SettingsRepository,
    private val callDao: CallDao
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _uiState = MutableStateFlow(SandboxUiState())
    val uiState: StateFlow<SandboxUiState> = _uiState.asStateFlow()

    private var micJob: Job? = null
    private var audioTrack: AudioTrack? = null
    private var sessionStartMs: Long = 0L

    init {
        scope.launch {
            voiceAgentEngine.livePartialTranscript.collect { partial ->
                _uiState.value = _uiState.value.copy(partialTranscript = partial)
            }
        }
        scope.launch {
            voiceAgentEngine.preWarmStepText.collect { step ->
                if (_uiState.value.isBusy && !_uiState.value.isSessionActive && step.isNotBlank()) {
                    _uiState.value = _uiState.value.copy(statusMessage = step)
                }
            }
        }
    }

    fun startSandboxSession() {
        if (_uiState.value.isBusy || _uiState.value.isSessionActive) return
        scope.launch {
            try {
                _uiState.value = _uiState.value.copy(
                    isBusy = true,
                    statusMessage = "Pre-warming Qwen3, Kokoro TTS, Zipformer STT & Silero VAD...",
                    transcript = emptyList()
                )

                val warmed = voiceAgentEngine.preWarm()
                if (!warmed) {
                    val err = voiceAgentEngine.lastLoadError.value
                        ?: "Models missing. Download all 4 models in the Models tab first."
                    _uiState.value = _uiState.value.copy(
                        isBusy = false,
                        statusMessage = err
                    )
                    return@launch
                }

                sessionStartMs = System.currentTimeMillis()
                val settings = settingsRepository.getCurrentSettings()
                val greeting = settings.resolvedGreeting()
                val turns = listOf(ChatTurn("AI", greeting))

                voiceAgentEngine.onBargeInListener = {
                    stopPlaybackNow()
                }

                _uiState.value = _uiState.value.copy(
                    isSessionActive = true,
                    isBusy = false,
                    transcript = turns,
                    statusMessage = "Sandbox warm & active. Speak via Mic or type a simulated caller line."
                )

                val greetingAudio = voiceAgentEngine.synthesizeSentence(greeting, 24000)
                if (greetingAudio != null) {
                    playAudio(greetingAudio.first, greetingAudio.second)
                }
            } catch (t: Throwable) {
                t.printStackTrace()
                _uiState.value = _uiState.value.copy(
                    isBusy = false,
                    statusMessage = "Sandbox error: ${t::class.java.simpleName}: ${t.message}"
                )
            }
        }
    }

    fun toggleMicListening() {
        if (!_uiState.value.isSessionActive) return
        if (_uiState.value.isMicListening) {
            stopMicCapture()
        } else {
            startMicCapture()
        }
    }

    private fun startMicCapture() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            _uiState.value = _uiState.value.copy(
                statusMessage = "Grant Microphone permission to test live voice input."
            )
            return
        }

        val minBuf = AudioRecord.getMinBufferSize(
            AppConstants.AI_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(2048)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            AppConstants.AI_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            _uiState.value = _uiState.value.copy(statusMessage = "Unable to initialize AudioRecord")
            return
        }

        _uiState.value = _uiState.value.copy(
            isMicListening = true,
            statusMessage = "Listening at 16 kHz... Speak to test STT & barge-in."
        )

        micJob = scope.launch {
            val buffer = ByteArray(1024)
            recorder.startRecording()
            try {
                while (isActive && _uiState.value.isMicListening) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 1) {
                        val even = read - (read % 2)
                        val floatSamples = AudioResampler.pcm16BytesToFloat(buffer, even)
                        val result = voiceAgentEngine.processCallerAudioChunk(
                            floatSamples,
                            AppConstants.AI_SAMPLE_RATE
                        )
                        val utterance = result.finalizedUtterance
                        if (!utterance.isNullOrBlank()) {
                            handleCallerUtterance(utterance)
                        }
                    }
                }
            } finally {
                runCatching {
                    recorder.stop()
                    recorder.release()
                }
            }
        }
    }

    fun stopMicCapture() {
        micJob?.cancel()
        micJob = null
        _uiState.value = _uiState.value.copy(isMicListening = false)
    }

    fun sendTypedCallerLine(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || !_uiState.value.isSessionActive || _uiState.value.isBusy) return
        scope.launch {
            handleCallerUtterance(clean)
        }
    }

    private suspend fun handleCallerUtterance(utterance: String) {
        try {
            val updatedWithCaller = _uiState.value.transcript + ChatTurn("Caller", utterance)
            _uiState.value = _uiState.value.copy(
                isBusy = true,
                transcript = updatedWithCaller,
                statusMessage = "Qwen3 thinking -> Kokoro synthesizing..."
            )

            val settings = settingsRepository.getCurrentSettings()
            voiceAgentEngine.streamReplySentences(
                callerUtterance = utterance,
                history = updatedWithCaller,
                ownerName = settings.ownerName
            ).collect { sentence ->
                if (!voiceAgentEngine.bargeInTriggered.get()) {
                    _uiState.value = _uiState.value.copy(
                        transcript = _uiState.value.transcript + ChatTurn("AI", sentence)
                    )
                    val ttsAudio = voiceAgentEngine.synthesizeSentence(sentence, 24000)
                    if (ttsAudio != null && !voiceAgentEngine.bargeInTriggered.get()) {
                        playAudio(ttsAudio.first, ttsAudio.second)
                    }
                }
            }

            _uiState.value = _uiState.value.copy(
                isBusy = false,
                statusMessage = if (_uiState.value.isMicListening) {
                    "Listening at 16 kHz..."
                } else {
                    "Reply complete. Continue speaking/typing or End & Summarize."
                }
            )
        } catch (t: Throwable) {
            t.printStackTrace()
            _uiState.value = _uiState.value.copy(
                isBusy = false,
                statusMessage = "Reply error: ${t::class.java.simpleName}: ${t.message}"
            )
        }
    }

    fun endAndSummarizeSession() {
        if (!_uiState.value.isSessionActive) return
        stopMicCapture()
        stopPlaybackNow()

        scope.launch {
            _uiState.value = _uiState.value.copy(
                isBusy = true,
                statusMessage = "Generating structured call summary & releasing native AI RAM..."
            )
            val snapshot = _uiState.value.transcript
            val summary = voiceAgentEngine.generatePostCallSummary(snapshot)
            val durationSec = ((System.currentTimeMillis() - sessionStartMs) / 1000L)
                .toInt()
                .coerceAtLeast(1)

            val record = CallRecordEntity(
                callerNumber = "Sandbox Caller",
                callerName = summary.callerName,
                timestampMs = System.currentTimeMillis(),
                durationSeconds = durationSec,
                urgency = summary.urgency,
                summary = summary.summary,
                transcriptJson = json.encodeToString(snapshot),
                sourceType = "SANDBOX"
            )
            val id = callDao.insertCall(record)
            CallNotificationManager.showCallSummaryNotification(context, record.copy(id = id))

            voiceAgentEngine.unloadModels()
            _uiState.value = SandboxUiState(
                isSessionActive = false,
                isMicListening = false,
                isBusy = false,
                statusMessage = "Saved summary [${summary.urgency}] & unloaded AI models (0 MB active RAM).",
                transcript = emptyList()
            )
        }
    }

    private suspend fun playAudio(samples: FloatArray, sampleRate: Int) = withContext(Dispatchers.IO) {
        if (samples.isEmpty()) return@withContext
        stopPlaybackNow()
        val pcmBytes = AudioResampler.floatToPcm16Bytes(samples)
        val minSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minSize)
            .build()

        audioTrack = track
        runCatching {
            track.play()
            var offset = 0
            while (offset < pcmBytes.size && !voiceAgentEngine.bargeInTriggered.get()) {
                val chunk = minOf(4096, pcmBytes.size - offset)
                val written = track.write(pcmBytes, offset, chunk)
                if (written <= 0) break
                offset += written
            }
            track.stop()
            track.release()
        }
        if (audioTrack === track) {
            audioTrack = null
        }
    }

    private fun stopPlaybackNow() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.stop()
            audioTrack?.release()
        }
        audioTrack = null
    }

    fun release() {
        stopMicCapture()
        stopPlaybackNow()
    }
}
