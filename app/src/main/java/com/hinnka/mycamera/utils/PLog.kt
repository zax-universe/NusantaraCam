package com.hinnka.mycamera.utils

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import com.hinnka.mycamera.BuildConfig
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Log manager
 * Collects and manages app logs
 */
object PLog {
    private const val TAG = "LogManager"
    private const val MAX_LOG_SIZE = 500 // Keep at most 500 log entries

    // Thread-safe log queue
    private val logQueue = ConcurrentLinkedQueue<LogEntry>()

    // Log level
    enum class LogLevel {
        VERBOSE, DEBUG, INFO, WARNING, ERROR
    }

    // Log entry
    data class LogEntry(
        val timestamp: Long,
        val level: LogLevel,
        val tag: String,
        val message: String,
        val throwable: Throwable? = null
    ) {
        fun getFormattedTime(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())
            return sdf.format(Date(timestamp))
        }

        fun getFormattedLog(): String {
            val levelStr = when (level) {
                LogLevel.VERBOSE -> "V"
                LogLevel.DEBUG -> "D"
                LogLevel.INFO -> "I"
                LogLevel.WARNING -> "W"
                LogLevel.ERROR -> "E"
            }

            val throwableStr = throwable?.let { "\n${Log.getStackTraceString(it)}" } ?: ""
            return "${getFormattedTime()} $levelStr/$tag: $message$throwableStr"
        }
    }

    /**
     * Log VERBOSE level
     */
    fun v(tag: String, message: String) {
        addLog(LogLevel.VERBOSE, tag, message)
        Log.v("PLog_$tag", message)
    }

    /**
     * Log DEBUG level
     */
    fun d(tag: String, message: String) {
        addLog(LogLevel.DEBUG, tag, message)
        Log.d("PLog_$tag", message)
    }

    /**
     * Log INFO level
     */
    fun i(tag: String, message: String) {
        addLog(LogLevel.INFO, tag, message)
        Log.i("PLog_$tag", message)
    }

    /**
     * Log WARNING level
     */
    fun w(tag: String, message: String, throwable: Throwable? = null) {
        addLog(LogLevel.WARNING, tag, message, throwable)
        if (throwable != null) {
            Log.w("PLog_$tag", message, throwable)
        } else {
            Log.w("PLog_$tag", message)
        }
    }

    /**
     * Log ERROR level
     */
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        addLog(LogLevel.ERROR, tag, message, throwable)
        if (throwable != null) {
            BuglyHelper.error(Throwable("$tag: $message", throwable))
            Log.e("PLog_$tag", message, throwable)
        } else {
            Log.e("PLog_$tag", message)
        }
    }

    /**
     * Add a log entry to the queue
     */
    private fun addLog(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        val entry = LogEntry(
            timestamp = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
            throwable = throwable
        )

        logQueue.offer(entry)
        DngCaptureDiagnostics.record(
            entry.timestamp,
            level.name,
            tag,
            if (throwable == null) message else "$message\n${Log.getStackTraceString(throwable)}",
        )

        // Drop oldest entries when over the limit
        while (logQueue.size > MAX_LOG_SIZE) {
            logQueue.poll()
        }
    }

    /**
     * Get all logs
     */
    fun getAllLogs(): List<LogEntry> {
        return logQueue.reversed()
    }

    /**
     * Get all logs as formatted text
     */
    fun getFormattedLogs(context: Context): String {
        val entries = getAllLogs()
        if (entries.isEmpty()) {
            return context.getString(com.hinnka.mycamera.R.string.log_empty)
        }

        return buildString {
            appendLine(context.getString(com.hinnka.mycamera.R.string.log_export_header))
            appendLine(
                context.getString(
                    com.hinnka.mycamera.R.string.log_export_time,
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                )
            )
            appendLine(context.getString(com.hinnka.mycamera.R.string.log_export_count, entries.size))
            appendLine("app.packageName: ${context.packageName}")
            appendLine("app.version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("app.flavor: ${BuildConfig.FLAVOR}")
            appendLine("app.buildType: ${BuildConfig.BUILD_TYPE}")
            appendLine("app.lastUpdateTimeMs: ${lastUpdateTime(context) ?: "unavailable"}")
            val appInfo = context.applicationInfo
            for (apkPath in listOf(appInfo.sourceDir) + appInfo.splitSourceDirs.orEmpty()) {
                val apk = File(apkPath)
                appendLine("app.apk.sha256[${apk.name}]: ${sha256(apk) ?: "unavailable"}")
            }
            appendLine(context.getString(com.hinnka.mycamera.R.string.log_export_device_manufacturer, Build.MANUFACTURER))
            appendLine(context.getString(com.hinnka.mycamera.R.string.log_export_device_model, Build.MODEL))
            appendLine(context.getString(com.hinnka.mycamera.R.string.log_export_android_version, Build.VERSION.RELEASE))
            appendLine("=".repeat(50))
            appendLine()

            entries.forEach { entry ->
                appendLine(entry.getFormattedLog())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun lastUpdateTime(context: Context): Long? = try {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun sha256(file: File): String? = try {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * Clear all logs
     */
    fun clearLogs() {
        logQueue.clear()
        Log.i(TAG, "Logs cleared")
    }

    /**
     * Get logs by level
     */
    fun getLogsByLevel(level: LogLevel): List<LogEntry> {
        return logQueue.filter { it.level == level }
    }

    /**
     * Get logs by tag
     */
    fun getLogsByTag(tag: String): List<LogEntry> {
        return logQueue.filter { it.tag == tag }
    }

    /**
     * Get log statistics
     */
    fun getLogStats(): Map<LogLevel, Int> {
        return LogLevel.entries.associateWith { level ->
            logQueue.count { it.level == level }
        }
    }
}
