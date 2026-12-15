package com.latens0x.silentcallai.telephony

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.sip.SilentSipService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val pendingResult = goAsync()
        val app = context.applicationContext as SilentCallApplication
        CoroutineScope(Dispatchers.IO).launch {
            try {
                app.callRingObserver.registerIfPermitted()
                val settings = app.settingsRepository.getCurrentSettings()
                if (settings.assistantArmed && settings.hasValidSipConfig) {
                    SilentSipService.startService(context.applicationContext)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
