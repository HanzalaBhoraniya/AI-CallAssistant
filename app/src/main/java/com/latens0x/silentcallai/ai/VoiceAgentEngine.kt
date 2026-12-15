package com.latens0x.silentcallai.ai

import android.os.Debug
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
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
    READY("Warm & Ready"),
    PROCESSING("Active Call Screening"),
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
    private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

    private var llamaModel: LlamaModel? = null
    private var vad: Vad? = null
    private var recognizer: OnlineRecognizer? = null
    private var recognizerStream: OnlineStream? = null
    private var tts: OfflineTts? = null

    private var baselineNativePssMb: Long = 0L
    private var loadedPeakNativeDeltaMb: Long = 0L

    private val vadScratchBuffer = ArrayList<Float>(1024)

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
        llamaModel?.isLoaded == true && vad != null && recognizer != null && tts != null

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
     * Loads Qwen3-1.7B, Zipformer STT, Silero VAD, and Kokoro-82M into RAM on demand.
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
                if (sttPaths == null) add("Zipformer STT")
                if (ttsPaths == null) add("Kokoro TTS")
            }.joinToString(", ")
            _lastLoadError.value = "Missing or incomplete model files: $missing"
            _engineState.value = AiEngineState.DORMANT
            return@withLock false
        }

        _engineState.value = AiEngineState.WARMING_UP
        val pssBefore = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        baselineNativePssMb = pssBefore.nativePss.toLong() / 1024L
        diagnostics?.startPreWarmTrace("Starting preWarm")

        return@withLock withContext(Dispatchers.IO) {
            try {
                // 1. Qwen3-1.7B-Instruct Q4_K_M via llama.cpp (contextSize=1024 saves ~150MB RAM on 6GB device)
                _preWarmStepText.value = "[1/4] Loading Qwen3-1.7B LLM..."
                diagnostics?.appendPreWarmStep("[1/4] Loading Qwen3-1.7B (ctx=1024, threads=2)")
                llamaModel = Llama.loadModel(
                    modelPath = llmFile.absolutePath,
                    config = LlamaConfig(
                        contextSize = 1024,
                        threads = 2,
                        gpuLayers = 0,
                        temperature = 0.7f,
                        topP = 0.8f,
                        topK = 20
                    )
                )

                // 2. Kokoro-82M Neural TTS (numThreads=1 reduces ORT arena RAM)
                _preWarmStepText.value = "[2/4] Loading Kokoro-82M TTS..."
                diagnostics?.appendPreWarmStep("[2/4] Loading Kokoro TTS (threads=1)")
                tts = OfflineTts(
                    assetManager = null,
                    config = OfflineTtsConfig(
                        model = OfflineTtsModelConfig(
                            kokoro = OfflineTtsKokoroModelConfig(
                                model = ttsPaths.modelPath,
                                voices = ttsPaths.voicesPath,
                                tokens = ttsPaths.tokensPath,
                                dataDir = ttsPaths.dataDirPath,
                                lengthScale = 1.0f
                            ),
                            numThreads = 1,
                            debug = false,
                            provider = "cpu"
                        ),
                        maxNumSentences = 1
                    )
                )

                // 3. Sherpa-ONNX Streaming Zipformer STT
                _preWarmStepText.value = "[3/4] Loading Zipformer STT..."
                diagnostics?.appendPreWarmStep("[3/4] Loading Zipformer STT (threads=1)")
                val onlineRecognizer = OnlineRecognizer(
                    assetManager = null,
                    config = OnlineRecognizerConfig(
                        featConfig = FeatureConfig(
                            sampleRate = AppConstants.AI_SAMPLE_RATE,
                            featureDim = 80
                        ),
                        modelConfig = OnlineModelConfig(
                            transducer = OnlineTransducerModelConfig(
                                encoder = sttPaths.encoderPath,
                                decoder = sttPaths.decoderPath,
                                joiner = sttPaths.joinerPath
                            ),
                            tokens = sttPaths.tokensPath,
                            numThreads = 1,
                            provider = "cpu",
                            modelType = "zipformer"
                        ),
                        enableEndpoint = true,
                        decodingMethod = "greedy_search"
                    )
                )
                recognizer = onlineRecognizer
                recognizerStream = onlineRecognizer.createStream()

                // 4. Silero VAD (16 kHz, windowSize = 512)
                _preWarmStepText.value = "[4/4] Loading Silero VAD..."
                diagnostics?.appendPreWarmStep("[4/4] Loading Silero VAD")
                vad = Vad(
                    assetManager = null,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = vadFile.absolutePath,
                            threshold = 0.5f,
                            minSilenceDuration = 0.5f,
                            minSpeechDuration = 0.25f,
                            windowSize = AppConstants.VAD_WINDOW_SAMPLES,
                            maxSpeechDuration = 20.0f
                        ),
                        sampleRate = AppConstants.AI_SAMPLE_RATE,
                        numThreads = 1,
                        provider = "cpu",
                        debug = false
                    )
                )

                _livePartialTranscript.value = ""
                vadScratchBuffer.clear()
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
     * Feeds caller PCM audio into Silero VAD + Zipformer streaming STT.
     * Triggers an immediate barge-in interrupt if the caller speaks over active TTS playback.
     */
    fun processCallerAudioChunk(
        samples: FloatArray,
        sampleRate: Int = AppConstants.AI_SAMPLE_RATE
    ): CallerAudioResult {
        val currentVad = vad
        val currentRecognizer = recognizer
        val currentStream = recognizerStream

        if (currentVad == null || currentRecognizer == null || currentStream == null || samples.isEmpty()) {
            return CallerAudioResult("", null, speechDetected = false, bargeInTriggered = false)
        }

        _engineState.value = AiEngineState.PROCESSING
        val samples16k = if (sampleRate != AppConstants.AI_SAMPLE_RATE) {
            AudioResampler.resample(samples, sampleRate, AppConstants.AI_SAMPLE_RATE)
        } else {
            samples
        }

        // Feed exact 512-sample windows to Silero VAD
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

        // Barge-in detection while TTS is speaking
        if (speechDetected && isSpeakingTts.get()) {
            if (bargeInTriggered.compareAndSet(false, true)) {
                bargeInNow = true
                outboundRingBuffer.clear()
                isSpeakingTts.set(false)
                onBargeInListener?.invoke()
            }
        }

        // Drain completed VAD segments
        while (!currentVad.empty()) {
            currentVad.front()
            currentVad.pop()
        }

        // Stream 16 kHz audio into Zipformer STT
        currentStream.acceptWaveform(samples16k, AppConstants.AI_SAMPLE_RATE)
        while (currentRecognizer.isReady(currentStream)) {
            currentRecognizer.decode(currentStream)
        }

        val partial = currentRecognizer.getResult(currentStream).text.trim()
        _livePartialTranscript.value = partial

        var finalized: String? = null
        if (currentRecognizer.isEndpoint(currentStream)) {
            if (partial.isNotBlank()) {
                finalized = partial
            }
            currentRecognizer.reset(currentStream)
            _livePartialTranscript.value = ""
        }

        return CallerAudioResult(
            partialTranscript = partial,
            finalizedUtterance = finalized,
            speechDetected = speechDetected,
            bargeInTriggered = bargeInNow
        )
    }

    fun resetStreamingTranscript() {
        val rec = recognizer ?: return
        val stream = recognizerStream ?: return
        rec.reset(stream)
        _livePartialTranscript.value = ""
    }

    /**
     * Generates a concise 1-2 sentence reply using Qwen3 (/no_think, maxTokens=45)
     * and streams each completed sentence directly to Kokoro TTS.
     */
    fun streamReplySentences(
        callerUtterance: String,
        history: List<ChatTurn>,
        ownerName: String
    ): Flow<String> = flow {
        val model = llamaModel ?: return@flow
        _engineState.value = AiEngineState.PROCESSING
        bargeInTriggered.set(false)

        val systemPrompt = buildString {
            append("/no_think\n")
            append("You are SilentCall AI, a polite and concise private phone assistant screening an incoming call for ")
            append(ownerName.ifBlank { AppConstants.DEFAULT_OWNER_NAME })
            append(". Keep every reply under 2 short spoken sentences. ")
            append("Ask for the caller's name, purpose, and urgency if not yet known. ")
            append("Never use markdown, bullet points, or emojis.")
        }

        val conversationPrompt = buildString {
            history.takeLast(6).forEach { turn ->
                append(turn.speaker)
                append(": ")
                append(turn.text)
                append("\n")
            }
            append("Caller: ")
            append(callerUtterance)
            append("\nAssistant:")
        }

        val rawText = inferenceMutex.withLock {
            Llama.complete(
                model = model,
                prompt = conversationPrompt,
                systemPrompt = systemPrompt,
                maxTokens = 45
            ).text
        }

        val cleaned = stripThinkBlocks(rawText).trim()
        if (cleaned.isEmpty()) {
            emit("Could you please share your name and what you are calling about?")
            return@flow
        }

        for (sentence in splitIntoSentences(cleaned)) {
            if (bargeInTriggered.get()) break
            emit(sentence)
        }
    }.flowOn(Dispatchers.Default)

    /**
     * Synthesizes a single sentence via Kokoro-82M into the outbound PCM ring buffer
     * and returns the generated audio at Kokoro's native sample rate (24 kHz).
     */
    suspend fun synthesizeSentence(
        sentence: String,
        targetSampleRate: Int = 24000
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
                    0 // Abort synthesis immediately on caller barge-in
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
     * Runs one structured extraction pass over the completed transcript to classify caller,
     * urgency (URGENT | NORMAL | SPAM), and a concise summary for Room & lock-screen notifications.
     */
    suspend fun generatePostCallSummary(transcript: List<ChatTurn>): PostCallSummary =
        withContext(Dispatchers.Default) {
            if (transcript.isEmpty()) {
                return@withContext PostCallSummary(
                    callerName = "Unknown Caller",
                    urgency = "NORMAL",
                    summary = "Caller connected but hung up before leaving a message."
                )
            }

            val model = llamaModel
            if (model == null || !model.isLoaded) {
                return@withContext fallbackSummaryFromTranscript(transcript)
            }

            val formattedTranscript = transcript.joinToString("\n") { "${it.speaker}: ${it.text}" }
            val systemPrompt =
                "/no_think\nExtract call screening metadata and return ONLY valid JSON with keys: callerName, urgency (one of URGENT, NORMAL, SPAM), summary."
            val prompt =
                "Analyze this call transcript and return ONLY JSON:\n$formattedTranscript"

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
                    parsed.copy(
                        callerName = parsed.callerName.ifBlank { "Unknown Caller" },
                        urgency = normalizeUrgency(parsed.urgency),
                        summary = parsed.summary.ifBlank { fallbackSummaryFromTranscript(transcript).summary }
                    )
                } else {
                    fallbackSummaryFromTranscript(transcript)
                }
            } catch (_: Exception) {
                fallbackSummaryFromTranscript(transcript)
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
        _livePartialTranscript.value = ""

        runCatching { recognizerStream?.release() }
        recognizerStream = null

        runCatching { recognizer?.release() }
        recognizer = null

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
        val rawParts = text.split(Regex("(?<=[.!?])\\s+"))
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

    private fun fallbackSummaryFromTranscript(transcript: List<ChatTurn>): PostCallSummary {
        val callerLines = transcript.filter { it.speaker.equals("Caller", ignoreCase = true) }
            .joinToString(" ") { it.text }
            .trim()
        val urgentKeywords = listOf("urgent", "emergency", "hospital", "doctor", "immediately", "asap")
        val spamKeywords = listOf("warranty", "loan", "credit card", "offer", "prize", "promotion")
        val lower = callerLines.lowercase()
        val urgency = when {
            urgentKeywords.any { it in lower } -> "URGENT"
            spamKeywords.any { it in lower } -> "SPAM"
            else -> "NORMAL"
        }
        return PostCallSummary(
            callerName = "Unknown Caller",
            urgency = urgency,
            summary = callerLines.ifBlank { "Screened call completed with no caller speech." }.take(220)
        )
    }
}
