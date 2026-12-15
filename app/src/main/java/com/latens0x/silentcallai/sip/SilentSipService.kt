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
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.core.SipTransportOption
import com.latens0x.silentcallai.data.CallRecordEntity
import com.latens0x.silentcallai.data.ChatTurn
import com.latens0x.silentcallai.notifications.CallNotificationManager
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
import org.linphone.core.PlayerListener
import org.linphone.core.RegistrationState
import org.linphone.core.TransportType
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed class SipStatus(val label: String) {
    data object Offline : SipStatus("Offline")
    data object Connecting : SipStatus("Registering...")
    data object Registered : SipStatus("Connected")
    data class InCall(val caller: String) : SipStatus("In Call: $caller")
    data class Error(val message: String) : SipStatus("Error: $message")
}

class SilentSipService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val json = Json { ignoreUnknownKeys = true }

    private var linphoneCore: Core? = null
    private var activeCallJob: Job? = null
    private var activeCallRef: Call? = null
    private var activeSavedContactName: String? = null
    private val callFinalized = AtomicBoolean(false)
    private val turnFileCounter = AtomicInteger(0)

    private lateinit var sipAudioDir: File
    private lateinit var inboundWavFile: File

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
                    _sipStatus.value = SipStatus.Error(message.ifBlank { "Registration failed" })
                    updateServiceNotification("SIP Error: $message")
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
            val remoteCaller = call.remoteAddress?.username
                ?: call.remoteAddress?.asStringUriOnly()
                ?: "Unknown"

            when (state) {
                Call.State.IncomingReceived -> {
                    handleIncomingSipCall(core, call, remoteCaller)
                }
                Call.State.StreamsRunning -> {
                    startSilentAiSession(call, remoteCaller)
                }
                Call.State.End, Call.State.Error, Call.State.Released -> {
                    if (callFinalized.compareAndSet(false, true)) {
                        finalizeCallSession(call, remoteCaller)
                    }
                }
                else -> Unit
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        sipAudioDir = File(filesDir, AppConstants.SIP_AUDIO_DIR_NAME).apply { mkdirs() }
        inboundWavFile = File(sipAudioDir, "inbound_stream.wav")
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
        serviceScope.cancel()
        _sipStatus.value = SipStatus.Offline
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
            if (!settings.hasValidSipConfig) {
                _sipStatus.value = SipStatus.Error("Configure SIP credentials in Settings")
                updateServiceNotification("SIP unconfigured — open Settings")
                return@launch
            }

            mainHandler.post {
                configureLinphoneCoreOnMain(
                    domain = settings.sipDomain,
                    username = settings.sipUsername,
                    password = settings.sipPassword,
                    transportOption = settings.sipTransport
                )
            }
        }
    }

    private fun configureLinphoneCoreOnMain(
        domain: String,
        username: String,
        password: String,
        transportOption: SipTransportOption
    ) {
        try {
            val silentWav = AudioResampler.ensureSilentWavFile(File(sipAudioDir, "silence.wav"))
            val idleRecWav = File(sipAudioDir, "idle_record.wav")

            val core = linphoneCore ?: Factory.instance().createCore(null, null, applicationContext).also {
                it.setNativeRingingEnabled(false)
                it.setRing(null)
                it.setAutoSendRingingEnabled(false)
                it.setUseFiles(true) // Zero hardware speaker/mic usage!
                it.setPlayFile(silentWav.absolutePath)
                it.setRecordFile(idleRecWav.absolutePath)
                it.setAutoIterateEnabled(true)
                it.addListener(coreListener)
                linphoneCore = it
            }

            core.clearAccounts()
            core.clearAllAuthInfo()

            val factory = Factory.instance()
            val authInfo = factory.createAuthInfo(
                username,
                null,
                password,
                null,
                null,
                domain,
                null
            )
            core.addAuthInfo(authInfo)

            val linphoneTransport = when (transportOption) {
                SipTransportOption.UDP -> TransportType.Udp
                SipTransportOption.TCP -> TransportType.Tcp
                SipTransportOption.TLS -> TransportType.Tls
            }

            val params = core.createAccountParams().apply {
                identityAddress = factory.createAddress("sip:$username@$domain")
                serverAddress = factory.createAddress("sip:$domain")?.apply {
                    transport = linphoneTransport
                }
                isRegisterEnabled = true
            }
            val account = core.createAccount(params)
            core.addAccount(account)
            core.defaultAccount = account

            _sipStatus.value = SipStatus.Connecting
            core.start()
        } catch (e: Exception) {
            _sipStatus.value = SipStatus.Error(e.message ?: "Linphone init error")
            updateServiceNotification("SIP Init Error: ${e.message}")
        }
    }

    private fun handleIncomingSipCall(core: Core, call: Call, remoteCaller: String) {
        callFinalized.set(false)
        activeCallRef = call
        activeSavedContactName = ContactLookupHelper.lookupDisplayName(applicationContext, remoteCaller)
        _isInCall.set(true)

        val displayLabel = activeSavedContactName ?: remoteCaller
        _sipStatus.value = SipStatus.InCall(displayLabel)
        updateServiceNotification("Listening silently: $displayLabel")

        if (inboundWavFile.exists()) inboundWavFile.delete()

        val callParams = core.createCallParams(call)?.apply {
            isAudioEnabled = true
            isVideoEnabled = false
            recordFile = inboundWavFile.absolutePath
        }
        if (callParams != null) {
            call.acceptWithParams(callParams)
        } else {
            call.accept()
        }
    }

    private val currentTranscript = mutableListOf<ChatTurn>()
    private var callStartTimeMs = 0L

    private fun startSilentAiSession(call: Call, remoteCaller: String) {
        if (activeCallJob?.isActive == true) return

        val app = application as SilentCallApplication
        val engine = app.voiceAgentEngine
        currentTranscript.clear()
        callStartTimeMs = System.currentTimeMillis()
        if (activeSavedContactName == null) {
            activeSavedContactName = ContactLookupHelper.lookupDisplayName(applicationContext, remoteCaller)
        }

        call.startRecording()

        activeCallJob = serviceScope.launch {
            val settings = app.settingsRepository.getCurrentSettings()
            val warmed = engine.preWarm()
            if (!warmed) {
                terminateCallSafely(call)
                return@launch
            }

            val playerListener = PlayerListener { _ ->
                engine.isSpeakingTts.set(false)
            }

            mainHandler.post {
                runCatching { call.player?.addListener(playerListener) }
            }

            engine.onBargeInListener = {
                mainHandler.post {
                    runCatching {
                        call.player?.pause()
                        call.player?.close()
                    }
                }
            }

            // Listen-first flow: NO hardcoded welcome message on pickup.
            // Speak a brief check-in only if the caller stays silent for 4.0s.
            var hasCallerSpoken = false
            var silenceCheckInSent = false
            val pickupMs = System.currentTimeMillis()

            var readOffset = 44L
            var wavSampleRate = AppConstants.AI_SAMPLE_RATE
            val chunkBuffer = ByteArray(1280) // ~40ms at 16 kHz mono 16-bit

            val maxDurationMs = settings.maxCallDurationSec * 1000L
            while (isActive && _isInCall.get()) {
                val now = System.currentTimeMillis()
                if (now - callStartTimeMs >= maxDurationMs) {
                    val closing = "ठीक है, मैं ${settings.ownerName} को आपका message दे दूँगा। धन्यवाद!"
                    currentTranscript.add(ChatTurn("AI", closing))
                    engine.synthesizeSentence(closing, AppConstants.AI_SAMPLE_RATE)?.let { (samples, rate) ->
                        playPcmIntoCall(call, samples, rate)
                    }
                    delay(1800L)
                    terminateCallSafely(call)
                    break
                }

                if (!hasCallerSpoken && !silenceCheckInSent && now - pickupMs >= AppConstants.SILENCE_CHECKIN_DELAY_MS) {
                    silenceCheckInSent = true
                    currentTranscript.add(ChatTurn("AI", AppConstants.SILENCE_CHECKIN_TEXT_LOG))
                    engine.synthesizeSentence(
                        AppConstants.SILENCE_CHECKIN_TEXT_TTS,
                        AppConstants.AI_SAMPLE_RATE
                    )?.let { (samples, rate) ->
                        playPcmIntoCall(call, samples, rate)
                    }
                }

                if (inboundWavFile.exists() && inboundWavFile.length() > readOffset + 320L) {
                    if (readOffset == 44L) {
                        wavSampleRate = AudioResampler.readWavSampleRate(inboundWavFile, 16000)
                    }
                    val bytesRead = RandomAccessFile(inboundWavFile, "r").use { raf ->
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
                            currentTranscript.add(ChatTurn("Caller", utterance))
                            engine.streamReplySentences(
                                callerUtterance = utterance,
                                history = currentTranscript.toList(),
                                ownerName = settings.ownerName,
                                savedContactName = activeSavedContactName
                            ).collect { sentence ->
                                if (!engine.bargeInTriggered.get()) {
                                    currentTranscript.add(ChatTurn("AI", sentence))
                                    val ttsAudio = engine.synthesizeSentence(
                                        sentence,
                                        AppConstants.AI_SAMPLE_RATE
                                    )
                                    if (ttsAudio != null && !engine.bargeInTriggered.get()) {
                                        playPcmIntoCall(call, ttsAudio.first, ttsAudio.second)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    delay(40L)
                }
            }
        }
    }

    private suspend fun playPcmIntoCall(call: Call, samples: FloatArray, sampleRate: Int) {
        val turnFile = File(sipAudioDir, "tts_turn_${turnFileCounter.incrementAndGet()}.wav")
        AudioResampler.writeWavFile(turnFile, samples, sampleRate)
        val durationMs = ((samples.size.toDouble() / sampleRate.toDouble()) * 1000.0).toLong()

        mainHandler.post {
            runCatching {
                val player = call.player ?: return@runCatching
                player.close()
                if (player.open(turnFile.absolutePath) == 0) {
                    player.start()
                }
            }
        }

        val app = application as SilentCallApplication
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < durationMs + 150L) {
            if (!_isInCall.get() || app.voiceAgentEngine.bargeInTriggered.get()) {
                break
            }
            delay(50L)
        }
        runCatching { turnFile.delete() }
    }

    private fun terminateCallSafely(call: Call) {
        mainHandler.post {
            runCatching { call.terminate() }
        }
    }

    private fun finalizeCallSession(call: Call, remoteCaller: String) {
        _isInCall.set(false)
        activeCallJob?.cancel()
        activeCallJob = null
        activeCallRef = null

        mainHandler.post {
            runCatching {
                call.stopRecording()
                call.player?.close()
            }
        }

        val app = application as SilentCallApplication
        val engine = app.voiceAgentEngine
        val snapshotTranscript = currentTranscript.toList()
        val savedName = activeSavedContactName
        activeSavedContactName = null
        val durationSec = if (callStartTimeMs > 0L) {
            ((System.currentTimeMillis() - callStartTimeMs) / 1000L).toInt().coerceAtLeast(1)
        } else 1

        serviceScope.launch {
            val summary = engine.generatePostCallSummary(snapshotTranscript, savedName)
            val record = CallRecordEntity(
                callerNumber = remoteCaller,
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
            runCatching { inboundWavFile.delete() }

            _sipStatus.value = if (linphoneCore?.defaultAccount?.state == RegistrationState.Ok) {
                SipStatus.Registered
            } else {
                SipStatus.Offline
            }
            updateServiceNotification("SIP Ready • AI Dormant (0 MB)")
        }
    }

    private fun stopSipCore() {
        mainHandler.post {
            runCatching {
                linphoneCore?.removeListener(coreListener)
                linphoneCore?.stop()
                linphoneCore = null
            }
        }
    }

    companion object {
        const val ACTION_START = "com.latens0x.silentcallai.sip.START"
        const val ACTION_STOP = "com.latens0x.silentcallai.sip.STOP"
        const val ACTION_REFRESH_REGISTRATION = "com.latens0x.silentcallai.sip.REFRESH"

        private val _sipStatus = MutableStateFlow<SipStatus>(SipStatus.Offline)
        val sipStatus: StateFlow<SipStatus> = _sipStatus.asStateFlow()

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
