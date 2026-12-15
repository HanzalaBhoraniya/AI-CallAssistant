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
    WARMING_UP("Warming AI..."),
    READY("Listening (Speak Now)"),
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
    private val preSpeechRingBuffer = PcmRingBuffer(PRE_SPEECH_BUFFER_SAMPLES)
    private val activeSpeechBuffer = ArrayList<Float>(AppConstants.AI_SAMPLE_RATE * 12)
    private var wasSpeechActive = false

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
     * Loads Qwen3-1.7B, Piper VITS Hindi TTS, Whisper Tiny STT, and Silero VAD into RAM on demand.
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
                if (sttPaths == null) add("Whisper Tiny STT")
                if (ttsPaths == null) add("Piper Hindi TTS")
            }.joinToString(", ")
            _lastLoadError.value = "Missing or incomplete model files: $missing"
            _engineState.value = AiEngineState.DORMANT
            return@withLock false
        }

        _engineState.value = AiEngineState.WARMING_UP
        val pssBefore = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        baselineNativePssMb = pssBefore.nativePss.toLong() / 1024L
        diagnostics?.startPreWarmTrace("Starting preWarm (Whisper-Tiny+Piper+Qwen3)")

        return@withLock withContext(Dispatchers.IO) {
            try {
                // 1. Qwen3-1.7B-Instruct Q4_K_M (2 threads for Cortex-A76 cores, ctx=1024)
                _preWarmStepText.value = "[1/4] Warming Qwen3-1.7B LLM..."
                diagnostics?.appendPreWarmStep("[1/4] Loading Qwen3-1.7B (ctx=1024, threads=2)")
                llamaModel = Llama.loadModel(
                    modelPath = llmFile.absolutePath,
                    config = LlamaConfig(
                        contextSize = 1024,
                        threads = 2,
                        gpuLayers = 0,
                        temperature = 0.5f,
                        topP = 0.8f,
                        topK = 20
                    )
                )

                // 2. Piper VITS Hindi Neural TTS (hi_IN-pratham-medium, ~64 MB)
                _preWarmStepText.value = "[2/4] Warming Piper Hindi TTS..."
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

                // 3. Sherpa-ONNX Whisper Tiny int8 (~42 MB weights, ~0.9s decode)
                _preWarmStepText.value = "[3/4] Warming Whisper Tiny STT..."
                diagnostics?.appendPreWarmStep("[3/4] Loading Whisper Tiny STT (threads=2)")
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

                // 4. Silero VAD (threshold=0.35, minSilence=0.35s, minSpeech=0.15s)
                _preWarmStepText.value = "[4/4] Warming Silero VAD..."
                diagnostics?.appendPreWarmStep("[4/4] Loading Silero VAD (threshold=0.35)")
                vad = Vad(
                    assetManager = null,
                    config = VadModelConfig(
                        sileroVadModelConfig = SileroVadModelConfig(
                            model = vadFile.absolutePath,
                            threshold = 0.35f,
                            minSilenceDuration = 0.35f,
                            minSpeechDuration = 0.15f,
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
                preSpeechRingBuffer.clear()
                activeSpeechBuffer.clear()
                wasSpeechActive = false
                bargeInTriggered.set(false)
                isSpeakingTts.set(false)
                outboundRingBuffer.clear()
                _preWarmStepText.value = "Listening (Speak Now)"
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
     * Streams 16 kHz PCM into Silero VAD with a rolling 320 ms (5120 samples) pre-speech
     * ring buffer so short opening words like "Hello" are never clipped on the first try.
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
            if (!wasSpeechActive) {
                wasSpeechActive = true
                // Prepend 320 ms pre-speech lead-in audio so opening syllables ("Hello") aren't clipped
                val preSpeech = preSpeechRingBuffer.read(PRE_SPEECH_BUFFER_SAMPLES)
                for (s in preSpeech) {
                    activeSpeechBuffer.add(s)
                }
            }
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
        } else if (!wasSpeechActive) {
            // Keep rolling 320 ms window warm before speech onset
            preSpeechRingBuffer.write(samples16k)
        } else {
            // Trailing silence frames inside current segment before VAD commits endpoint
            for (s in samples16k) {
                activeSpeechBuffer.add(s)
            }
        }

        var segmentEnded = false
        while (!currentVad.empty()) {
            currentVad.front()
            currentVad.pop()
            segmentEnded = true
        }

        var finalizedText: String? = null
        if (segmentEnded || (wasSpeechActive && activeSpeechBuffer.size >= MAX_SPEECH_SAMPLES)) {
            if (!segmentEnded) {
                currentVad.flush()
                while (!currentVad.empty()) {
                    currentVad.front()
                    currentVad.pop()
                }
                currentVad.reset()
            }
            val utteranceSamples = activeSpeechBuffer.toFloatArray()
            activeSpeechBuffer.clear()
            preSpeechRingBuffer.clear()
            wasSpeechActive = false

            if (utteranceSamples.size >= MIN_UTTERANCE_SAMPLES) {
                _livePartialTranscript.value = "Transcribing..."
                finalizedText = decodeWhisperSegment(currentRecognizer, utteranceSamples)
            }
            _livePartialTranscript.value = ""
        } else if (!speechDetected && !wasSpeechActive && _livePartialTranscript.value.isNotEmpty()) {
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
        preSpeechRingBuffer.clear()
        activeSpeechBuffer.clear()
        wasSpeechActive = false
        runCatching { vad?.reset() }
        _livePartialTranscript.value = ""
    }

    private fun decodeWhisperSegment(recognizer: OfflineRecognizer, samples: FloatArray): String? {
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
     * Generates a fast, crisp Hinglish Call-Screening Secretary reply (raw spoken text, zero JSON,
     * /no_think prefill, maxTokens = 35) and streams each sentence immediately to Piper TTS.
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
        val isFirstAiReply = history.none { it.speaker.equals("AI", ignoreCase = true) }

        val identityRule = if (!savedContactName.isNullOrBlank()) {
            "Caller is saved in contacts as '$savedContactName'. NEVER ask their name."
        } else {
            "Caller is an unknown number. Ask who is calling and why if unknown."
        }

        val firstTurnRule = if (isFirstAiReply) {
            if (!savedContactName.isNullOrBlank()) {
                "This is your FIRST reply: greet $savedContactName, say $resolvedOwner is busy right now, and ask what message to pass."
            } else {
                "This is your FIRST reply: say you are $resolvedOwner's AI assistant, $resolvedOwner is busy right now, and ask who is calling and why."
            }
        } else {
            "Follow-up turn: acknowledge their message, ask at most 1 brief clarifying question ONLY if time/urgency is unclear, or confirm passing the message to $resolvedOwner and say Dhanyavaad."
        }

        val systemPrompt = buildString {
            append("You are $resolvedOwner's strict personal AI call-screening secretary answering an incoming phone call while $resolvedOwner is busy. ")
            append("NEVER make casual small talk or hangout questions (never ask 'kaise ho', 'kya kar rahe ho', 'kya chal raha hai'). ")
            append("$identityRule $firstTurnRule ")
            append("Reply ONLY with raw spoken Hinglish in 1 to 2 short sentences (max 18 words). ")
            append("Write Hindi words in Devanagari script and keep common English words (busy, call, message, urgent, lecture) in English. No JSON, markdown, or emojis. /no_think")
        }

        val conversationPrompt = buildString {
            history.takeLast(4).forEach { turn ->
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
            append("Assistant: /no_think")
        }

        val rawText = inferenceMutex.withLock {
            Llama.complete(
                model = model,
                prompt = conversationPrompt,
                systemPrompt = systemPrompt,
                maxTokens = 35
            ).text
        }

        val cleaned = stripThinkBlocks(rawText).trim()
        val finalReply = if (cleaned.isEmpty()) {
            if (!savedContactName.isNullOrBlank()) {
                "Hello $savedContactName, मैं $resolvedOwner का AI assistant बोल रहा हूँ। वो अभी busy हैं—बताइए क्या message देना है?"
            } else {
                "Hello, मैं $resolvedOwner का AI assistant बोल रहा हूँ। वो अभी busy हैं—बताइए कौन बोल रहे हैं और क्या काम था?"
            }
        } else {
            cleaned
        }

        for (sentence in splitIntoSentences(finalReply)) {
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
     * Extracts structured post-call metadata (callerName, urgency, summary) after call end
     * so post-call summarization never delays real-time voice replies.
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
            "Extract call screening metadata and return ONLY valid JSON with keys: callerName, urgency (URGENT, NORMAL, or SPAM), summary (concise 1-2 sentence English/Hinglish summary). /no_think"
        val prompt =
            "${contactHint}Analyze this call transcript and return ONLY JSON:\n$formattedTranscript /no_think"

        return@withContext try {
            val raw = inferenceMutex.withLock {
                Llama.complete(
                    model = model,
                    prompt = prompt,
                    systemPrompt = systemPrompt,
                    maxTokens = 100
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
        preSpeechRingBuffer.clear()
        activeSpeechBuffer.clear()
        wasSpeechActive = false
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
            .replace(Regex("</?think>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun splitIntoSentences(text: String): List<String> {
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
        // 320 ms at 16 kHz = 5120 float samples
        private const val PRE_SPEECH_BUFFER_SAMPLES = (AppConstants.AI_SAMPLE_RATE * 320) / 1000
        private const val MAX_SPEECH_SAMPLES = AppConstants.AI_SAMPLE_RATE * 12
        private const val MIN_UTTERANCE_SAMPLES = AppConstants.AI_SAMPLE_RATE / 4
    }
}
