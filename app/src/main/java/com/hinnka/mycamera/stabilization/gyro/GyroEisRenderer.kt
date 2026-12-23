package com.hinnka.mycamera.stabilization.gyro

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.hinnka.mycamera.lut.GlUtils
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** What the gyro EIS needs to know about the camera of one recording. */
data class GyroEisConfig(
    /** Fraction of width and height given up as stabilization margin. */
    val crop: Float,
    val sensorOrientation: Int,
    val frontFacing: Boolean,
    /** True when SENSOR_TIMESTAMP already uses the elapsedRealtimeNanos clock. */
    val timestampRealtime: Boolean,
    /** Focal length in pixels of a stream of the given size, zoom included. */
    val focalPx: (width: Int, height: Int) -> Float,
    val exposureNs: () -> Long,
    val rollingShutterSkewNs: () -> Long,
) {
    companion object {
        fun cropFor(strength: Float): Float = 0.06f + 0.10f * strength.coerceIn(0f, 1f)

        fun isSupported(context: Context): Boolean =
            context.getSystemService(SensorManager::class.java)?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null
    }
}

/**
 * Gyroscope EIS with lookahead. Frames wait in a small texture ring until the gyro samples recorded after them
 * are available, then they are warped along a smoothed camera path. Every output keeps the timestamp of its own
 * frame, so audio stays in sync. All GL calls must run on the recorder's GL thread.
 */
