package com.latens0x.silentcallai.sip

import android.Manifest
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.content.ContextCompat
import com.latens0x.silentcallai.ai.audio.AudioResampler
import com.latens0x.silentcallai.contacts.ContactLookupHelper
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.core.AssistantSettings
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.core.SipTransportOption
import com.latens0x.silentcallai.data.CallRecordEntity
import com.latens0x.silentcallai.data.ChatTurn
import com.latens0x.silentcallai.notifications.CallNotificationManager
import com.latens0x.silentcallai.telephony.CallContextHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.linphone.core.Account
import org.linphone.core.Call
import org.linphone.core.Core
import org.linphone.core.CoreListenerStub
import org.linphone.core.Factory
import org.linphone.core.RegistrationState
import org.linphone.core.TransportType
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed class SipStatus(val label: String) {
    data object Offline : SipStatus("Offline")
    data class DirectListening(val port: Int = 5060) : SipStatus("Direct-IP :$port")
    data object Connecting : SipStatus("Registering...")
    data object Registered : SipStatus("Registered")
    data class InCall(val caller: String) : SipStatus("In Call: $caller")
    data class Error(val message: String) : SipStatus("Error: $message")
}

data class ActiveSipCallUiState(
    val isActive: Boolean = false,
    val phase: String = "Idle",
    val callerLabel: String = "",
    val callerNumber: String = "",
    val transcript: List<ChatTurn> = emptyList()
)

