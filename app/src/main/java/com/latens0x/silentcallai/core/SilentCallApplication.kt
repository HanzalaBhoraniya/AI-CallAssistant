package com.latens0x.silentcallai.core

import android.app.Application
import com.latens0x.silentcallai.ai.VoiceAgentEngine
import com.latens0x.silentcallai.data.AppDatabase
import com.latens0x.silentcallai.models.ModelManager
import com.latens0x.silentcallai.notifications.CallNotificationManager
import com.latens0x.silentcallai.telephony.CallRingObserver

class SilentCallApplication : Application() {

    val crashDiagnostics: CrashDiagnostics by lazy { CrashDiagnostics(this) }
    val settingsRepository: SettingsRepository by lazy { SettingsRepository(this) }
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val modelManager: ModelManager by lazy { ModelManager(this) }
    val voiceAgentEngine: VoiceAgentEngine by lazy {
        VoiceAgentEngine(modelManager, crashDiagnostics)
    }
    val callRingObserver: CallRingObserver by lazy {
        CallRingObserver(this, settingsRepository, modelManager, voiceAgentEngine)
    }

    override fun onCreate() {
        super.onCreate()
        crashDiagnostics.installGlobalUncaughtHandler()
        CallNotificationManager.createNotificationChannel(this)
        callRingObserver.registerIfPermitted()
    }
}
