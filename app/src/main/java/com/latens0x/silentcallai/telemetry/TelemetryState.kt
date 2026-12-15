package com.latens0x.silentcallai.telemetry

data class TelemetryState(
    val totalRamMb: Long = 0L,
    val availableRamMb: Long = 0L,
    val usedRamMb: Long = 0L,
    val ramUsagePercent: Float = 0f,
    val appPssMb: Long = 0L,
    val appNativePssMb: Long = 0L,
    val appJavaPssMb: Long = 0L,
    val activeAiRamMb: Long = 0L,
    val isAiWarm: Boolean = false,
    val availableStorageGb: Float = 0f,
    val totalStorageGb: Float = 0f,
    val isLowMemory: Boolean = false
)
