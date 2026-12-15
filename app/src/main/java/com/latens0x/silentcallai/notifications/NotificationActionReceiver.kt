package com.latens0x.silentcallai.notifications

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.latens0x.silentcallai.core.AppConstants

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == AppConstants.ACTION_COPY_SUMMARY) {
            val text = intent.getStringExtra(AppConstants.EXTRA_COPY_TEXT).orEmpty()
            if (text.isNotBlank()) {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("SilentCall Summary", text))
                Toast.makeText(context, "Call summary copied", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
