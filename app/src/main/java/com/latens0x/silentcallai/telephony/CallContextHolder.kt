package com.latens0x.silentcallai.telephony

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared thread-safe holder preserving cellular SIM caller identity across
 * the ~20s conditional call-forwarding (*61*) handoff to SIP.
 */
object CallContextHolder {

    @Volatile
    var lastCellularCallerNumber: String? = null
        private set

    @Volatile
    var lastCellularRingTimestampMs: Long = 0L
        private set

    private val _isSimRinging = MutableStateFlow(false)
    val isSimRinging: StateFlow<Boolean> = _isSimRinging.asStateFlow()

    @Synchronized
    fun recordSimRing(callerNumber: String?) {
        val cleaned = callerNumber?.trim()
        if (!cleaned.isNullOrEmpty()) {
            lastCellularCallerNumber = cleaned
        }
        lastCellularRingTimestampMs = System.currentTimeMillis()
        _isSimRinging.value = true
    }

    fun setSimRinging(ringing: Boolean) {
        _isSimRinging.value = ringing
    }

    @Synchronized
    fun getRecentCellularCallerIfFresh(maxAgeMs: Long = 45_000L): String? {
        val num = lastCellularCallerNumber?.trim()
        if (num.isNullOrEmpty()) return null
        val age = System.currentTimeMillis() - lastCellularRingTimestampMs
        return if (age in 0L..maxAgeMs) num else null
    }
}
