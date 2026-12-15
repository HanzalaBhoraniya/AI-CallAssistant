package com.latens0x.silentcallai.models

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.core.SilentCallApplication

class ModelDownloadWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val app = applicationContext as SilentCallApplication
        val modelManager = app.modelManager

        ensureChannel()

        val targetName = inputData.getString(KEY_MODEL_ID) ?: TARGET_ALL
        val targets: List<ModelId> = if (targetName == TARGET_ALL) {
            ModelId.entries
        } else {
            listOfNotNull(ModelId.entries.firstOrNull { it.name == targetName })
        }

        if (targets.isEmpty()) return Result.failure()

        setForeground(createForegroundInfo("Preparing AI model downloads...", 0))

        for ((index, modelId) in targets.withIndex()) {
            if (isStopped) {
                modelManager.cancelDownload(modelId)
                return Result.retry()
            }

            setForeground(
                createForegroundInfo(
                    "Downloading ${modelId.displayName} (${index + 1}/${targets.size})",
                    ((index.toFloat() / targets.size.toFloat()) * 100).toInt()
                )
            )

            val outcome = modelManager.downloadAndVerifyModel(modelId)
            if (outcome.isFailure) {
                return Result.failure(
                    workDataOf(KEY_ERROR to (outcome.exceptionOrNull()?.message ?: "Download failed"))
                )
            }
        }

        setForeground(createForegroundInfo("All AI models verified & ready", 100))
        return Result.success()
    }

    private fun createForegroundInfo(text: String, progressPercent: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(applicationContext, AppConstants.DOWNLOAD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SilentCall AI Model Manager")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPercent.coerceIn(0, 100), progressPercent == 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                AppConstants.DOWNLOAD_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(AppConstants.DOWNLOAD_NOTIFICATION_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                AppConstants.DOWNLOAD_CHANNEL_ID,
                "AI Model Downloads",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background download progress for local AI models"
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val KEY_MODEL_ID = "key_model_id"
        const val KEY_ERROR = "key_error"
        const val TARGET_ALL = "ALL"
        private const val UNIQUE_WORK_NAME = "silentcall_model_download"

        fun enqueueAll(context: Context) {
            val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(workDataOf(KEY_MODEL_ID to TARGET_ALL))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun enqueueSingle(context: Context, modelId: ModelId) {
            val request = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                .setInputData(workDataOf(KEY_MODEL_ID to modelId.name))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "${UNIQUE_WORK_NAME}_${modelId.name}",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        fun cancelAll(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            ModelId.entries.forEach {
                WorkManager.getInstance(context).cancelUniqueWork("${UNIQUE_WORK_NAME}_${it.name}")
            }
        }
    }
}
