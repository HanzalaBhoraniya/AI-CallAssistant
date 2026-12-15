package com.latens0x.silentcallai.ai

import android.os.Debug
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.latens0x.silentcallai.ai.audio.AudioResampler
import com.latens0x.silentcallai.ai.audio.PcmRingBuffer
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.core.CrashDiagnostics
import com.latens0x.silentcallai.data.ChatTurn
import com.latens0x.silentcallai.models.ModelManager
import dev.ffmpegkit.llama.Llama
import dev.ffmpegkit.llama.LlamaConfig
import dev.ffmpegkit.llama.LlamaModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

enum class AiEngineState(val label: String) {
    DORMANT("Dormant (0 MB)"),
    WARMING_UP("Pre-warming Models..."),
    READY("Listening Ready"),
    PROCESSING("Active Screening"),
    UNLOADING("Releasing RAM...")
}

@Serializable
data class PostCallSummary(
    val callerName: String = "Unknown Caller",
    val urgency: String = "NORMAL",
    val summary: String = "Caller did not leave full details."
)

data class CallerAudioResult(
    val partialTranscript: String,
    val finalizedUtterance: String?,
    val speechDetected: Boolean,
    val bargeInTriggered: Boolean
)

class VoiceAgentEngine(
    private val modelManager: ModelManager,
    private val diagnostics: CrashDiagnostics? = null
) {

    private val lifecycleMutex = Mutex()
    private val inferenceMutex = Mutex()
    private val sttLock = Any()
    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    private var llamaModel: LlamaModel? = null
    private var vad: Vad? = null
    private var offlineRecognizer: OfflineRecognizer? = null
    private var tts: OfflineTts? = null

    private var baselineNativePssMb: Long = 0L
    private var loadedPeakNativeDeltaMb: Long = 0L

    private val vadScratchBuffer = ArrayList<Float>(1024)
    private val activeSpeechBuffer = ArrayList<Float>(AppConstants.AI_SAMPLE_RATE * 12)

    val outboundRingBuffer = PcmRingBuffer()
    val isSpeakingTts = AtomicBoolean(false)
    val bargeInTriggered = AtomicBoolean(false)
    @Volatile
    var onBargeInListener: (() -> Unit)? = null

    private val _engineState = MutableStateFlow(AiEngineState.DORMANT)
    val engineState: StateFlow<AiEngineState> = _engineState.asStateFlow()

    private val _livePartialTranscript = MutableStateFlow("")
    val livePartialTranscript: StateFlow<String> = _livePartialTranscript.asStateFlow()

    private val _lastLoadError = MutableStateFlow<String?>(null)
    val lastLoadError: StateFlow<String?> = _lastLoadError.asStateFlow()

    private val _preWarmStepText = MutableStateFlow("")
    val preWarmStepText: StateFlow<String> = _preWarmStepText.asStateFlow()

    fun isWarm(): Boolean =
        llamaModel?.isLoaded == true && vad != null && offlineRecognizer != null && tts != null

    fun estimatedActiveAiRamMb(): Long {
        if (!isWarm()) return 0L
        val currentNativeMb = Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)
        val pssInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(pssInfo)
        val nativePssMb = pssInfo.nativePss.toLong() / 1024L
        val delta = max(0L, nativePssMb - baselineNativePssMb)
        loadedPeakNativeDeltaMb = max(loadedPeakNativeDeltaMb, max(delta, currentNativeMb))
        return max(delta, 1L)
    }

    /**
     * Loads Qwen3-1.7B, Piper VITS Hindi TTS, Whisper Base STT, and Silero VAD into RAM on demand.
     * Enforces 0 MB active AI RAM prior to invocation.
     */
    suspend fun preWarm(): Boolean = lifecycleMutex.withLock {
        if (isWarm()) {
            _engineState.value = AiEngineState.READY
            return@withLock true
        }

        _lastLoadError.value = null
        val llmFile = modelManager.getLlmModelFile()
        val vadFile = modelManager.getVadModelFile()
        val sttPaths = modelManager.getSttModelPaths()
        val ttsPaths = modelManager.getTtsModelPaths()

        if (llmFile == null || vadFile == null || sttPaths == null || ttsPaths == null) {
            val missing = buildList {
                if (llmFile == null) add("Qwen3 LLM")
                if (vadFile == null) add("Silero VAD")
                if (sttPaths == null) add("Whisper Base STT")
                if (ttsPaths == null) add("Piper Hindi TTS")
            }.joinToString(", ")
            _lastLoadError.value = "Missing or incomplete model files: $missing"
            _engineState.value = AiEngineState.DORMANT
            return@withLock false
        }

        _engineState.value = AiEngineState.WARMING_UP
        val pssBefore = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        baselineNativePssMb = pssBefore.nativePss.toLong() / 1024L
        diagnostics?.startPreWarmTrace("Starting preWarm (Whisper+Piper+Qwen3)")

        return@withLock withContext(Dispatchers.IO) {
            try {
                // 1. Qwen3-1.7B-Instruct Q4_K_M via llama.cpp (2 threads, ctx=1024)
                _preWarmStepText.value = "[1/4] Loading Qwen3-1.7B LLM..."
                diagnostics?.appendPreWarmStep("[1/4] Loading Qwen3-1.7B (ctx=1024, threads=2)")
                llamaModel = Llama.loadModel(
                    modelPath = llmFile.absolutePath,
                    config = LlamaConfig(
                        contextSize = 1024,
                        threads = 2,
                        gpuLayers = 0,
                        temperature = 0.7f,
                        topP = 0.85f,
                        topK = 20
                    )
                )

                // 2. Piper VITS Hindi Neural TTS (hi_IN-pratham-medium, ~64 MB)
                _preWarmStepText.value = "[2/4] Loading Piper Hindi TTS..."
                diagnostics?.appendPreWarmStep("[2/4] Loading Piper VITS Hindi TTS (threads=2)")
                tts = OfflineTts(
                    assetManager = null,
                    config = OfflineTtsConfig(
                        model = OfflineTtsModelConfig(
                            vits = OfflineTtsVitsModelConfig(
                                model = ttsPaths.modelPath,
                                tokens = ttsPaths.tokensPath,
                                dataDir = ttsPaths.dataDirPath
                            ),
                            numThreads = 2,
                            debug = false,
                            provider = "cpu"
                        ),
                        maxNumSentences = 1
                    )
                )

                // 3. Sherpa-ONNX Whisper Base int8 (language="" -> auto Hindi / English / Hinglish)
                _preWarmStepText.value = "[3/4] Loading Whisper Base STT..."
                diagnostics?.appendPreWarmStep("[3/4] Loading Whisper Base STT (threads=2)")
                offlineRecognizer = OfflineRecognizer(
                    assetManager = null,
                    config = OfflineRecognizerConfig(
                        featConfig = FeatureConfig(
                            sampleRate = AppConstants.AI_SAMPLE_RATE,
                            featureDim = 80
                        ),
                        modelConfig = OfflineModelConfig(
                            whisper = OfflineWhisperModelConfig(
                                encoder = sttPaths.encoderPath,
                                decoder = sttPaths.decoderPath,
                                language = "",
                                task = "transcribe"
                            ),
                            tokens = sttPaths.tokensPath,
                            numThreads = 2,
                            provider = "cpu",
                            modelType = "whisper"
                        ),
                        decodingMethod = "greedy_search"
                    )
                )

                // 4. Silero VAD (16 kHz, 400ms pause segmentation, 12s max segment)
                _preWarmStepText.value = "[4/4] Loading Silero VAD..."
                diagnostics?.appendPreWarmStep("[4/4] Loading Silero VAD")
                vad = Vad(
                    assetManager = null,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = vadFile.absolutePath,
                            threshold = 0.5f,
                            minSilenceDuration = 0.4f,
                            minSpeechDuration = 0.25f,
                            windowSize = AppConstants.VAD_WINDOW_SAMPLES,
                            maxSpeechDuration = 12.0f
                        ),
                        sampleRate = AppConstants.AI_SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                        debug = false
                    )
                )

                _livePartialTranscript.value = ""
                vadScratchBuffer.clear()
                activeSpeechBuffer.clear()
                bargeInTriggered.set(false)
                isSpeakingTts.set(false)
                outboundRingBuffer.clear()
                _preWarmStepText.value = "All 4 models loaded"
                diagnostics?.markPreWarmComplete()
                _engineState.value = AiEngineState.READY
                true
            } catch (t: Throwable) {
                t.printStackTrace()
                val msg = "${t::class.java.simpleName}: ${t.message ?: "Unknown native/load error"} (step: ${_preWarmStepText.value})"
                _lastLoadError.value = msg
                diagnostics?.recordCrash("VoiceAgentEngine.preWarm", t)
                releaseAllInternal()
                _engineState.value = AiEngineState.DORMANT
                false
            }
        }
    }

    /**
     * Streams 16 kHz PCM into Silero VAD. On speech end (~400ms pause) or 12s buffer limit,
     * transcribes the utterance via Whisper Base OfflineRecognizer.
     */
    fun processCallerAudioChunk(
        samples: FloatArray,
        sampleRate: Int = AppConstants.AI_SAMPLE_RATE
    ): CallerAudioResult {
        val currentVad = vad
        val currentRecognizer = offlineRecognizer

        if (currentVad == null || currentRecognizer == null || samples.isEmpty()) {
            return CallerAudioResult("", null, speechDetected = false, bargeInTriggered = false)
        }

        _engineState.value = AiEngineState.PROCESSING
        val samples16k = if (sampleRate != AppConstants.AI_SAMPLE_RATE) {
            AudioResampler.resample(samples, sampleRate, AppConstants.AI_SAMPLE_RATE)
        } else {
            samples
        }

        for (s in samples16k) {
            vadScratchBuffer.add(s)
        }
        while (vadScratchBuffer.size >= AppConstants.VAD_WINDOW_SAMPLES) {
            val window = FloatArray(AppConstants.VAD_WINDOW_SAMPLES) { idx -> vadScratchBuffer[idx] }
            vadScratchBuffer.subList(0, AppConstants.VAD_WINDOW_SAMPLES).clear()
            currentVad.acceptWaveform(window)
        }

        val speechDetected = currentVad.isSpeechDetected()
        var bargeInNow = false

        if (speechDetected) {
            for (s in samples16k) {
                activeSpeechBuffer.add(s)
            }
            _livePartialTranscript.value = "Caller speaking..."
            if (isSpeakingTts.get() && bargeInTriggered.compareAndSet(false, true)) {
                bargeInNow = true
                outboundRingBuffer.clear()
                isSpeakingTts.set(false)
                onBargeInListener?.invoke()
            }
        }

        val collectedSegments = mutableListOf<FloatArray>()
        while (!currentVad.empty()) {
            val seg = currentVad.front()
            currentVad.pop()
            if (seg.samples.isNotEmpty()) {
                collectedSegments.add(seg.samples)
            }
            activeSpeechBuffer.clear()
        }

        // Enforce 12-second max continuous speech buffer
        if (collectedSegments.isEmpty() && activeSpeechBuffer.size >= MAX_SPEECH_SAMPLES) {
            currentVad.flush()
            while (!currentVad.empty()) {
                val seg = currentVad.front()
                currentVad.pop()
                if (seg.samples.isNotEmpty()) {
                    collectedSegments.add(seg.samples)
                }
            }
            if (collectedSegments.isEmpty() && activeSpeechBuffer.isNotEmpty()) {
                collectedSegments.add(activeSpeechBuffer.toFloatArray())
            }
            activeSpeechBuffer.clear()
            currentVad.reset()
        }

        var finalizedText: String? = null
        if (collectedSegments.isNotEmpty()) {
            val combined = if (collectedSegments.size == 1) {
                collectedSegments[0]
            } else {
                AudioResampler.concatFloatChunks(collectedSegments)
            }
            _livePartialTranscript.value = "Transcribing speech..."
            finalizedText = decodeWhisperSegment(currentRecognizer, combined)
            _livePartialTranscript.value = ""
        } else if (!speechDetected && _livePartialTranscript.value.isNotEmpty()) {
            _livePartialTranscript.value = ""
        }

        return CallerAudioResult(
            partialTranscript = _livePartialTranscript.value,
            finalizedUtterance = finalizedText,
            speechDetected = speechDetected,
            bargeInTriggered = bargeInNow
        )
    }

    fun resetAudioBuffers() {
        vadScratchBuffer.clear()
        activeSpeechBuffer.clear()
        runCatching { vad?.reset() }
        _livePartialTranscript.value = ""
    }

    private fun decodeWhisperSegment(recognizer: OfflineRecognizer, samples: FloatArray): String? {
        if (samples.size < AppConstants.AI_SAMPLE_RATE / 5) return null
        return synchronized(sttLock) {
            try {
                val text = recognizer.createStream().let { stream ->
                    try {
                        stream.acceptWaveform(samples, AppConstants.AI_SAMPLE_RATE)
                        recognizer.decode(stream)
                        recognizer.getResult(stream).text
                    } finally {
                        stream.release()
                    }
                }
                cleanWhisperOutput(text)
            } catch (t: Throwable) {
                t.printStackTrace()
                null
            }
        }
    }

    private fun cleanWhisperOutput(raw: String): String? {
        val cleaned = raw
            .replace(Regex("\\[.*?\\]|\\(.*?\\)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return cleaned.takeIf { it.length >= 2 }
    }

    /**
     * Generates a natural, non-scripted Hinglish conversational reply (Devanagari Hindi + natural English)
     * with caller contact context and full multi-turn history.
     */
    fun streamReplySentences(
        callerUtterance: String,
        history: List<ChatTurn>,
        ownerName: String,
        savedContactName: String? = null
    ): Flow<String> = flow {
        val model = llamaModel ?: return@flow
        _engineState.value = AiEngineState.PROCESSING
        bargeInTriggered.set(false)

        val resolvedOwner = ownerName.ifBlank { AppConstants.DEFAULT_OWNER_NAME }
        val identityInstruction = if (!savedContactName.isNullOrBlank()) {
            "Caller Identity: $savedContactName (Already saved in $resolvedOwner's phone contacts — DO NOT ask for their name; address them naturally by name or relation)."
        } else {
            "Caller Identity: Unknown number (Not saved in contacts — naturally find out who is calling if they haven't mentioned their name)."
        }

        val systemPrompt = buildString {
            append("/no_think\n")
            append("You are $resolvedOwner's smart, helpful personal call assistant answering their phone while $resolvedOwner is busy/unavailable.\n")
            append("$identityInstruction\n")
            append("Language style: Speak in natural everyday Hindi/Hinglish (code-mixed Indian conversational tone). ")
            append("Write Hindi words in clear Devanagari script (e.g., हाँ, बताइए, अभी, ठीक है, बोलिए) so the Hindi voice synthesizer reads them accurately, while keeping common English words (like lecture, call, msg, urgent, meeting, college, office) natural.\n")
            append("Behavior: Follow whatever the caller says naturally, respond contextually to their questions, clarify only what is genuinely unclear, never follow a rigid checklist, never repeat things already discussed, and politely wrap up once you have their message. ")
            append("Keep every reply crisp (1 to 2 short spoken sentences max). No markdown, bullet points, or emojis.")
        }

        val conversationPrompt = buildString {
            history.takeLast(8).forEach { turn ->
                append(turn.speaker)
                append(": ")
                append(turn.text)
                append("\n")
            }
            val alreadyIncluded = history.lastOrNull()?.let {
                it.speaker.equals("Caller", ignoreCase = true) && it.text == callerUtterance
            } == true
            if (!alreadyIncluded) {
                append("Caller: ")
                append(callerUtterance)
                append("\n")
            }
            append("Assistant:")
        }

        val rawText = inferenceMutex.withLock {
            Llama.complete(
                model = model,
                prompt = conversationPrompt,
                systemPrompt = systemPrompt,
                maxTokens = 60
            ).text
        }

        val cleaned = stripThinkBlocks(rawText).trim()
        if (cleaned.isEmpty()) {
            emit("जी, बताइए क्या काम था? मैं $resolvedOwner को आपका message दे दूँगा।")
            return@flow
        }

        for (sentence in splitIntoSentences(cleaned)) {
            if (bargeInTriggered.get()) break
            emit(sentence)
        }
    }.flowOn(Dispatchers.Default)

    /**
     * Synthesizes a single sentence via Piper VITS Hindi (22050 Hz) into the outbound PCM ring buffer
     * and resamples cleanly to targetSampleRate (8/16 kHz SIP or 22050 Hz Sandbox).
     */
    suspend fun synthesizeSentence(
        sentence: String,
        targetSampleRate: Int = 22050
    ): Pair<FloatArray, Int>? = withContext(Dispatchers.Default) {
        val currentTts = tts ?: return@withContext null
        if (sentence.isBlank()) return@withContext null

        bargeInTriggered.set(false)
        isSpeakingTts.set(true)
        val collectedChunks = mutableListOf<FloatArray>()

        try {
            val ttsNativeRate = currentTts.sampleRate()
            val generated = currentTts.generateWithCallback(
                text = sentence,
                sid = 0,
                speed = 1.0f
            ) { chunk ->
                if (bargeInTriggered.get()) {
                    0
                } else {
                    val resampled = if (ttsNativeRate != targetSampleRate) {
                        AudioResampler.resample(chunk, ttsNativeRate, targetSampleRate)
                    } else {
                        chunk
                    }
                    outboundRingBuffer.write(resampled)
                    collectedChunks.add(resampled)
                    1
                }
            }

            if (bargeInTriggered.get()) {
                outboundRingBuffer.clear()
                return@withContext null
            }

            val fullAudio = if (collectedChunks.isNotEmpty()) {
                AudioResampler.concatFloatChunks(collectedChunks)
            } else {
                val nativeRate = generated.sampleRate
                if (nativeRate != targetSampleRate) {
                    AudioResampler.resample(generated.samples, nativeRate, targetSampleRate)
                } else {
                    generated.samples
                }
            }
            fullAudio to targetSampleRate
        } catch (t: Throwable) {
            t.printStackTrace()
            _lastLoadError.value = "TTS failed: ${t::class.java.simpleName}: ${t.message}"
            diagnostics?.recordCrash("VoiceAgentEngine.synthesizeSentence", t)
            null
        } finally {
            isSpeakingTts.set(false)
        }
    }

    /**
     * Extracts structured post-call metadata (callerName, urgency, summary) from the transcript,
     * preserving savedContactName when available from Android Contacts.
     */
    suspend fun generatePostCallSummary(
        transcript: List<ChatTurn>,
        savedContactName: String? = null
    ): PostCallSummary = withContext(Dispatchers.Default) {
        if (transcript.isEmpty()) {
            return@withContext PostCallSummary(
                callerName = savedContactName ?: "Unknown Caller",
                urgency = "NORMAL",
                summary = "Caller connected but hung up before leaving a message."
            )
        }

        val model = llamaModel
        if (model == null || !model.isLoaded) {
            return@withContext fallbackSummaryFromTranscript(transcript, savedContactName)
        }

        val formattedTranscript = transcript.joinToString("\n") { "${it.speaker}: ${it.text}" }
        val contactHint = if (!savedContactName.isNullOrBlank()) {
            "Known Contact Name: $savedContactName\n"
        } else ""

        val systemPrompt =
            "/no_think\nExtract call screening metadata and return ONLY valid JSON with keys: callerName, urgency (URGENT, NORMAL, or SPAM), summary (concise 1-2 sentence English/Hinglish summary)."
        val prompt =
            "${contactHint}Analyze this call transcript and return ONLY JSON:\n$formattedTranscript"

        return@withContext try {
            val raw = inferenceMutex.withLock {
                Llama.complete(
                    model = model,
                    prompt = prompt,
                    systemPrompt = systemPrompt,
                    maxTokens = 120
                ).text
            }
            val cleaned = stripThinkBlocks(raw)
            val startIdx = cleaned.indexOf('{')
            val endIdx = cleaned.lastIndexOf('}')
            if (startIdx >= 0 && endIdx > startIdx) {
                val jsonStr = cleaned.substring(startIdx, endIdx + 1)
                val parsed = jsonParser.decodeFromString<PostCallSummary>(jsonStr)
                val resolvedName = when {
                    !savedContactName.isNullOrBlank() -> savedContactName
                    parsed.callerName.isNotBlank() -> parsed.callerName
                    else -> "Unknown Caller"
                }
                parsed.copy(
                    callerName = resolvedName,
                    urgency = normalizeUrgency(parsed.urgency),
                    summary = parsed.summary.ifBlank {
                        fallbackSummaryFromTranscript(transcript, savedContactName).summary
                    }
                )
            } else {
                fallbackSummaryFromTranscript(transcript, savedContactName)
            }
        } catch (_: Exception) {
            fallbackSummaryFromTranscript(transcript, savedContactName)
        }
    }

    /**
     * Immediately frees all native LLM, STT, VAD, and TTS allocations so active AI RAM returns to 0 MB.
     */
    suspend fun unloadModels() = lifecycleMutex.withLock {
        _engineState.value = AiEngineState.UNLOADING
        withContext(Dispatchers.IO) {
            releaseAllInternal()
        }
        System.gc()
        _engineState.value = AiEngineState.DORMANT
    }

    private fun releaseAllInternal() {
        isSpeakingTts.set(false)
        bargeInTriggered.set(false)
        outboundRingBuffer.clear()
        vadScratchBuffer.clear()
        activeSpeechBuffer.clear()
        _livePartialTranscript.value = ""

        runCatching { offlineRecognizer?.release() }
        offlineRecognizer = null

        runCatching { vad?.release() }
        vad = null

        runCatching { tts?.release() }
        tts = null

        llamaModel?.let { model ->
            runCatching { Llama.releaseModel(model) }
        }
        llamaModel = null
        loadedPeakNativeDeltaMb = 0L
    }

    private fun stripThinkBlocks(text: String): String {
        return text
            .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<think>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun splitIntoSentences(text: String): List<String> {
        // Split on English punctuation (.!?) or Devanagari danda (।)
        val rawParts = text.split(Regex("(?<=[.!?।])\\s+"))
        return rawParts.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun normalizeUrgency(raw: String): String {
        val upper = raw.uppercase()
        return when {
            "URGENT" in upper || "HIGH" in upper -> "URGENT"
            "SPAM" in upper || "SCAM" in upper || "TELEMARKETING" in upper -> "SPAM"
            else -> "NORMAL"
        }
    }

    private fun fallbackSummaryFromTranscript(
        transcript: List<ChatTurn>,
        savedContactName: String?
    ): PostCallSummary {
        val callerLines = transcript.filter { it.speaker.equals("Caller", ignoreCase = true) }
            .joinToString(" ") { it.text }
            .trim()
        val urgentKeywords = listOf("urgent", "emergency", "hospital", "doctor", "immediately", "asap", "ज़रूरी", "इमरजेंसी")
        val spamKeywords = listOf("warranty", "loan", "credit card", "offer", "prize", "promotion")
        val lower = callerLines.lowercase()
        val urgency = when {
            urgentKeywords.any { it in lower } -> "URGENT"
            spamKeywords.any { it in lower } -> "SPAM"
            else -> "NORMAL"
        }
        return PostCallSummary(
            callerName = savedContactName ?: "Unknown Caller",
            urgency = urgency,
            summary = callerLines.ifBlank { "Screened call completed with no caller speech." }.take(220)
        )
    }

    companion object {
        private const val MAX_SPEECH_SAMPLES = AppConstants.AI_SAMPLE_RATE * 12
    }
}
