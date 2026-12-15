package com.latens0x.silentcallai.core

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = AppConstants.PREF_NAME)

enum class SipTransportOption(val label: String) {
    UDP("UDP"),
    TCP("TCP"),
    TLS("TLS");

    companion object {
        fun fromString(value: String?): SipTransportOption =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: TLS
    }
}

data class AssistantSettings(
    val assistantArmed: Boolean = false,
    val sipDomain: String = "",
    val sipUsername: String = "",
    val sipPassword: String = "",
    val sipTransport: SipTransportOption = SipTransportOption.TLS,
    val ownerName: String = AppConstants.DEFAULT_OWNER_NAME,
    val customGreeting: String = AppConstants.DEFAULT_GREETING,
    val maxCallDurationSec: Int = AppConstants.DEFAULT_MAX_CALL_DURATION_SEC,
    val forwardingNumber: String = ""
) {
    val hasValidSipConfig: Boolean
        get() = sipDomain.isNotBlank() && sipUsername.isNotBlank() && sipPassword.isNotBlank()

    fun resolvedGreeting(): String =
        customGreeting.replace("%OWNER%", ownerName.ifBlank { AppConstants.DEFAULT_OWNER_NAME })
}

class SettingsRepository(private val context: Context) {

    private object Keys {
        val ASSISTANT_ARMED = booleanPreferencesKey("assistant_armed")
        val SIP_DOMAIN = stringPreferencesKey("sip_domain")
        val SIP_USERNAME = stringPreferencesKey("sip_username")
        val SIP_PASSWORD = stringPreferencesKey("sip_password")
        val SIP_TRANSPORT = stringPreferencesKey("sip_transport")
        val OWNER_NAME = stringPreferencesKey("owner_name")
        val CUSTOM_GREETING = stringPreferencesKey("custom_greeting")
        val MAX_CALL_DURATION_SEC = intPreferencesKey("max_call_duration_sec")
        val FORWARDING_NUMBER = stringPreferencesKey("forwarding_number")
    }

    val settingsFlow: Flow<AssistantSettings> = context.dataStore.data.map { prefs ->
        AssistantSettings(
            assistantArmed = prefs[Keys.ASSISTANT_ARMED] ?: false,
            sipDomain = prefs[Keys.SIP_DOMAIN] ?: "",
            sipUsername = prefs[Keys.SIP_USERNAME] ?: "",
            sipPassword = prefs[Keys.SIP_PASSWORD] ?: "",
            sipTransport = SipTransportOption.fromString(prefs[Keys.SIP_TRANSPORT]),
            ownerName = prefs[Keys.OWNER_NAME] ?: AppConstants.DEFAULT_OWNER_NAME,
            customGreeting = prefs[Keys.CUSTOM_GREETING] ?: AppConstants.DEFAULT_GREETING,
            maxCallDurationSec = prefs[Keys.MAX_CALL_DURATION_SEC]
                ?: AppConstants.DEFAULT_MAX_CALL_DURATION_SEC,
            forwardingNumber = prefs[Keys.FORWARDING_NUMBER] ?: ""
        )
    }

    suspend fun getCurrentSettings(): AssistantSettings = settingsFlow.first()

    suspend fun setAssistantArmed(armed: Boolean) {
        context.dataStore.edit { it[Keys.ASSISTANT_ARMED] = armed }
    }

    suspend fun updateSipConfig(
        domain: String,
        username: String,
        password: String,
        transport: SipTransportOption
    ) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SIP_DOMAIN] = domain.trim()
            prefs[Keys.SIP_USERNAME] = username.trim()
            prefs[Keys.SIP_PASSWORD] = password
            prefs[Keys.SIP_TRANSPORT] = transport.name
        }
    }

    suspend fun updatePersonaConfig(
        ownerName: String,
        customGreeting: String,
        maxCallDurationSec: Int
    ) {
        context.dataStore.edit { prefs ->
            prefs[Keys.OWNER_NAME] = ownerName.trim().ifEmpty { AppConstants.DEFAULT_OWNER_NAME }
            prefs[Keys.CUSTOM_GREETING] = customGreeting.trim().ifEmpty { AppConstants.DEFAULT_GREETING }
            prefs[Keys.MAX_CALL_DURATION_SEC] = maxCallDurationSec.coerceIn(20, 300)
        }
    }

    suspend fun updateForwardingNumber(number: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.FORWARDING_NUMBER] = number.trim()
        }
    }
}
