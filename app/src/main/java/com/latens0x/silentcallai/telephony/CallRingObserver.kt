package com.latens0x.silentcallai.telephony

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.latens0x.silentcallai.ai.VoiceAgentEngine
import com.latens0x.silentcallai.core.SettingsRepository
import com.latens0x.silentcallai.models.ModelManager
import com.latens0x.silentcallai.sip.SilentSipService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Watches cellular SIM state:
 * - At 0s CALL_STATE_RINGING: captures cellular caller number in CallContextHolder and
 *   pre-warms AI models into RAM if assistant is armed.
 * - On CALL_STATE_OFFHOOK (user answered) or CALL_STATE_IDLE (caller hung up before 20s forward):
 *   immediately unloads AI models if no active SIP session is running.
 */
class CallRingObserver(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val modelManager: ModelManager,
    private val voiceAgentEngine: VoiceAgentEngine
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val telephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

    private var registered = false
    private var preWarmJob: Job? = null
    private var idleUnloadJob: Job? = null

    private var api31Callback: Any? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    // BroadcastReceiver captures EXTRA_INCOMING_NUMBER on Android 12+ when READ_CALL_LOG is granted
    private val phoneStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
            val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            @Suppress("DEPRECATION")
            val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (stateStr == TelephonyManager.EXTRA_STATE_RINGING) {
                CallContextHolder.recordSimRing(incomingNumber)
            }
        }
    }

    fun registerIfPermitted(): Boolean {
        if (registered) return true
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_PHONE_STATE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false

        val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        ContextCompat.registerReceiver(
            context,
            phoneStateReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerApi31()
        } else {
            registerLegacy()
        }
        registered = true
        return true
    }

    fun unregister() {
        if (!registered) return
        runCatching { context.unregisterReceiver(phoneStateReceiver) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (api31Callback as? TelephonyCallback)?.let {
                telephonyManager.unregisterTelephonyCallback(it)
            }
            api31Callback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let {
                telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE)
            }
            legacyListener = null
        }
        registered = false
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun registerApi31() {
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                handleCallState(state, null)
            }
        }
        telephonyManager.registerTelephonyCallback(context.mainExecutor, callback)
        api31Callback = callback
    }

    @Suppress("DEPRECATION")
    private fun registerLegacy() {
        val listener = object : PhoneStateListener() {
            @Deprecated("Deprecated in Java")
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                handleCallState(state, phoneNumber)
            }
        }
        telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
        legacyListener = listener
    }

    private fun handleCallState(state: Int, phoneNumber: String?) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                CallContextHolder.recordSimRing(phoneNumber)
                idleUnloadJob?.cancel()
                preWarmJob?.cancel()
                preWarmJob = scope.launch {
                    val settings = settingsRepository.getCurrentSettings()
                    if (settings.assistantArmed && modelManager.areAllModelsReady()) {
                        voiceAgentEngine.preWarm()
                    }
                }
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                CallContextHolder.setSimRinging(false)
                preWarmJob?.cancel()
                idleUnloadJob?.cancel()
                scope.launch {
                    if (!SilentSipService.isCallActive()) {
                        voiceAgentEngine.unloadModels()
                    }
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                CallContextHolder.setSimRinging(false)
                idleUnloadJob?.cancel()
                idleUnloadJob = scope.launch {
                    delay(4000L)
                    if (!SilentSipService.isCallActive()) {
                        voiceAgentEngine.unloadModels()
                    }
                }
            }
        }
    }
}
