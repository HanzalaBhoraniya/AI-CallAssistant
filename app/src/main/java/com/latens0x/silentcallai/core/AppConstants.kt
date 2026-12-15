package com.latens0x.silentcallai.core

object AppConstants {
    const val NOTIFICATION_CHANNEL_ID = "silent_call_alerts"
    const val NOTIFICATION_ID = 1001
    const val SIP_SERVICE_CHANNEL_ID = "silent_sip_service"
    const val SIP_SERVICE_NOTIFICATION_ID = 1002
    const val DOWNLOAD_CHANNEL_ID = "model_downloads"
    const val DOWNLOAD_NOTIFICATION_ID = 1003

    const val PREF_NAME = "silent_call_prefs"
    const val MODELS_DIR_NAME = "models"
    const val SIP_AUDIO_DIR_NAME = "sip_audio"
    const val DATABASE_NAME = "silent_call_db"

    const val EXTRA_NAV_TAB = "extra_nav_tab"
    const val EXTRA_CALL_ID = "extra_call_id"
    const val EXTRA_COPY_TEXT = "extra_copy_text"
    const val ACTION_COPY_SUMMARY = "com.latens0x.silentcallai.ACTION_COPY_SUMMARY"

    const val DEFAULT_OWNER_NAME = "Hanzala"
    const val SILENCE_CHECKIN_DELAY_MS = 4000L
    const val SILENCE_CHECKIN_TEXT_TTS = "हैलो? हाँ, बोलिए?"
    const val SILENCE_CHECKIN_TEXT_LOG = "Hello? Haan, boliye?"
    const val DEFAULT_MAX_CALL_DURATION_SEC = 90

    const val AI_SAMPLE_RATE = 16000
    const val PIPER_SAMPLE_RATE = 22050
    const val VAD_WINDOW_SAMPLES = 512
}
