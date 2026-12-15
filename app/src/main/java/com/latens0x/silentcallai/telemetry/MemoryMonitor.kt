package com.latens0x.silentcallai.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.Debug

object MemoryMonitor {

    fun getMemoryStats(context: Context): TelemetryState {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val totalMb = memInfo.totalMem / (1024 * 1024)
        val availableMb = memInfo.availMem / (1024 * 1024)
        val usedMb = totalMb - availableMb
        val usagePercent = if (totalMb > 0) (usedMb.toFloat() / totalMb.toFloat()) * 100f else 0f

        val pssInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(pssInfo)

        val appPssKb = pssInfo.totalPss.toLong()
        val appNativePssKb = pssInfo.nativePss.toLong()
        val appJavaPssKb = pssInfo.dalvikPss.toLong()

        return TelemetryState(
            totalRamMb = totalMb,
            availableRamMb = availableMb,
            usedRamMb = usedMb,
            ramUsagePercent = usagePercent,
            appPssMb = appPssKb / 1024,
            appNativePssMb = appNativePssKb / 1024,
            appJavaPssMb = appJavaPssKb / 1024,
            isLowMemory = memInfo.lowMemory
        )
    }
}
