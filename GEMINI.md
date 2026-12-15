# SilentCall AI (`com.latens0x.silentcallai`)

## 1. Product Vision & Problem Statement
"SilentCall AI" is a native, 100% local on-device AI call assistant Android application built for an **unrooted POCO M6 5G** (MediaTek Dimensity 6100+, 6 GB RAM, 128 GB internal storage, `arm64-v8a`, Android 14/15 HyperOS, `minSdk 29`, `targetSdk 35`).

- **Core Problem Solved:** When the phone is silenced inside a bag during lectures or meetings, incoming calls go unanswered. Right before the carrier drops the unanswered call (~20 seconds), carrier Conditional Call Forwarding (`*61*`) routes the call to a virtual DID mapped to a headless SIP client in our app.
- SilentCall AI holds a natural, autonomous voice conversation with the caller **completely silently** (zero speaker or microphone output), extracts caller intent and urgency, and posts an actionable summary card on the lock screen.

### Non-Negotiable Constraints
1. **Zero Root & Zero Factory Reset:** Runs on a standard locked-bootloader device.
2. **Zero Audio Leak:** Audio never touches hardware speakers or microphones; all audio routing is internal PCM buffer streaming over SIP.
3. **Strict On-Demand RAM Lifecycle:**
   - Idle footprint: ~40–60 MB (0 MB active AI RAM; models stay dormant on disk).
   - Pre-warming at SIM Ring (0s): `TelephonyCallback` catches `CALL_STATE_RINGING` and asynchronous `mmap` pre-warming loads models in ~2–3s.
   - Early Abort: If user answers or caller hangs up before 20s forwarding, unload models immediately.
   - Active Peak: ~1.35 GB RAM during active voice conversation.
   - Post-Call Teardown: Immediate native memory release (`llama_free()`, ONNX `.release()`), logging to Room DB, and posting lock-screen notification. Active RAM drops back to ~40–60 MB.

---

## 2. System Architecture

```text
Incoming Cellular Call (SIM)
        │
        ├─ [0s] TelephonyCallback -> CALL_STATE_RINGING -> Asynchronously pre-warm AI models into RAM (mmap)
        │       (If answered or hung up before 20s -> Cancel & unload)
        │
        ▼
   [~20s Unanswered]
        │
   Carrier Conditional Call Forwarding (*61*)
        │
        ▼
   Virtual DID -> SIP Trunk
        │
        ▼
   Headless Android ForegroundService (SIP Client: Liblinphone / PJSIP)
   [Virtual Audio Device: Raw PCM Memory Buffers, Zero Hardware Audio Leak]
        │
        ├── Inbound PCM (16 kHz) ──► Silero VAD (Interruption / Barge-In)
        │                                 │
        │                                 ▼
        │                            Sherpa-ONNX Zipformer STT
        │                                 │
        │                                 ▼ (Streaming Text)
        │                            llama.cpp (Qwen3-1.7B-Instruct Q4_K_M)
        │                            - /no_think, max_tokens=45
        │                            - 2 threads (Cortex-A76 performance cores)
        │                                 │
        │                                 ▼ (Sentence-by-sentence stream)
        │                            Kokoro-82M ONNX TTS
        │                                 │
        └── Outbound PCM (16/8 kHz) ◄─────┘
        │
   Call Terminated (Hangup)
        │
        ├─ Background 1-pass LLM summary (Caller, Urgency, Purpose)
        ├─ Room SQLite database persistence
        ├─ NotificationCompat.BigTextStyle with "Call Back" action
        └─ Complete memory release (llama_free, ONNX release) -> Drops to ~40-60 MB
```

---

## 3. Package & Directory Structure

