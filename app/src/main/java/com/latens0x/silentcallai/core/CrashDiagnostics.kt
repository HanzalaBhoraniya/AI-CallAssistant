package com.latens0x.silentcallai.core

import android.app.ActivityManager
import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class CrashDiagnostics(private val context: Context) {

    private val crashFile: File by lazy { File(context.filesDir, "last_crash.txt") }
    private val preWarmLogFile: File by lazy { File(context.filesDir, "last_prewarm.log") }

    fun installGlobalUncaughtHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            recordCrash(thread.name, throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun recordCrash(threadName: String, throwable: Throwable) {
        runCatching {
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val report = buildString {
                appendLine("Time: $time")
                appendLine("Thread: $threadName")
                appendLine("RAM: ${availRamSummary()}")
                appendLine("Error: ${throwable::class.java.name}: ${throwable.message}")
                appendLine(sw.toString().take(4000))
            }
            crashFile.writeText(report)
        }
    }

    fun startPreWarmTrace(header: String) {
        runCatching {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            preWarmLogFile.writeText("[$time] $header (${availRamSummary()})\n")
        }
    }

    fun appendPreWarmStep(step: String) {
        runCatching {
            val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            preWarmLogFile.appendText("[$time] $step (${availRamSummary()})\n")
        }
    }

    fun markPreWarmComplete() {
        runCatching {
            appendPreWarmStep("COMPLETE: All models loaded")
        }
    }

    fun readLastReport(): String? {
        val crash = if (crashFile.exists()) crashFile.readText().trim() else null
        val preWarm = if (preWarmLogFile.exists()) preWarmLogFile.readText().trim() else null

        if (crash.isNullOrBlank() && preWarm.isNullOrBlank()) return null

        // Only surface preWarm log automatically if it didn't finish cleanly (native SIGKILL/SIGABRT)
        val incompletePreWarm = preWarm != null && !preWarm.contains("COMPLETE:")
        return buildString {
            if (!crash.isNullOrBlank()) {
                appendLine("=== Uncaught Crash ===")
                appendLine(crash)
            }
            if (incompletePreWarm) {
                if (isNotEmpty()) appendLine()
                appendLine("=== Interrupted Native Load (Possible OOM/SIGABRT) ===")
                appendLine(preWarm)
            }
        }.trim().takeIf { it.isNotEmpty() }
    }

    fun clearReports() {
        runCatching { crashFile.delete() }
        runCatching { preWarmLogFile.delete() }
    }

    fun availRamMb(): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.availMem / (1024L * 1024L)
    }

    private fun availRamSummary(): String {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val availMb = info.availMem / (1024L * 1024L)
        val totalMb = info.totalMem / (1024L * 1024L)
        return "avail=${availMb}MB/${totalMb}MB, lowMem=${info.lowMemory}"
    }
}
