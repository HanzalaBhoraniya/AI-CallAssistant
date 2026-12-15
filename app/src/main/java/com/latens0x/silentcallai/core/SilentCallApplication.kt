package com.latens0x.silentcallai.core

import android.app.Application
import com.latens0x.silentcallai.notifications.CallNotificationManager

class SilentCallApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CallNotificationManager.createNotificationChannel(this)
    }
}
