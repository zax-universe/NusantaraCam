package com.hinnka.mycamera.utils

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Global crash handler: on any uncaught exception, saves a crash report into the
 * public Download folder (MediaStore on API 29+, direct file on API 26-28) before
 * the process dies, then delegates to the previous handler.
 */
object CrashLogWriter {

    private const val FILE_PREFIX = "NSC_crash_"
    private const val MAX_BYTES = 1_000_000L

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { saveCrashReport(context, thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun saveCrashReport(context: Context, thread: Thread, throwable: Throwable) {
        val sb = StringBuilder()
        sb.appendLine("=== NSC Crash Report ===")
        sb.appendLine("time: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        sb.appendLine("manufacturer: ${Build.MANUFACTURER}")
        sb.appendLine("model: ${Build.MODEL}")
        sb.appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("app_version: ${appVersion(context)}")
        sb.appendLine("crash_thread: ${thread.name}")
        sb.appendLine()
        sb.appendLine("--- stacktrace ---")
        sb.appendLine(throwable.stackTraceToString())
        var cause = throwable.cause
        while (cause != null && cause !== throwable) {
            sb.appendLine("Caused by: ${cause.stackTraceToString()}")
            cause = cause.cause
        }
        sb.appendLine()
        sb.appendLine("--- recent app logs ---")
        runCatching {
            PLog.getAllLogs().takeLast(200).forEach { entry ->
                sb.appendLine("${entry.getFormattedTime()} ${entry.level} /${entry.tag}: ${entry.message}")
                entry.throwable?.let { sb.appendLine(it.stackTraceToString()) }
            }
        }
        val report = sb.toString().take(MAX_BYTES.toInt())
        val fileName = "$FILE_PREFIX${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.txt"
        writeToDownload(context, fileName, report)
    }

    private fun writeToDownload(context: Context, fileName: String, content: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
            resolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
        } else {
            // API 26-28: public Download needs legacy WRITE permission; fall back to
            // the app-specific external dir (always writable, no permission) if absent.
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val target = File(dir, fileName)
            runCatching { target.writeText(content) }
                .onFailure {
                    val fallback = File(context.getExternalFilesDir(null), fileName)
                    fallback.parentFile?.mkdirs()
                    fallback.writeText(content)
                }
        }
    }

    private fun appVersion(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.packageName} ${info.versionName} (${if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode})"
    }.getOrDefault("unknown")
}