```text
AI-CallAssistant/
├── .github/
│   └── workflows/
│       └── build-apk.yml               # GitHub Actions headless APK builder
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro
│   └── src/
│       └── main/
│           ├── AndroidManifest.xml
│           ├── cpp/                    # JNI bindings for llama.cpp / audio routing
│           │   ├── CMakeLists.txt
│           │   └── ...
│           ├── java/com/latens0x/silentcallai/
│           │   ├── core/               # App state, DI, constants
│           │   │   ├── SilentCallApplication.kt
│           │   │   └── AppConstants.kt
│           │   ├── telemetry/          # Live RAM / CPU telemetry & MemoryInfo tracker
│           │   │   ├── MemoryMonitor.kt
│           │   │   └── TelemetryState.kt
│           │   ├── models/             # Milestone 1: HuggingFace model manager & downloader
│           │   │   ├── ModelManager.kt
│           │   │   └── ModelMetadata.kt
│           │   ├── ai/                 # Milestone 2: On-device streaming voice AI pipeline
│           │   │   ├── VoiceAgentEngine.kt
│           │   │   ├── vad/SileroVad.kt
│           │   │   ├── stt/SherpaSttEngine.kt
│           │   │   ├── llm/LlamaCppBridge.kt
│           │   │   ├── tts/KokoroTtsEngine.kt
│           │   │   └── audio/AudioResampler.kt
│           │   ├── sip/                # Milestone 3: Headless SIP foreground service
│           │   │   ├── SipCallService.kt
│           │   │   ├── SipAudioBridge.kt
│           │   │   └── SipConfig.kt
│           │   ├── telephony/          # Milestone 4: TelephonyCallback ring pre-warmer
│           │   │   └── CallRingReceiver.kt
│           │   ├── data/               # Milestone 4: Room SQLite database for transcripts
│           │   │   ├── AppDatabase.kt
│           │   │   ├── CallLogDao.kt
│           │   │   └── CallLogEntity.kt
│           │   ├── notifications/      # Post-call BigTextStyle summary notification
│           │   │   └── CallNotificationManager.kt
│           │   └── ui/                 # Jetpack Compose UI
│           │       ├── MainActivity.kt
│           │       ├── theme/
│           │       │   ├── Color.kt
│           │       │   ├── Theme.kt
│           │       │   └── Type.kt
│           │       ├── components/     # TelemetryCard, StatusPill, ActionButtons
│           │       │   ├── TelemetryCard.kt
│           │       │   └── StatusIndicator.kt
│           │       └── screens/        # DashboardScreen
│           │           └── DashboardScreen.kt
│           └── res/                    # Drawables, mipmaps, strings, colors
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/
│   └── wrapper/
│       ├── gradle-wrapper.properties
│       └── gradle-wrapper.jar
├── gradlew
├── gradlew.bat
└── gradle.properties
```

---

## 4. Phased Build Roadmap

- **Milestone 0 (Complete & Functional Skeleton):**
  - Clean Android Kotlin + Jetpack Compose skeleton targeting `arm64-v8a` (`minSdk 29`, `targetSdk 35`).
  - Live RAM telemetry card querying `ActivityManager.MemoryInfo` and `Runtime`/`Debug.MemoryInfo` (Device total, available, used RAM %, app native/JVM PSS).
  - High-priority expandable `NotificationCompat.BigTextStyle` notification test button with one-tap `Call Back` (`Intent.ACTION_DIAL`) and full Android 13+ (`POST_NOTIFICATIONS`) permission handling.
  - Complete `.github/workflows/build-apk.yml` CI pipeline.
  - Zero placeholders or dummy stubs.

- **Milestone 1 (Model Manager & Storage Engine):**
  - First-run background model downloader and integrity validator (SHA256).
  - Hugging Face model pull into `context.filesDir/models/` for `Qwen3-1.7B-Instruct-Q4_K_M.gguf`, `Sherpa-ONNX` Zipformer streaming models, `Silero VAD`, and `Kokoro-82M ONNX`.
  - Pause, resume, and disk space pre-allocation checks (protecting the 128 GB internal flash).

- **Milestone 2 (Offline Voice AI Pipeline & Memory Lifecycle):**
  - C++ / JNI integration of `llama.cpp` (`arm64-v8a`, NEON optimizations).
  - Sentence-by-sentence streaming into `Kokoro-82M` ONNX.
  - `Sherpa-ONNX` 16 kHz streaming STT + `Silero VAD` barge-in interruption.
  - Rigorous `load()` and `unload()` native memory testing, ensuring active model RAM returns to 0 MB.

- **Milestone 3 (Silent SIP Audio Bridge & Foreground Service):**
  - Headless Android `ForegroundService` with `phoneCall|microphone` type.
  - Liblinphone/PJSIP integration configured with in-memory virtual audio devices (zero audio leak).
  - Bidirectional PCM buffer streaming with real-time resampling between SIP RTP and AI models.

- **Milestone 4 (Full End-to-End System Integration):**
  - `TelephonyCallback` SIM ring detection (0s ring pre-warmer, 20s abort/handoff).
  - Room database call history and structured metadata extraction (Caller, Urgency, Purpose, Action Items).
  - HyperOS battery optimization bypass / auto-start guidance for long-term background reliability.
  - End-to-end integration with carrier conditional call forwarding (`*61*`).
