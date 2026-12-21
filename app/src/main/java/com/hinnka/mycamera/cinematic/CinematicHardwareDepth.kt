package com.hinnka.mycamera.cinematic

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.OutputConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import com.hinnka.mycamera.utils.PLog

/**
 * Hardware depth ("bokeh lens" / ToF) support. Used when the device exposes one; otherwise the controller falls back
 * to the AI depth model.
 *
 * A DEPTH16 stream can only be added to a video session when the depth camera is a PHYSICAL camera of the logical
 * camera being used (the usual layout of phones with a dedicated depth lens). Camera IDs that would have to be
 * opened separately are reported but not used.
 */
internal object CinematicHardwareDepth {
    private const val TAG = "CinematicHardwareDepth"

    data class Capability(
        val physicalCameraId: String,
        val width: Int,
        val height: Int,
        /** Centered crop [left, top, right, bottom] of the depth image that matches the main camera's view. */
        val crop: FloatArray,
    )

    /** Returns null when the active camera has no usable depth camera. */
    fun find(manager: CameraManager, main: CameraCharacteristics): Capability? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val physical = main.physicalCameraIds
        if (physical.isEmpty()) return null
        val mainFov = fov(main) ?: return null
        val mainSize = main.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val mainAspect = mainSize?.let { it.width.toFloat() / it.height } ?: (16f / 9f)
        for (id in physical) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT !in caps) continue
            val sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.DEPTH16)?.takeIf { it.isNotEmpty() } ?: continue
            val size = sizes.filter { it.width * it.height <= 640 * 480 }.maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height } ?: continue
            val depthFov = fov(c) ?: continue
            val crop = FovAlignment.cropForMainView(depthFov, mainFov, size.width.toFloat() / size.height, mainAspect)
            if (crop == null) {
                PLog.i(TAG, "Depth camera $id sees less than the main camera; using AI depth instead")
                continue
            }
            return Capability(id, size.width, size.height, crop)
        }
        return null
    }

    private fun fov(c: CameraCharacteristics): Float? {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        return FovAlignment.horizontalFov(sensor.width, focal)
    }

    /** The output configuration to add to the logical camera's session (API 28+). */
    fun outputConfiguration(reader: ImageReader, capability: Capability): OutputConfiguration =
        OutputConfiguration(reader.surface).also { it.setPhysicalCameraId(capability.physicalCameraId) }
}

/** Reads DEPTH16 frames and publishes them as normalized disparity to the lanes. */
internal class HardwareDepthReader(
    private val capability: CinematicHardwareDepth.Capability,
    private val lanes: () -> List<CinematicDepthLane>,
    handler: Handler,
) {
    private val normalizer = DisparityNormalizer()
    val reader: ImageReader = ImageReader.newInstance(capability.width, capability.height, ImageFormat.DEPTH16, 2)

    init {
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                handle(image)
            } catch (e: Exception) {
                PLog.w("HardwareDepthReader", "DEPTH16 frame dropped", e)
            } finally {
                image.close()
            }
        }, handler)
    }

    private fun handle(image: Image) {
        val plane = image.planes[0]
        val shorts = plane.buffer.asShortBuffer()
        val rowStride = plane.rowStride / 2
        val samples = ShortArray(shorts.remaining()).also { shorts.get(it) }
        val disparity = Depth16.toDisparity(samples, image.width, image.height, rowStride)
        if (disparity.all { it.isNaN() }) return
        val normalized = normalizer.normalize(disparity)
        val c = capability.crop
        val x0 = (c[0] * image.width).toInt().coerceIn(0, image.width - 2)
        val x1 = (c[2] * image.width).toInt().coerceIn(x0 + 2, image.width)
        val y0 = (c[1] * image.height).toInt().coerceIn(0, image.height - 2)
        val y1 = (c[3] * image.height).toInt().coerceIn(y0 + 2, image.height)
        val w = x1 - x0
        val h = y1 - y0
        val cropped = FloatArray(w * h)
        for (y in 0 until h) System.arraycopy(normalized, (y0 + y) * image.width + x0, cropped, y * w, w)
        val now = System.nanoTime()
        lanes().forEach { it.publishExternal(cropped, w, h, now) }
    }

    fun close() {
        reader.setOnImageAvailableListener(null, null)
        reader.close()
    }
}
