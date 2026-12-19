package com.hinnka.mycamera.stabilization.post

import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.hinnka.mycamera.utils.PLog
import java.io.File
import java.security.MessageDigest

/**
 * Disk cache of analysed motion tracks, so the slider, the preview and the export never decode
 * the same video twice. Lives in cacheDir: if Android clears it the video is simply re-analysed.
 */
internal object StabilizationTrackStore {
    private const val TAG = "StabilizationTrackStore"
    private const val DIR = "video_stabilization"
    private const val MAX_FILES = 24

    fun load(context: Context, uri: Uri): RawMotionTrack? = try {
        val file = fileFor(context, uri)
        if (file.isFile) RawMotionTrack.fromBytes(file.readBytes()) else null
    } catch (e: Exception) {
        PLog.w(TAG, "Unable to read cached motion track for $uri", e)
        null
    }

    fun save(context: Context, uri: Uri, track: RawMotionTrack) {
        try {
            val file = fileFor(context, uri)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(track.toBytes())
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            prune(file.parentFile)
        } catch (e: Exception) {
            PLog.w(TAG, "Unable to cache motion track for $uri", e)
        }
    }

    private fun fileFor(context: Context, uri: Uri): File {
        val dir = File(context.cacheDir, DIR).apply { mkdirs() }
        return File(dir, key(context, uri) + ".nsmt")
    }

    /** Changes when the file's identity, size or modification time changes. */
    private fun key(context: Context, uri: Uri): String {
        val length = try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val modified = try {
            context.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.DATE_MODIFIED), null, null, null,
            )?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val raw = "${RawMotionTrack.FORMAT_VERSION}|$uri|$length|$modified"
        return MessageDigest.getInstance("SHA-1").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun prune(dir: File?) {
        val files = dir?.listFiles { f -> f.name.endsWith(".nsmt") } ?: return
        if (files.size <= MAX_FILES) return
        files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
    }
}
