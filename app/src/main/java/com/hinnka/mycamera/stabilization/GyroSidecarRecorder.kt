package com.hinnka.mycamera.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.hinnka.mycamera.utils.PLog
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records raw calibrated gyroscope samples during video recording for offline MGC EIS.
 * Sensor-listener only (no native engine). Samples are appended incrementally to a temp file so
 * gyro is not lost on process death; finalized on stop.
 */
class GyroSidecarRecorder(private val context: Context) {
    companion object {
        private const val TAG = "OfflineGyroEis"
        const val MAGIC = "NSCG1"
        private const val RECORD_BYTES = 20 // long ts + 3 floats

        fun sidecarDir(context: Context): File =
            File(context.getExternalFilesDir(null) ?: context.filesDir, "gyro").apply { mkdirs() }

        fun sidecarFileForMediaId(context: Context, mediaId: Long): File =
            File(sidecarDir(context), "$mediaId.nscgyro")

        fun sidecarFileForUri(context: Context, uri: Uri?): File? {
            val id = mediaIdFromUri(uri) ?: return null
            return sidecarFileForMediaId(context, id)
        }

        fun mediaIdFromUri(uri: Uri?): Long? {
            val s = uri?.lastPathSegment ?: return null
            return s.toLongOrNull() ?: s.substringAfterLast('/').toLongOrNull()
        }

        fun deleteSidecarForUri(context: Context, uri: Uri?) {
            val file = sidecarFileForUri(context, uri) ?: return
            runCatching {
                if (file.exists()) file.delete()
            }.onFailure { PLog.w(TAG, "Failed to delete gyro sidecar $file: ${it.message}") }
        }

        fun deleteSidecarForMediaId(context: Context, mediaId: Long) {
            runCatching {
                val f = sidecarFileForMediaId(context, mediaId)
                if (f.exists()) f.delete()
            }.onFailure { PLog.w(TAG, "Failed to delete gyro sidecar for $mediaId: ${it.message}") }
        }
    }

