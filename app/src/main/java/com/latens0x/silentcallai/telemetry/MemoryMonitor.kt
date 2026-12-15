package com.latens0x.silentcallai.telemetry

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.StatFs

object MemoryMonitor {

    fun getMemoryStats(
        context: Context,
        isAiWarm: Boolean = false,
        activeAiRamMb: Long = 0L
    ): TelemetryState {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val totalMb = memInfo.totalMem / (1024 * 1024)
        val availableMb = memInfo.availMem / (1024 * 1024)
        val usedMb = (totalMb - availableMb).coerceAtLeast(0L)
        val usagePercent = if (totalMb > 0) (usedMb.toFloat() / totalMb.toFloat()) * 100f else 0f

        val pssInfo = Debug.MemoryInfo()
        Debug.getMemoryInfo(pssInfo)

        val appPssKb = pssInfo.totalPss.toLong()
        val appNativePssKb = pssInfo.nativePss.toLong()
        val appJavaPssKb = pssInfo.dalvikPss.toLong()

        val statFs = StatFs(context.filesDir.absolutePath)
        val bytesToGb = 1024f * 1024f * 1024f
        val availableStorageGb = statFs.availableBytes / bytesToGb
        val totalStorageGb = statFs.totalBytes / bytesToGb

        return TelemetryState(
            totalRamMb = totalMb,
            availableRamMb = availableMb,
            usedRamMb = usedMb,
            ramUsagePercent = usagePercent,
            appPssMb = appPssKb / 1024,
            appNativePssMb = appNativePssKb / 1024,
            appJavaPssMb = appJavaPssKb / 1024,
            activeAiRamMb = if (isAiWarm) activeAiRamMb.coerceAtLeast(appNativePssKb / 1024) else 0L,
            isAiWarm = isAiWarm,
            availableStorageGb = availableStorageGb,
            totalStorageGb = totalStorageGb,
            isLowMemory = memInfo.lowMemory
        )
    }
}
