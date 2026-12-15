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
        subtitle = "On-device Hinglish conversational brain via llama.cpp (2 threads)",
        downloadUrl = "https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf",
        expectedSizeBytes = 1_107_409_472L,
        isTarBz2Archive = false,
        relativeFolder = "qwen3",
        primaryFilename = "Qwen3-1.7B-Q4_K_M.gguf"
    ),
    WHISPER_STT(
        displayName = "Whisper Tiny Multilingual (int8)",
        subtitle = "Fast ~0.9s Hindi, English & Hinglish VAD-segmented STT (~111 MB)",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-tiny.tar.bz2",
        expectedSizeBytes = 116_204_861L,
        isTarBz2Archive = true,
        relativeFolder = "whisper-tiny",
        primaryFilename = "tiny-encoder.int8.onnx"
    ),
    SILERO_VAD(
        displayName = "Silero VAD",
        subtitle = "16 kHz utterance segmentation & barge-in detector (~0.6 MB)",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
        expectedSizeBytes = 643_854L,
        isTarBz2Archive = false,
        relativeFolder = "vad",
        primaryFilename = "silero_vad.onnx"
    ),
    PIPER_TTS(
        displayName = "Piper VITS Hindi (Pratham Medium)",
        subtitle = "Hindi / Hinglish neural voice synthesis at 22.05 kHz (~64 MB)",
        downloadUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-hi_IN-pratham-medium.tar.bz2",
        expectedSizeBytes = 67_238_438L,
        isTarBz2Archive = true,
        relativeFolder = "piper-hi",
        primaryFilename = "hi_IN-pratham-medium.onnx"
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
    val tokensPath: String
)

data class TtsModelPaths(
    val modelPath: String,
    val tokensPath: String,
    val dataDirPath: String
)
