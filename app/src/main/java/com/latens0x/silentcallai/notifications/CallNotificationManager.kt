package com.latens0x.silentcallai.notifications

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

object CallNotificationManager {

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Call Assistant Summaries"
            val descriptionText = "Displays actionable call summaries and urgency alerts"
            val importance = NotificationManager.IMPORTANCE_HIGH
            val channel = NotificationChannel(AppConstants.NOTIFICATION_CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun showTestSummaryNotification(context: Context) {
        val phoneNumber = "+15550198"
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phoneNumber"))
        val dialPendingIntent = PendingIntent.getActivity(
            context,
            0,
            dialIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val bigText = "Caller: Dr. Sarah Jenkins (+1 555-0198)\n" +
                "Urgency: HIGH (Medical / Clinic Rescheduling)\n" +
                "Purpose: Wants to confirm tomorrow's 10:00 AM appointment or reschedule due to doctor emergency.\n" +
                "Action Items: Tap 'Call Back' to return call immediately."

        val notification = NotificationCompat.Builder(context, AppConstants.NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("Missed Call Handled (SilentCall AI)")
            .setContentText("Dr. Sarah Jenkins - Urgent Appointment Inquiry")
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .addAction(
                android.R.drawable.ic_menu_call,
                "Call Back ($phoneNumber)",
                dialPendingIntent
            )
            .build()

        try {
            NotificationManagerCompat.from(context).notify(AppConstants.NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // Handled when POST_NOTIFICATIONS permission is not granted on Android 13+
            e.printStackTrace()
        }
    }
}