internal class GyroEisRenderer(
    context: Context,
    private val config: GyroEisConfig,
    private val fps: Int,
    private val logTag: String,
    private val isInverted: (Long) -> Boolean,
) : SensorEventListener {
    class Output(val textureId: Int, val timestampNs: Long)

    private class Slot {
        var texture = 0
        var framebuffer = 0
        var timestampNs = 0L
        var exposureNs = 0L
        var skewNs = 0L
        var focalPx = 0f
    }

    private val sensorManager = context.getSystemService(SensorManager::class.java)
    private val track = OrientationTrack()
    private var sensorThread: HandlerThread? = null

    private val mesh = GyroEisMesh()
    private val positions = floatBuffer(mesh.vertexCount * 2)
    private val texCoords = floatBuffer(mesh.vertexCount * 2)
    private val indices = ByteBuffer.allocateDirect(mesh.columns * mesh.rows * 6 * 2)
        .order(ByteOrder.nativeOrder()).asShortBuffer()

    private var program = 0
    private var slots: List<Slot> = emptyList()
    private val output = Slot()
    private var width = 0
    private var height = 0
    private var oldest = 0
    private var count = 0

    init {
        for (row in 0..mesh.rows) for (col in 0..mesh.columns) {
            positions.put(col * 2f / mesh.columns - 1f).put(row * 2f / mesh.rows - 1f)
        }
        positions.position(0)
        val stride = mesh.columns + 1
        for (row in 0 until mesh.rows) for (col in 0 until mesh.columns) {
            val a = row * stride + col
            val b = a + stride
            for (i in intArrayOf(a, a + 1, b, a + 1, b + 1, b)) indices.put(i.toShort())
        }
        indices.position(0)
    }

    fun start(): Boolean {
        val gyro = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return false
        val thread = HandlerThread("GyroEis").also { it.start() }
        sensorThread = thread
        track.reset()
        // 200 Hz: enough for hand shake and allowed without the high sampling rate permission.
        return sensorManager.registerListener(this, gyro, 5_000, Handler(thread.looper))
    }

    override fun onSensorChanged(event: SensorEvent) {
        track.addGyro(event.timestamp, event.values[0], event.values[1], event.values[2])
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Queues the frame in [sourceTexture] (2D, sensor orientation) and returns the stabilized oldest frame once
     * the ring is full; null while it is still filling.
     */
    fun submit(sourceTexture: Int, frameWidth: Int, frameHeight: Int, timestampNs: Long): Output? {
        ensureResources(frameWidth, frameHeight)
        val ready = if (count == slots.size) pop() else null
        val slot = slots[(oldest + count) % slots.size]
        slot.timestampNs = timestampNs
        slot.exposureNs = config.exposureNs()
        slot.skewNs = config.rollingShutterSkewNs()
        slot.focalPx = config.focalPx(width, height)
        identity()
        draw(sourceTexture, slot.framebuffer)
        count++
        return ready
    }

    /** Stabilizes the oldest queued frame; null when the ring is empty. Used to flush on pause and stop. */
    fun drain(): Output? = if (count > 0) pop() else null

    private fun pop(): Output {
        val slot = slots[oldest]
        val clockOffset = if (config.timestampRealtime) 0L
        else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        mesh.build(
            track = track, width = width, height = height, crop = config.crop, focalPx = slot.focalPx,
            midExposureNs = slot.timestampNs + clockOffset + slot.exposureNs / 2, skewNs = slot.skewNs,
            lookaheadNs = LOOKAHEAD_NS,
            deviceToCamera = GyroEisMath.deviceToCamera(config.sensorOrientation, config.frontFacing, isInverted(slot.timestampNs)),
        )
        texCoords.position(0)
        texCoords.put(mesh.uv).position(0)
        draw(slot.texture, output.framebuffer)
        oldest = (oldest + 1) % slots.size
        count--
        return Output(output.texture, slot.timestampNs)
    }

    private fun identity() {
        texCoords.position(0)
        for (row in 0..mesh.rows) for (col in 0..mesh.columns) {
            texCoords.put(col.toFloat() / mesh.columns).put(row.toFloat() / mesh.rows)
        }
        texCoords.position(0)
    }

    private fun draw(texture: Int, framebuffer: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, framebuffer)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(program)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uSource"), 0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, positions)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, texCoords)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, indices.capacity(), GLES30.GL_UNSIGNED_SHORT, indices)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glUseProgram(0)
    }

    private fun ensureResources(frameWidth: Int, frameHeight: Int) {
        if (program == 0) {
            val vertex = GlUtils.compileShader(GLES30.GL_VERTEX_SHADER, VERTEX)
            val fragment = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT)
            program = GlUtils.linkProgram(vertex, fragment)
            GLES30.glDeleteShader(vertex)
            GLES30.glDeleteShader(fragment)
            check(program != 0) { "Cannot create the gyro EIS program" }
        }
        if (frameWidth == width && frameHeight == height) return
        releaseTargets()
        width = frameWidth
        height = frameHeight
        // Delay of about LOOKAHEAD_NS, bounded so that the ring stays within its memory budget.
        val wanted = (fps * LOOKAHEAD_NS / 1e9f).roundToInt()
        val affordable = (MEMORY_BUDGET_BYTES / (width.toLong() * height * 4)).toInt()
        slots = List(minOf(wanted, affordable).coerceIn(3, 15)) { Slot().also(::allocate) }
        allocate(output)
        PLog.i(logTag, "Gyro EIS: ${width}x$height, delay=${slots.size} frames, crop=${config.crop}")
    }

    private fun allocate(slot: Slot) {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        slot.texture = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, slot.texture)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, width, height)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glGenFramebuffers(1, ids, 0)
        slot.framebuffer = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, slot.framebuffer)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, slot.texture, 0,
        )
        check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) {
            "Cannot allocate a gyro EIS frame ${width}x$height"
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun releaseTargets() {
        for (slot in slots + output) {
            if (slot.texture != 0) GLES30.glDeleteTextures(1, intArrayOf(slot.texture), 0)
            if (slot.framebuffer != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(slot.framebuffer), 0)
            slot.texture = 0
            slot.framebuffer = 0
        }
        slots = emptyList()
        width = 0
        height = 0
        oldest = 0
        count = 0
    }

    fun release() {
        sensorManager?.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        releaseTargets()
        if (program != 0) GLES30.glDeleteProgram(program)
        program = 0
    }

    private companion object {
        const val LOOKAHEAD_NS = 300_000_000L
        const val MEMORY_BUDGET_BYTES = 256L * 1024 * 1024

        fun floatBuffer(size: Int) =
            ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

        val VERTEX = """
            #version 300 es
            layout(location = 0) in vec2 aPosition;
            layout(location = 1) in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """.trimIndent()

        val FRAGMENT = """
            #version 300 es
            precision highp float;
            uniform sampler2D uSource;
            in vec2 vTexCoord;
            out vec4 fragColor;
            void main() {
                fragColor = texture(uSource, vTexCoord);
            }
        """.trimIndent()
    }
}
