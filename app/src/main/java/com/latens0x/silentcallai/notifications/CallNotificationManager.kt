package com.latens0x.silentcallai.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.data.CallRecordEntity
import com.latens0x.silentcallai.ui.MainActivity

object CallNotificationManager {

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val alertChannel = NotificationChannel(
                AppConstants.NOTIFICATION_CHANNEL_ID,
                "Call Assistant Summaries",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Displays actionable call summaries and urgency alerts on lock screen"
            }

            val sipChannel = NotificationChannel(
                AppConstants.SIP_SERVICE_CHANNEL_ID,
                "Silent SIP Listener",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps headless SIP registration ready for forwarded calls"
            }

            notificationManager.createNotificationChannel(alertChannel)
            notificationManager.createNotificationChannel(sipChannel)
        }
    }

    fun buildSipServiceNotification(context: Context, statusText: String): Notification {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            context,
            10,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, AppConstants.SIP_SERVICE_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("SilentCall AI Guard Active")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPendingIntent)
            .build()
    }

    fun showCallSummaryNotification(context: Context, record: CallRecordEntity) {
        val dialUri = if (record.callerNumber.isNotBlank() && record.callerNumber != "Sandbox Caller") {
            Uri.parse("tel:${record.callerNumber}")
        } else {
            Uri.parse("tel:")
        }
        val dialIntent = Intent(Intent.ACTION_DIAL, dialUri)
        val dialPendingIntent = PendingIntent.getActivity(
            context,
            record.id.toInt() + 100,
            dialIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val transcriptIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AppConstants.EXTRA_NAV_TAB, "logs")
            putExtra(AppConstants.EXTRA_CALL_ID, record.id)
        }
        val transcriptPendingIntent = PendingIntent.getActivity(
            context,
            record.id.toInt() + 200,
            transcriptIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val copyPayload = "[${record.urgency}] ${record.callerName} (${record.callerNumber}): ${record.summary}"
        val copyIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = AppConstants.ACTION_COPY_SUMMARY
            putExtra(AppConstants.EXTRA_COPY_TEXT, copyPayload)
        }
        val copyPendingIntent = PendingIntent.getBroadcast(
            context,
            record.id.toInt() + 300,
            copyIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val title = "[${record.urgency}] ${record.callerName}"
        val bigText = buildString {
            append("Caller: ${record.callerName} (${record.callerNumber})\n")
            append("Urgency: ${record.urgency}\n")
            append("Summary: ${record.summary}\n")
            append("Duration: ${record.durationSeconds}s • ${record.sourceType}")
        }

        val notification = NotificationCompat.Builder(context, AppConstants.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(title)
            .setContentText(record.summary)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(transcriptPendingIntent)
            .addAction(android.R.drawable.ic_menu_call, "Call Back", dialPendingIntent)
            .addAction(android.R.drawable.ic_menu_view, "View Transcript", transcriptPendingIntent)
            .addAction(android.R.drawable.ic_menu_edit, "Copy Note", copyPendingIntent)
            .build()

        val notificationId = AppConstants.NOTIFICATION_ID + (record.id.toInt() % 500)
        try {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        } catch (e: SecurityException) {
            e.printStackTrace()
        }
    }

    fun showTestSummaryNotification(context: Context) {
        val sample = CallRecordEntity(
            id = 999L,
            callerNumber = "+15550198",
            callerName = "Dr. Sarah Jenkins",
            timestampMs = System.currentTimeMillis(),
            durationSeconds = 24,
            urgency = "URGENT",
            summary = "Wants to confirm tomorrow's 10:00 AM appointment or reschedule due to clinic emergency.",
            transcriptJson = "[]",
            sourceType = "TEST"
        )
        showCallSummaryNotification(context, sample)
    }
}