class SilentSipService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }

    private var linphoneCore: Core? = null
    private var activeCallJob: Job? = null
    private var activeSavedContactName: String? = null
    private var activeResolvedNumber: String = "Unknown"
    private val callFinalized = AtomicBoolean(false)
    private val turnFileCounter = AtomicInteger(0)

    private var inboundWavFile: File? = null
    private val currentTranscript = mutableListOf<ChatTurn>()
    private var callStartTimeMs = 0L

    private val coreListener = object : CoreListenerStub() {
        override fun onAccountRegistrationStateChanged(
            core: Core,
            account: Account,
            state: RegistrationState,
            message: String
        ) {
            when (state) {
                RegistrationState.Ok -> {
                    _sipStatus.value = SipStatus.Registered
                    updateServiceNotification("SIP Registered • Listening Silently")
                }
                RegistrationState.Progress -> {
                    _sipStatus.value = SipStatus.Connecting
                    updateServiceNotification("Registering SIP account...")
                }
                RegistrationState.Failed -> {
                    val reason = message.ifBlank { "Authentication or network error" }
                    _sipStatus.value = SipStatus.Error(reason)
                    updateServiceNotification("SIP Error: $reason")
                }
                RegistrationState.Cleared, RegistrationState.None -> {
                    _sipStatus.value = SipStatus.Offline
                    updateServiceNotification("SIP Disconnected")
                }
                else -> Unit
            }
        }

        override fun onCallStateChanged(
            core: Core,
            call: Call,
            state: Call.State,
            message: String
        ) {
            val fallbackCaller = call.remoteAddress?.username
                ?: call.remoteAddress?.asStringUriOnly()
                ?: "Unknown"

            when (state) {
                Call.State.IncomingReceived -> {
                    handleIncomingSipCall(call, fallbackCaller)
                }
                Call.State.StreamsRunning -> {
                    startSilentAiSession(core, call, fallbackCaller)
                }
                Call.State.End, Call.State.Error, Call.State.Released -> {
                    if (callFinalized.compareAndSet(false, true)) {
                        finalizeCallSession()
                    }
                }
                else -> Unit
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        cleanupCacheAudioFiles()
        startForegroundCompat("Starting Silent SIP Service...")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSipCore()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH_REGISTRATION, ACTION_START, null -> {
                startForegroundCompat("Initializing headless SIP...")
                mainHandler.post { initOrRefreshLinphoneCore() }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeCallJob?.cancel()
        stopSipCore()
        cleanupCacheAudioFiles()
        serviceScope.cancel()
        _sipStatus.value = SipStatus.Offline
        _activeCallState.value = ActiveSipCallUiState()
        _isInCall.set(false)
        super.onDestroy()
    }

    private fun startForegroundCompat(statusText: String) {
        val notification = CallNotificationManager.buildSipServiceNotification(this, statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasMic = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
            }
            try {
                startForeground(AppConstants.SIP_SERVICE_NOTIFICATION_ID, notification, fgsType)
            } catch (_: SecurityException) {
                startForeground(AppConstants.SIP_SERVICE_NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(AppConstants.SIP_SERVICE_NOTIFICATION_ID, notification)
        }
    }

    private fun updateServiceNotification(statusText: String) {
        val notification = CallNotificationManager.buildSipServiceNotification(this, statusText)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.notify(AppConstants.SIP_SERVICE_NOTIFICATION_ID, notification)
    }

    private fun initOrRefreshLinphoneCore() {
        val app = application as SilentCallApplication
        serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()
            mainHandler.post {
                configureLinphoneCoreOnMain(settings)
            }
        }
    }

    private fun configureLinphoneCoreOnMain(settings: AssistantSettings) {
        try {
            val factory = Factory.instance()
            val core = linphoneCore ?: factory.createCore(null, null, applicationContext).also {
                it.setUseFiles(true) // Strict headless mode: zero hardware speaker/earpiece/mic
                it.setNativeRingingEnabled(false)
                it.setRing(null)
                it.setAutoSendRingingEnabled(false)
                it.setPlayFile(null)
                it.setRecordFile(null)
                it.setAutoIterateEnabled(true)
                it.addListener(coreListener)
                linphoneCore = it
            }

            // Always bind UDP and TCP on port 5060 for zero-account Direct-IP SIP INVITEs
            val transports = factory.createTransports().apply {
                udpPort = DIRECT_SIP_PORT
                tcpPort = DIRECT_SIP_PORT
                tlsPort = if (settings.hasValidSipConfig && settings.sipTransport == SipTransportOption.TLS) {
                    5061
                } else {
                    -1
                }
                dtlsPort = -1
            }
            core.transports = transports

            core.clearAccounts()
            core.clearAllAuthInfo()

            if (settings.hasValidSipConfig) {
                val authInfo = factory.createAuthInfo(
                    settings.sipUsername,
                    null,
                    settings.sipPassword,
                    null,
                    null,
                    settings.sipDomain,
                    null
                )
                core.addAuthInfo(authInfo)

                val linphoneTransport = when (settings.sipTransport) {
                    SipTransportOption.UDP -> TransportType.Udp
                    SipTransportOption.TCP -> TransportType.Tcp
                    SipTransportOption.TLS -> TransportType.Tls
                }

                val params = core.createAccountParams().apply {
                    identityAddress = factory.createAddress("sip:${settings.sipUsername}@${settings.sipDomain}")
                    serverAddress = factory.createAddress("sip:${settings.sipDomain}")?.apply {
                        transport = linphoneTransport
                    }
                    isRegisterEnabled = true
                }
                val account = core.createAccount(params)
                core.addAccount(account)
                core.defaultAccount = account

                _sipStatus.value = SipStatus.Connecting
                core.start()
            } else {
                // Zero-account Direct-IP mode on UDP/TCP port 5060
                core.defaultAccount = null
                core.start()
                val boundPort = core.transportsUsed?.udpPort?.takeIf { it > 0 } ?: DIRECT_SIP_PORT
                _sipStatus.value = SipStatus.DirectListening(boundPort)
                updateServiceNotification("Direct-IP SIP Ready (:$boundPort) • Listening Silently")
            }
        } catch (e: Exception) {
            _sipStatus.value = SipStatus.Error(e.message ?: "Linphone init error")
            updateServiceNotification("SIP Init Error: ${e.message}")
        }
    }

    private fun handleIncomingSipCall(call: Call, fallbackCaller: String) {
        callFinalized.set(false)
        _isInCall.set(true)

        activeResolvedNumber = resolveForwardedCallerNumber(call, fallbackCaller)
        activeSavedContactName = ContactLookupHelper.lookupDisplayName(
            applicationContext,
            activeResolvedNumber
        )
        val displayLabel = activeSavedContactName ?: activeResolvedNumber

        _sipStatus.value = SipStatus.InCall(displayLabel)
        _activeCallState.value = ActiveSipCallUiState(
            isActive = true,
            phase = "Answering...",
            callerLabel = displayLabel,
            callerNumber = activeResolvedNumber,
            transcript = emptyList()
        )
        updateServiceNotification("Silent SIP Call: $displayLabel")

        // Ensure AI pre-warming starts immediately if not already warmed by 0s SIM ring
        val app = application as SilentCallApplication
        serviceScope.launch {
            app.voiceAgentEngine.preWarm()
        }

        // Auto-answer immediately with default CallParams
        call.accept()
    }

    private fun startSilentAiSession(core: Core, call: Call, fallbackCaller: String) {
        if (activeCallJob?.isActive == true) return

        val app = application as SilentCallApplication
        val engine = app.voiceAgentEngine
        currentTranscript.clear()
        callStartTimeMs = System.currentTimeMillis()
        turnFileCounter.set(0)

        if (activeResolvedNumber == "Unknown") {
            activeResolvedNumber = resolveForwardedCallerNumber(call, fallbackCaller)
        }
        if (activeSavedContactName == null) {
            activeSavedContactName = ContactLookupHelper.lookupDisplayName(
                applicationContext,
                activeResolvedNumber
            )
        }
        val displayLabel = activeSavedContactName ?: activeResolvedNumber

        val sessionId = System.currentTimeMillis()
        val inWav = File(cacheDir, "sip_in_${sessionId}.wav").apply {
            if (exists()) delete()
        }
        inboundWavFile = inWav

        mainHandler.post {
            runCatching {
                core.setPlayFile(null)
                core.setRecordFile(inWav.absolutePath)
            }
        }

        activeCallJob = serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()
            _activeCallState.value = _activeCallState.value.copy(
                isActive = true,
                phase = "Warming AI...",
                callerLabel = displayLabel,
                callerNumber = activeResolvedNumber
            )

            val warmed = engine.preWarm()
            if (!warmed) {
                terminateCallSafely(call)
                return@launch
            }

            engine.onBargeInListener = {
                mainHandler.post {
                    runCatching { linphoneCore?.setPlayFile(null) }
                }
                _activeCallState.value = _activeCallState.value.copy(phase = "Listening (Barge-In)")
            }

            _activeCallState.value = _activeCallState.value.copy(phase = "Listening")

            // Listen-first flow: wait up to 4.0s for caller speech before checking in once
            var hasCallerSpoken = false
            var silenceCheckInSent = false
            val pickupMs = System.currentTimeMillis()

            var readOffset = 44L
            var wavSampleRate = AppConstants.AI_SAMPLE_RATE
            val chunkBuffer = ByteArray(2048)

            val maxDurationMs = settings.maxCallDurationSec * 1000L
            while (isActive && _isInCall.get()) {
                val now = System.currentTimeMillis()
                if (now - callStartTimeMs >= maxDurationMs) {
                    val closing = "ठीक है, मैं ${settings.ownerName} को आपका message दे दूँगा। धन्यवाद!"
                    appendTurnAndUpdateUi(ChatTurn("AI", closing), "Speaking (Closing)")
                    engine.synthesizeSentence(closing, AppConstants.AI_SAMPLE_RATE)?.let { (samples, rate) ->
                        playWavOverSip(core, samples, rate)
                    }
                    delay(1000L)
                    terminateCallSafely(call)
                    break
                }

                if (!hasCallerSpoken && !silenceCheckInSent && now - pickupMs >= AppConstants.SILENCE_CHECKIN_DELAY_MS) {
                    silenceCheckInSent = true
                    appendTurnAndUpdateUi(
                        ChatTurn("AI", AppConstants.SILENCE_CHECKIN_TEXT_LOG),
                        "Speaking (Check-in)"
                    )
                    engine.synthesizeSentence(
                        AppConstants.SILENCE_CHECKIN_TEXT_TTS,
                        AppConstants.AI_SAMPLE_RATE
                    )?.let { (samples, rate) ->
                        playWavOverSip(core, samples, rate)
                    }
                    if (_isInCall.get()) {
                        _activeCallState.value = _activeCallState.value.copy(phase = "Listening")
                    }
                }

                if (inWav.exists() && inWav.length() > readOffset + 320L) {
                    if (readOffset == 44L) {
                        wavSampleRate = AudioResampler.readWavSampleRate(inWav, 8000)
                    }
                    val bytesRead = RandomAccessFile(inWav, "r").use { raf ->
                        raf.seek(readOffset)
                        raf.read(chunkBuffer)
                    }
                    if (bytesRead > 1) {
                        val evenBytes = bytesRead - (bytesRead % 2)
                        readOffset += evenBytes
                        val floatSamples = AudioResampler.pcm16BytesToFloat(chunkBuffer, evenBytes)
                        val result = engine.processCallerAudioChunk(floatSamples, wavSampleRate)
                        if (result.speechDetected) {
                            hasCallerSpoken = true
                        }
                        val utterance = result.finalizedUtterance
                        if (!utterance.isNullOrBlank()) {
                            hasCallerSpoken = true
                            appendTurnAndUpdateUi(ChatTurn("Caller", utterance), "Thinking...")

                            engine.streamReplySentences(
                                callerUtterance = utterance,
                                history = currentTranscript.toList(),
                                ownerName = settings.ownerName,
                                savedContactName = activeSavedContactName
                            ).collect { sentence ->
                                if (!engine.bargeInTriggered.get() && _isInCall.get()) {
                                    appendTurnAndUpdateUi(ChatTurn("AI", sentence), "Speaking")
                                    val ttsAudio = engine.synthesizeSentence(
                                        sentence,
                                        AppConstants.AI_SAMPLE_RATE
                                    )
                                    if (ttsAudio != null && !engine.bargeInTriggered.get() && _isInCall.get()) {
                                        playWavOverSip(core, ttsAudio.first, ttsAudio.second)
                                    }
                                }
                            }
                            if (_isInCall.get()) {
                                _activeCallState.value = _activeCallState.value.copy(phase = "Listening")
                            }
                        }
                    }
                } else {
                    delay(40L)
                }
            }
        }
    }

    private suspend fun playWavOverSip(core: Core, samples: FloatArray, sampleRate: Int) {
        if (samples.isEmpty()) return
        val turnIndex = turnFileCounter.incrementAndGet()
        val outWav = File(cacheDir, "sip_out_${turnIndex}.wav")
        AudioResampler.writeWavFile(outWav, samples, sampleRate)

        mainHandler.post {
            runCatching {
                core.setPlayFile(null)
                core.setPlayFile(outWav.absolutePath)
            }
        }

        val durationMs = ((samples.size.toDouble() / sampleRate.toDouble()) * 1000.0).toLong()
        val app = application as SilentCallApplication
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < durationMs + 150L) {
            if (!_isInCall.get() || app.voiceAgentEngine.bargeInTriggered.get()) {
                break
            }
            delay(40L)
        }

        mainHandler.post {
            runCatching { core.setPlayFile(null) }
        }
        runCatching { outWav.delete() }
    }

    private fun appendTurnAndUpdateUi(turn: ChatTurn, phase: String) {
        currentTranscript.add(turn)
        _activeCallState.value = _activeCallState.value.copy(
            phase = phase,
            transcript = currentTranscript.toList()
        )
    }

    private fun resolveForwardedCallerNumber(call: Call, fallbackCaller: String): String {
        val remoteParams = call.remoteParams
        val diversionHeader = remoteParams?.getCustomHeader("Diversion")
            ?: call.getToHeader("Diversion")
            ?: call.diversionAddress?.asStringUriOnly()
        extractNumberFromSipHeader(diversionHeader)?.let { return it }

        val assertedHeader = remoteParams?.getCustomHeader("P-Asserted-Identity")
            ?: call.getToHeader("P-Asserted-Identity")
        extractNumberFromSipHeader(assertedHeader)?.let { return it }

        CallContextHolder.getRecentCellularCallerIfFresh(45_000L)?.let { return it }

        return call.remoteAddress?.username?.takeIf { it.isNotBlank() } ?: fallbackCaller
    }

    private fun extractNumberFromSipHeader(headerValue: String?): String? {
        if (headerValue.isNullOrBlank()) return null
        val sipUriMatch = Regex("sip:([^@>;]+)").find(headerValue)
        val candidate = sipUriMatch?.groupValues?.getOrNull(1)?.trim() ?: headerValue.trim()
        return candidate.takeIf { it.any { ch -> ch.isDigit() } }
    }

    private fun terminateCallSafely(call: Call) {
        mainHandler.post {
            runCatching { call.terminate() }
        }
    }

    private fun finalizeCallSession() {
        _isInCall.set(false)
        activeCallJob?.cancel()
        activeCallJob = null

        mainHandler.post {
            runCatching {
                linphoneCore?.setPlayFile(null)
                linphoneCore?.setRecordFile(null)
            }
        }

        val app = application as SilentCallApplication
        val engine = app.voiceAgentEngine
        val snapshotTranscript = currentTranscript.toList()
        val savedName = activeSavedContactName
        val resolvedNum = activeResolvedNumber
        activeSavedContactName = null
        activeResolvedNumber = "Unknown"
        _activeCallState.value = ActiveSipCallUiState()

        val durationSec = if (callStartTimeMs > 0L) {
            ((System.currentTimeMillis() - callStartTimeMs) / 1000L).toInt().coerceAtLeast(1)
        } else 1

        serviceScope.launch {
            val summary = engine.generatePostCallSummary(snapshotTranscript, savedName)
            val record = CallRecordEntity(
                callerNumber = resolvedNum,
                callerName = savedName ?: summary.callerName,
                timestampMs = System.currentTimeMillis(),
                durationSeconds = durationSec,
                urgency = summary.urgency,
                summary = summary.summary,
                transcriptJson = json.encodeToString(snapshotTranscript),
                sourceType = "SIP"
            )
            val insertedId = app.database.callDao().insertCall(record)
            val savedRecord = record.copy(id = insertedId)
            CallNotificationManager.showCallSummaryNotification(applicationContext, savedRecord)

            engine.unloadModels()
            cleanupCacheAudioFiles()

            val core = linphoneCore
            when {
                core?.defaultAccount?.state == RegistrationState.Ok -> {
                    _sipStatus.value = SipStatus.Registered
                    updateServiceNotification("SIP Registered • AI Dormant (0 MB)")
                }
                core != null && core.defaultAccount == null -> {
                    val boundPort = core.transportsUsed?.udpPort?.takeIf { it > 0 } ?: DIRECT_SIP_PORT
                    _sipStatus.value = SipStatus.DirectListening(boundPort)
                    updateServiceNotification("Direct-IP SIP Ready (:$boundPort) • AI Dormant (0 MB)")
                }
                else -> {
                    _sipStatus.value = SipStatus.Offline
                    updateServiceNotification("SIP Idle • AI Dormant (0 MB)")
                }
            }
        }
    }

    private fun cleanupCacheAudioFiles() {
        runCatching {
            inboundWavFile = null
            cacheDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("sip_in_") || file.name.startsWith("sip_out_")) {
                    file.delete()
                }
            }
        }
    }

    private fun stopSipCore() {
        mainHandler.post {
            runCatching {
                linphoneCore?.setPlayFile(null)
                linphoneCore?.setRecordFile(null)
                linphoneCore?.removeListener(coreListener)
                linphoneCore?.stop()
                linphoneCore = null
            }
        }
    }

    companion object {
        const val DIRECT_SIP_PORT = 5060
        const val ACTION_START = "com.latens0x.silentcallai.sip.START"
        const val ACTION_STOP = "com.latens0x.silentcallai.sip.STOP"
        const val ACTION_REFRESH_REGISTRATION = "com.latens0x.silentcallai.sip.REFRESH"

        private val _sipStatus = MutableStateFlow<SipStatus>(SipStatus.Offline)
        val sipStatus: StateFlow<SipStatus> = _sipStatus.asStateFlow()

        private val _activeCallState = MutableStateFlow(ActiveSipCallUiState())
        val activeCallState: StateFlow<ActiveSipCallUiState> = _activeCallState.asStateFlow()

        private val _isInCall = AtomicBoolean(false)
        fun isCallActive(): Boolean = _isInCall.get()

        fun startService(context: Context) {
            val intent = Intent(context, SilentSipService::class.java).apply { action = ACTION_START }
            ContextCompat.startForegroundService(context, intent)
        }

        fun refreshRegistration(context: Context) {
            val intent = Intent(context, SilentSipService::class.java).apply {
                action = ACTION_REFRESH_REGISTRATION
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, SilentSipService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }
}
