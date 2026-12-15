package com.latens0x.silentcallai.models

enum class ModelId(
    val displayName: String,
    val subtitle: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val isTarBz2Archive: Boolean,
    val relativeFolder: String,
    val primaryFilename: String
) {
    QWEN3_LLM(
        displayName = "Qwen3-1.7B-Instruct (Q4_K_M)",
        subtitle = "On-device reasoning & conversational brain via llama.cpp (2 threads)",
        downloadUrl = "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf",
        expectedSizeBytes = 1_107_409_472L,
        isTarBz2Archive = false,
        relativeFolder = "qwen3",
        primaryFilename = "Qwen3-1.7B-Q4_K_M.gguf"
    ),
    ZIPFORMER_STT(
        displayName = "Sherpa-ONNX Zipformer EN (20M)",
        subtitle = "16 kHz streaming speech-to-text transducer (int8 quantized)",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17.tar.bz2",
        expectedSizeBytes = 127_887_156L,
        isTarBz2Archive = true,
        relativeFolder = "stt",
        primaryFilename = "encoder-epoch-99-avg-1.int8.onnx"
    ),
    SILERO_VAD(
        displayName = "Silero VAD v4/v5",
        subtitle = "Ultra-light voice activity detector & barge-in interrupt",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
        expectedSizeBytes = 643_854L,
        isTarBz2Archive = false,
        relativeFolder = "vad",
        primaryFilename = "silero_vad.onnx"
    ),
    KOKORO_TTS(
        displayName = "Kokoro-82M English TTS (v0.19)",
        subtitle = "24 kHz neural voice synthesis with eSpeak-NG phonemizer",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-en-v0_19.tar.bz2",
        expectedSizeBytes = 319_625_534L,
        isTarBz2Archive = true,
        relativeFolder = "tts",
        primaryFilename = "model.onnx"
    )
}

enum class ModelStatus {
    MISSING,
    DOWNLOADING,
    EXTRACTING,
    VERIFYING,
    READY,
    FAILED
}

data class ModelState(
    val id: ModelId,
    val status: ModelStatus = ModelStatus.MISSING,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = id.expectedSizeBytes,
    val progress: Float = 0f,
    val diskSizeMb: Float = 0f,
    val sha256Short: String? = null,
    val errorMessage: String? = null
)

data class SttModelPaths(
    val encoderPath: String,
    val decoderPath: String,
    val joinerPath: String,
    val tokensPath: String
)

data class TtsModelPaths(
    val modelPath: String,
    val voicesPath: String,
    val tokensPath: String,
    val dataDirPath: String
)
