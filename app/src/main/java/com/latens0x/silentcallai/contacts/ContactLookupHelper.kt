package com.latens0x.silentcallai.contacts

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object ContactLookupHelper {

    /**
     * Resolves a caller's display name from Android Contacts using PhoneLookup first,
     * followed by a normalized last-10-digits match for +91 / 0 / spaced formats.
     */
    fun lookupDisplayName(context: Context, phoneNumber: String?): String? {
        val raw = phoneNumber?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals("Unknown", ignoreCase = true) || raw.equals("Sandbox Caller", ignoreCase = true)) {
            return null
        }

        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null

        // 1. Direct PhoneLookup query
        runCatching {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(raw)
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(0)?.trim()
                    if (!name.isNullOrEmpty()) return name
                }
            }
        }

        // 2. Normalized last-10-digits fallback (handles +91, 0-prefix, spaces/dashes)
        val normalizedTarget = normalizeLast10Digits(raw)
        if (normalizedTarget.length < 7) return null

        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                if (nameIdx < 0 || numIdx < 0) return@use null

                while (cursor.moveToNext()) {
                    val contactNum = cursor.getString(numIdx) ?: continue
                    val normalizedContact = normalizeLast10Digits(contactNum)
                    if (normalizedContact == normalizedTarget) {
                        val name = cursor.getString(nameIdx)?.trim()
                        if (!name.isNullOrEmpty()) return@use name
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun normalizeLast10Digits(number: String): String {
        val digits = number.filter { it.isDigit() }
        return if (digits.length > 10) digits.takeLast(10) else digits
    }
}
