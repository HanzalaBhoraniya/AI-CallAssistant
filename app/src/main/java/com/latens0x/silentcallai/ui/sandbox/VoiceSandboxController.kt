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
import com.latens0x.silentcallai.contacts.ContactLookupHelper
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
import kotlinx.coroutines.delay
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
    val resolvedContactName: String? = null,
    val simulatedNumber: String = "",
    val statusMessage: String = "Idle (0 MB AI RAM). Start Sandbox to test Whisper -> Qwen3 -> Piper Hindi.",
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
    private var silenceTimerJob: Job? = null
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

    fun startSandboxSession(simulatedPhoneNumber: String = "") {
        if (_uiState.value.isBusy || _uiState.value.isSessionActive) return
        scope.launch {
            try {
                val trimmedNumber = simulatedPhoneNumber.trim()
                val contactName = ContactLookupHelper.lookupDisplayName(context, trimmedNumber)

                _uiState.value = _uiState.value.copy(
                    isBusy = true,
                    resolvedContactName = contactName,
                    simulatedNumber = trimmedNumber,
                    statusMessage = "Pre-warming Qwen3, Piper Hindi TTS, Whisper STT & Silero VAD...",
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
                voiceAgentEngine.onBargeInListener = {
                    stopPlaybackNow()
                }

                val callerLabel = when {
                    contactName != null -> "Contact matched: $contactName"
                    trimmedNumber.isNotEmpty() -> "Unknown number: $trimmedNumber"
                    else -> "Unknown caller"
                }

                // Listen-first: enter LISTENING immediately with NO hardcoded greeting.
                _uiState.value = _uiState.value.copy(
                    isSessionActive = true,
                    isBusy = false,
                    transcript = emptyList(),
                    statusMessage = "Listening ($callerLabel)... Speak in Hindi/English or type below."
                )

                // Automatically open mic if RECORD_AUDIO is granted
                val hasMic = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    startMicCapture()
                }

                // 4.0s silence check-in if caller says nothing after pickup
                silenceTimerJob?.cancel()
                silenceTimerJob = scope.launch {
                    delay(AppConstants.SILENCE_CHECKIN_DELAY_MS)
                    val state = _uiState.value
                    if (state.isSessionActive && state.transcript.isEmpty() && !state.isBusy) {
                        _uiState.value = state.copy(
                            transcript = listOf(ChatTurn("AI", AppConstants.SILENCE_CHECKIN_TEXT_LOG)),
                            statusMessage = "4s silence check-in -> Listening..."
                        )
                        val audio = voiceAgentEngine.synthesizeSentence(
                            AppConstants.SILENCE_CHECKIN_TEXT_TTS,
                            AppConstants.PIPER_SAMPLE_RATE
                        )
                        if (audio != null) {
                            playAudio(audio.first, audio.second)
                        }
                    }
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
            statusMessage = "Listening at 16 kHz (Hindi / English / Hinglish)..."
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
                        if (result.speechDetected) {
                            silenceTimerJob?.cancel()
                        }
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
        silenceTimerJob?.cancel()
        scope.launch {
            handleCallerUtterance(clean)
        }
    }

    private suspend fun handleCallerUtterance(utterance: String) {
        try {
            silenceTimerJob?.cancel()
            val updatedWithCaller = _uiState.value.transcript + ChatTurn("Caller", utterance)
            _uiState.value = _uiState.value.copy(
                isBusy = true,
                transcript = updatedWithCaller,
                statusMessage = "Qwen3 thinking (Hinglish) -> Piper synthesizing..."
            )

            val settings = settingsRepository.getCurrentSettings()
            voiceAgentEngine.streamReplySentences(
                callerUtterance = utterance,
                history = updatedWithCaller,
                ownerName = settings.ownerName,
                savedContactName = _uiState.value.resolvedContactName
            ).collect { sentence ->
                if (!voiceAgentEngine.bargeInTriggered.get()) {
                    _uiState.value = _uiState.value.copy(
                        transcript = _uiState.value.transcript + ChatTurn("AI", sentence)
                    )
                    val ttsAudio = voiceAgentEngine.synthesizeSentence(
                        sentence,
                        AppConstants.PIPER_SAMPLE_RATE
                    )
                    if (ttsAudio != null && !voiceAgentEngine.bargeInTriggered.get()) {
                        playAudio(ttsAudio.first, ttsAudio.second)
                    }
                }
            }

            _uiState.value = _uiState.value.copy(
                isBusy = false,
                statusMessage = if (_uiState.value.isMicListening) {
                    "Listening at 16 kHz (Hindi / English / Hinglish)..."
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
        silenceTimerJob?.cancel()
        stopMicCapture()
        stopPlaybackNow()

        scope.launch {
            try {
                _uiState.value = _uiState.value.copy(
                    isBusy = true,
                    statusMessage = "Generating structured call summary & releasing native AI RAM..."
                )
                val snapshot = _uiState.value.transcript
                val savedName = _uiState.value.resolvedContactName
                val number = _uiState.value.simulatedNumber.ifBlank { "Sandbox Caller" }
                val summary = voiceAgentEngine.generatePostCallSummary(snapshot, savedName)
                val durationSec = ((System.currentTimeMillis() - sessionStartMs) / 1000L)
                    .toInt()
                    .coerceAtLeast(1)

                val record = CallRecordEntity(
                    callerNumber = number,
                    callerName = savedName ?: summary.callerName,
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
            } catch (t: Throwable) {
                t.printStackTrace()
                voiceAgentEngine.unloadModels()
                _uiState.value = SandboxUiState(
                    isSessionActive = false,
                    statusMessage = "Summary error: ${t::class.java.simpleName}: ${t.message}"
                )
            }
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
        silenceTimerJob?.cancel()
        stopMicCapture()
        stopPlaybackNow()
    }
}