    data class CalibrationInfo(
        val cameraId: String,
        val timestampSource: Int,
        val activeArrayLeft: Int,
        val activeArrayTop: Int,
        val activeArrayRight: Int,
        val activeArrayBottom: Int,
        val preCorrectionActiveArrayLeft: Int,
        val preCorrectionActiveArrayTop: Int,
        val preCorrectionActiveArrayRight: Int,
        val preCorrectionActiveArrayBottom: Int,
        val physicalWidthMm: Float,
        val physicalHeightMm: Float,
        val intrinsicFx: Float?,
        val intrinsicFy: Float?,
        val intrinsicCx: Float?,
        val intrinsicCy: Float?,
        val intrinsicSkew: Float?,
        val lensFacing: Int,
        val sensorOrientationDegrees: Int,
        val frameWidth: Int,
        val frameHeight: Int,
        val recordingFps: Int,
        /** Same calibration as VideoRecorder.mapCameraTimestampToBoottimeNs: offset to add to camera SENSOR_TIMESTAMP to get boottime ns. */
        var cameraTimestampToBoottimeOffsetNs: Long = 0L,
        var cameraTimestampCalibrated: Boolean = false,
        /** REALTIME source means camera timestamps are already close to boottime; recorded for offline mapping. */
        val cameraTimestampSourceRealtime: Boolean = false,
    )

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var output: DataOutputStream? = null
    private var tempFile: File? = null
    private var sampleCount = 0L
    private var calibration: CalibrationInfo? = null
    private val running = AtomicBoolean(false)
    // Keep a small in-memory buffer too (not strictly needed since we append incrementally).
    private val buffer = ArrayList<ByteArray>(1024)

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (!running.get() || event.values.size < 3) return
            val ts = event.timestamp
            val x = event.values[0]
            val y = event.values[1]
            val z = event.values[2]
            val rec = ByteBuffer.allocate(RECORD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(ts).putFloat(x).putFloat(y).putFloat(z).array()
            synchronized(lock) {
                if (!running.get()) return
                try {
                    output?.write(rec)
                    sampleCount++
                    if (sampleCount <= 3L || sampleCount % 500L == 0L) {
                        PLog.i(TAG, "Gyro sidecar sample #$sampleCount ts=$ts xyz=($x,$y,$z)")
                    }
                } catch (e: Exception) {
                    PLog.w(TAG, "Gyro sidecar write failed: ${e.message}")
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start(calibrationInfo: CalibrationInfo): Boolean {
        if (running.get()) return true
        val sensor = gyroSensor ?: run {
            PLog.w(TAG, "No gyroscope sensor; sidecar not recorded")
            return false
        }
        synchronized(lock) {
            try {
                val dir = sidecarDir(context)
                val tmp = File(dir, "recording_${SystemClock.elapsedRealtimeNanos()}.tmp")
                output = DataOutputStream(BufferedOutputStream(FileOutputStream(tmp)))
                tempFile = tmp
                sampleCount = 0
                calibration = calibrationInfo.copy()
                val t = HandlerThread("NSC-GyroSidecar").apply { start() }
                val registered = sensorManager.registerListener(
                    listener,
                    sensor,
                    SensorManager.SENSOR_DELAY_FASTEST,
                    0,
                    Handler(t.looper)
                )
                if (!registered) {
                    t.quitSafely()
                    runCatching { output?.close() }
                    runCatching { tmp.delete() }
                    output = null
                    tempFile = null
                    calibration = null
                    PLog.w(TAG, "Failed to register gyro listener for sidecar")
                    return false
                }
                thread = t
                running.set(true)
                PLog.i(TAG, "Gyro sidecar recording started: ${calibrationInfo.frameWidth}x${calibrationInfo.frameHeight} cam=${calibrationInfo.cameraId} tsSource=${calibrationInfo.timestampSource}")
                return true
            } catch (e: Exception) {
                PLog.e(TAG, "Failed to start gyro sidecar", e)
                cleanupLocked()
                return false
            }
        }
    }

    fun markCameraTimestampCalibration(offsetNs: Long, calibrated: Boolean) {
        synchronized(lock) {
            calibration?.let {
                it.cameraTimestampToBoottimeOffsetNs = offsetNs
                it.cameraTimestampCalibrated = calibrated
            }
        }
    }

    /**
     * Stop recording and finalize sidecar for the saved media URI. Returns final file or null.
     */
    fun stopAndFinalize(savedUri: Uri?): File? {
        if (!running.getAndSet(false)) {
            // may have temp file from failed partial start
            synchronized(lock) { cleanupLocked() }
            return null
        }
        sensorManager.unregisterListener(listener)
        thread?.quitSafely()
        thread = null
        val tmp: File?
        val count: Long
        val cal: CalibrationInfo?
        synchronized(lock) {
            try {
                output?.flush()
                output?.close()
            } catch (_: Exception) {
            }
            output = null
            tmp = tempFile
            tempFile = null
            count = sampleCount
            cal = calibration
            calibration = null
        }
        if (tmp == null || !tmp.exists()) return null
        val mediaId = mediaIdFromUri(savedUri)
        if (mediaId == null) {
            PLog.w(TAG, "No mediaId for savedUri=$savedUri; discarding gyro sidecar ($count samples)")
            runCatching { tmp.delete() }
            return null
        }
        return try {
            val finalFile = sidecarFileForMediaId(context, mediaId)
            val header = buildHeader(cal, count)
            writeFinalFile(tmp, finalFile, header)
            runCatching { tmp.delete() }
            PLog.i(TAG, "Gyro sidecar finalized: $finalFile samples=$count mediaId=$mediaId")
            finalFile
        } catch (e: Exception) {
            PLog.e(TAG, "Failed to finalize gyro sidecar", e)
            runCatching { tmp.delete() }
            null
        }
    }

    fun discard() {
        if (running.getAndSet(false)) {
            sensorManager.unregisterListener(listener)
            thread?.quitSafely()
            thread = null
        }
        synchronized(lock) { cleanupLocked() }
    }

    private fun cleanupLocked() {
        try { output?.close() } catch (_: Exception) {}
        output = null
        tempFile?.let { runCatching { it.delete() } }
        tempFile = null
        calibration = null
        sampleCount = 0
    }

    private fun buildHeader(cal: CalibrationInfo?, count: Long): ByteArray {
        val json = JSONObject().apply {
            put("version", 1)
            put("magic", MAGIC)
            put("sampleCount", count)
            put("gyroClock", "sensor_event_timestamp_ns")
            put("gyroClockNote", "Android SensorEvent.timestamp (elapsedRealtime nanos). Feed to MGC with same clock domain as camera SENSOR_TIMESTAMP.")
            if (cal != null) {
                put("cameraId", cal.cameraId)
                put("timestampSource", cal.timestampSource)
                put("cameraTimestampSourceRealtime", cal.cameraTimestampSourceRealtime)
                put("cameraTimestampToBoottimeOffsetNs", cal.cameraTimestampToBoottimeOffsetNs)
                put("cameraTimestampCalibrated", cal.cameraTimestampCalibrated)
                put("activeArray", JSONObject().apply {
                    put("left", cal.activeArrayLeft); put("top", cal.activeArrayTop)
                    put("right", cal.activeArrayRight); put("bottom", cal.activeArrayBottom)
                })
                put("preCorrectionActiveArray", JSONObject().apply {
                    put("left", cal.preCorrectionActiveArrayLeft); put("top", cal.preCorrectionActiveArrayTop)
                    put("right", cal.preCorrectionActiveArrayRight); put("bottom", cal.preCorrectionActiveArrayBottom)
                })
                put("physicalSizeMm", JSONObject().apply { put("width", cal.physicalWidthMm.toDouble()); put("height", cal.physicalHeightMm.toDouble()) })
                if (cal.intrinsicFx != null) {
                    put("nominalLensIntrinsics", org.json.JSONArray().apply {
                        put(cal.intrinsicFx.toDouble()); put((cal.intrinsicFy ?: 0f).toDouble())
                        put((cal.intrinsicCx ?: 0f).toDouble()); put((cal.intrinsicCy ?: 0f).toDouble())
                        put((cal.intrinsicSkew ?: 0f).toDouble())
                    })
                }
                put("lensFacing", cal.lensFacing)
                put("sensorOrientationDegrees", cal.sensorOrientationDegrees)
                put("frameWidth", cal.frameWidth)
                put("frameHeight", cal.frameHeight)
                put("recordingFps", cal.recordingFps)
            }
        }
        val headerBytes = (json.toString() + "\n").toByteArray(Charsets.UTF_8)
        val prefix = (MAGIC + "\n").toByteArray(Charsets.UTF_8)
        return prefix + headerBytes
    }

    private fun writeFinalFile(tmpData: File, finalFile: File, header: ByteArray) {
        FileOutputStream(finalFile).use { out ->
            out.write(header)
            tmpData.inputStream().use { input -> input.copyTo(out) }
            out.flush()
        }
    }

    data class LoadedSidecar(
        val header: JSONObject,
        val samples: List<GyroSampleData>,
    )

    data class GyroSampleData(val timestampNs: Long, val x: Float, val y: Float, val z: Float)

    fun load(file: File): LoadedSidecar? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val magicLine = raf.readLine() ?: return null
                if (magicLine != MAGIC) {
                    PLog.w(TAG, "Bad sidecar magic: $magicLine")
                    return null
                }
                val headerLine = raf.readLine() ?: return null
                val header = JSONObject(headerLine)
                val remaining = raf.length() - raf.filePointer
                val count = (remaining / RECORD_BYTES).toInt()
                val samples = ArrayList<GyroSampleData>(count.coerceAtLeast(0))
                val buf = ByteArray(RECORD_BYTES)
                for (i in 0 until count) {
                    raf.readFully(buf)
                    val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                    samples.add(GyroSampleData(bb.long, bb.float, bb.float, bb.float))
                }
                PLog.i(TAG, "Loaded gyro sidecar ${file.name}: samples=${samples.size} headerVersion=${header.optInt("version")}")
                LoadedSidecar(header, samples)
            }
        } catch (e: Exception) {
            PLog.w(TAG, "Failed to load gyro sidecar ${file.name}: ${e.message}")
            null
        }
    }
}
