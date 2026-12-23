package com.hinnka.mycamera.cinematic

import android.opengl.GLES30
import com.hinnka.mycamera.lut.GlUtils
import com.hinnka.mycamera.lut.HighlightDiffusionOutput
import com.hinnka.mycamera.lut.Shaders
import com.hinnka.mycamera.utils.PLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Context-local real-time cinematic bokeh for the viewfinder and the recorder, following the same pattern as
 * [com.hinnka.mycamera.lut.SoftLightGl]: one instance per GL context, `renderToTexture` returns the processed
 * display-encoded frame (or null to pass the frame through).
 *
 * Besides drawing, it feeds the AI depth lane: when the lane asks for a frame it renders a small copy of the source
 * into a PBO, reads it back one frame later (no GPU stall) and hands it to the depth model.
 *
 * The GLSL is in [CinematicBokehShaders] and is exercised by the desktop test in `verification/`, which runs the
 * exact same pass order with the same uniform names.
 */
internal class CinematicBokehGl(private val logTag: String) {

    private class Program(val source: String) {
        var id = 0
        private val locations = mutableMapOf<String, Int>()
        fun location(name: String) = locations.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
        fun reset() { id = 0; locations.clear() }
    }

    private class Target(val format: Int) {
        var texture = 0
        var framebuffer = 0
        var width = 0
        var height = 0
        fun reset() { texture = 0; framebuffer = 0; width = 0; height = 0 }
        fun release() {
            if (texture != 0) GLES30.glDeleteTextures(1, intArrayOf(texture), 0)
            if (framebuffer != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
            reset()
        }
    }

    private val prepare = Program(CinematicBokehShaders.PREPARE)
    private val tileMax = Program(CinematicBokehShaders.TILE_MAX)
    private val gather = Program(CinematicBokehShaders.GATHER)
    private val smooth = Program(CinematicBokehShaders.SMOOTH)
    private val composite = Program(CinematicBokehShaders.COMPOSITE)
    private val aiDownscale = Program(CinematicBokehShaders.AI_DOWNSCALE)
    private val programs = listOf(prepare, tileMax, gather, smooth, composite, aiDownscale)

    private val work = Target(GLES30.GL_RGBA16F)
    private val tile = Target(GLES30.GL_RGBA16F)
    private val blurred = Target(GLES30.GL_RGBA16F)
    private val smoothA = Target(GLES30.GL_RGBA16F)
    private val smoothB = Target(GLES30.GL_RGBA16F)
    private val output = Target(GLES30.GL_RGBA8)
    private val aiSmall = Target(GLES30.GL_RGBA8)
    private val targets = listOf(work, tile, blurred, smoothA, smoothB, output, aiSmall)

    // Depth textures (R16F, top-down rows). The shader cross-fades from previous to current between model runs.
    private var depthPrev = 0
    private var depthCurr = 0
    private var depthWidth = 0
    private var depthHeight = 0
    private var uploadedVersion = -1L
    private var uploadedAtNs = 0L
    private var depthUpload: FloatBuffer? = null

    // AI frame readback through two pixel-pack buffers.
    private val pbos = IntArray(2)
    private var pboIndex = 0
    private var pendingPbo = -1
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var pendingLane: CinematicDepthLane? = null
    private var aiPixels: IntArray? = null

    fun prepare(): Boolean = try {
        ensurePrograms()
        true
    } catch (failure: IllegalStateException) {
        PLog.e(logTag, "Cinematic bokeh programs unavailable: ${failure.message}")
        false
    }

    /**
     * Returns the frame with bokeh applied, or null when the effect is off, no depth exists yet, or GL failed.
     * Must be called on the GL thread with [sourceTextureId] holding the display-encoded, upright output frame.
     */
    fun renderToTexture(
        sourceTextureId: Int,
        width: Int,
        height: Int,
        source: CinematicFrameSource,
        drawQuad: (Int) -> Unit,
        maxSamples: Int = 64,
    ): HighlightDiffusionOutput? {
        val lane = source.lane
        val now = System.nanoTime()
        return try {
            checkGl("upstream")
            ensurePrograms()
            serviceAiCapture(lane, sourceTextureId, width, height, now, drawQuad)
            val params = source.frameParams(now) ?: return null
            val frame = lane.latest ?: return null
            syncDepth(frame, now, lane.intervalNs)
            val blend = ((now - uploadedAtNs).toFloat() / lane.intervalNs.toFloat()).coerceIn(0f, 1f)

            val (ws, hs) = CinematicOptics.workingSize(width, height)
            val tilePx = CinematicOptics.TILE_PX
            val tw = (ws + tilePx - 1) / tilePx
            val th = (hs + tilePx - 1) / tilePx
            ensureTarget(work, ws, hs)
            ensureTarget(tile, tw, th)
            ensureTarget(blurred, ws, hs)
            ensureTarget(smoothA, ws, hs)
            ensureTarget(smoothB, ws, hs)
            ensureTarget(output, width, height)
            check(sourceTextureId != output.texture) { "Source aliases cinematic output" }

            val aperture = CinematicOptics.clampAperture(params.aperture)
            // Backpressure mode caps the gather cost: the gather pass is O(samples), and on weak
            // GPUs running 48 taps on late frames keeps the GL thread behind forever (stutter).
            val samples = params.samples.coerceIn(16, maxSamples)

            pass(prepare, work, drawQuad) {
                bind(prepare, "uColor", 0, sourceTextureId)
                bind(prepare, "uDepthPrev", 1, depthPrev)
                bind(prepare, "uDepthCurr", 2, depthCurr)
                GLES30.glUniform1f(prepare.location("uDepthBlend"), blend)
                GLES30.glUniform2f(prepare.location("uSrcTexel"), 1f / width, 1f / height)
                GLES30.glUniform2f(prepare.location("uSrcPerWork"), width.toFloat() / ws, height.toFloat() / hs)
                GLES30.glUniform2f(prepare.location("uDepthSize"), depthWidth.toFloat(), depthHeight.toFloat())
                GLES30.glUniform1f(prepare.location("uFocusDisparity"), params.focusDisparity.coerceIn(0f, 1f))
                GLES30.glUniform1f(prepare.location("uSlab"), CinematicOptics.focusSlab(aperture))
                GLES30.glUniform1f(prepare.location("uCocScale"), CinematicOptics.cocScalePx(aperture, max(ws, hs)))
                GLES30.glUniform1f(prepare.location("uDepthSoftRange"), CinematicOptics.DEPTH_SOFT_RANGE)
                GLES30.glUniform1f(prepare.location("uGuideSigma"), GUIDE_SIGMA)
            }
            pass(tileMax, tile, drawQuad) {
                bind(tileMax, "uWork", 0, work.texture)
                GLES30.glUniform2i(tileMax.location("uWorkSize"), ws, hs)
                GLES30.glUniform1i(tileMax.location("uTilePx"), tilePx)
            }
            pass(gather, blurred, drawQuad) {
                bind(gather, "uWork", 0, work.texture)
                bind(gather, "uTile", 1, tile.texture)
                GLES30.glUniform2i(gather.location("uWorkSize"), ws, hs)
                GLES30.glUniform2i(gather.location("uTileSize"), tw, th)
                GLES30.glUniform1i(gather.location("uTilePx"), tilePx)
                GLES30.glUniform1i(gather.location("uSamples"), samples)
                GLES30.glUniform1f(gather.location("uHighlight"), params.highlight.coerceIn(0f, 1f))
                GLES30.glUniform1i(gather.location("uBlades"), params.style.blades)
                GLES30.glUniform1i(gather.location("uStyle"), params.style.ordinal)
                GLES30.glUniform1f(gather.location("uBladeRotation"), 0f)
            }
            pass(smooth, smoothA, drawQuad) {
                bind(smooth, "uBlurred", 0, blurred.texture)
                bind(smooth, "uWork", 1, work.texture)
                GLES30.glUniform2i(smooth.location("uWorkSize"), ws, hs)
                GLES30.glUniform2i(smooth.location("uDir"), 1, 0)
            }
            pass(smooth, smoothB, drawQuad) {
                bind(smooth, "uBlurred", 0, smoothA.texture)
                bind(smooth, "uWork", 1, work.texture)
                GLES30.glUniform2i(smooth.location("uWorkSize"), ws, hs)
                GLES30.glUniform2i(smooth.location("uDir"), 0, 1)
            }
            pass(composite, output, drawQuad) {
                bind(composite, "uColor", 0, sourceTextureId)
                bind(composite, "uBlurred", 1, smoothB.texture)
                bind(composite, "uWork", 2, work.texture)
            }
            HighlightDiffusionOutput(output.texture, output.framebuffer)
        } catch (failure: IllegalStateException) {
            PLog.e(logTag, "Cinematic bokeh failed: ${failure.message}")
            null
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            for (unit in 2 downTo 0) {
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
            }
            GLES30.glUseProgram(0)
        }
    }

    // ---- depth upload -------------------------------------------------------------------------------------------

    private fun syncDepth(frame: CinematicDepthLane.Frame, nowNs: Long, intervalNs: Long) {
        if (frame.version == uploadedVersion && depthCurr != 0) return
        val first = depthCurr == 0 || frame.width != depthWidth || frame.height != depthHeight
        if (first) {
            releaseDepthTextures()
            depthPrev = createDepthTexture()
            depthCurr = createDepthTexture()
            depthWidth = frame.width
            depthHeight = frame.height
        } else {
            val swap = depthPrev
            depthPrev = depthCurr
            depthCurr = swap
        }
        val buffer = depthUpload?.takeIf { it.capacity() == frame.values.size }
            ?: ByteBuffer.allocateDirect(frame.values.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                .also { depthUpload = it }
        buffer.clear()
        buffer.put(frame.values)
        buffer.flip()
        uploadDepth(depthCurr, frame, buffer)
        if (first) {
            buffer.rewind()
            uploadDepth(depthPrev, frame, buffer)
        }
        uploadedVersion = frame.version
        // Start the cross-fade now, but never slower than the model's own cadence.
        uploadedAtNs = nowNs - if (first) intervalNs else 0L
        checkGl("depth upload")
    }

    private fun createDepthTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun uploadDepth(texture: Int, frame: CinematicDepthLane.Frame, data: FloatBuffer) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16F, frame.width, frame.height, 0,
            GLES30.GL_RED, GLES30.GL_FLOAT, data,
        )
    }

    private fun releaseDepthTextures() {
        if (depthPrev != 0) GLES30.glDeleteTextures(1, intArrayOf(depthPrev), 0)
        if (depthCurr != 0) GLES30.glDeleteTextures(1, intArrayOf(depthCurr), 0)
        depthPrev = 0
        depthCurr = 0
        depthWidth = 0
        depthHeight = 0
        uploadedVersion = -1L
    }

    // ---- AI frame capture ---------------------------------------------------------------------------------------

    private fun serviceAiCapture(
        lane: CinematicDepthLane, sourceTextureId: Int, width: Int, height: Int, nowNs: Long, drawQuad: (Int) -> Unit,
    ) {
        finishPendingReadback(nowNs)
        if (!lane.tryClaimAiFrame(nowNs)) return
        try {
            val (aw, ah) = CinematicOptics.aiInputSize(width, height)
            ensureTarget(aiSmall, aw, ah)
            pass(aiDownscale, aiSmall, drawQuad) {
                bind(aiDownscale, "uColor", 0, sourceTextureId)
                GLES30.glUniform2f(aiDownscale.location("uSrcTexel"), 1f / width, 1f / height)
                GLES30.glUniform2f(aiDownscale.location("uSrcPerDst"), width.toFloat() / aw, height.toFloat() / ah)
            }
            if (pbos[0] == 0) GLES30.glGenBuffers(2, pbos, 0)
            val index = pboIndex
            pboIndex = pboIndex xor 1
            val bytes = aw * ah * 4
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, aiSmall.framebuffer)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[index])
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, bytes, null, GLES30.GL_STREAM_READ)
            GLES30.glReadPixels(0, 0, aw, ah, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            checkGl("ai readback start")
            pendingPbo = index
            pendingWidth = aw
            pendingHeight = ah
            pendingLane = lane
        } catch (failure: IllegalStateException) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            lane.releaseClaim()
            PLog.w(logTag, "AI frame capture skipped: ${failure.message}")
        }
    }

    private fun finishPendingReadback(nowNs: Long) {
        val index = pendingPbo
        val lane = pendingLane ?: return
        if (index < 0) return
        pendingPbo = -1
        pendingLane = null
        val w = pendingWidth
        val h = pendingHeight
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbos[index])
        val mapped = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, w * h * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
        if (mapped == null) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
            lane.releaseClaim()
            return
        }
        val pixels = aiPixels?.takeIf { it.size == w * h } ?: IntArray(w * h).also { aiPixels = it }
        // GL rows are bottom-up; the model wants an upright image.
        for (y in 0 until h) {
            val srcRow = (h - 1 - y) * w * 4
            val dstRow = y * w
            for (x in 0 until w) {
                val o = srcRow + x * 4
                val r = mapped.get(o).toInt() and 0xFF
                val g = mapped.get(o + 1).toInt() and 0xFF
                val b = mapped.get(o + 2).toInt() and 0xFF
                pixels[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        lane.submitAiFrame(pixels, w, h, nowNs)
    }

    // ---- GL plumbing --------------------------------------------------------------------------------------------

    private fun pass(program: Program, target: Target, drawQuad: (Int) -> Unit, uniforms: () -> Unit) {
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.framebuffer)
        GLES30.glViewport(0, 0, target.width, target.height)
        GLES30.glUseProgram(program.id)
        uniforms()
        drawQuad(program.id)
        checkGl("draw program=${program.id} target=${target.width}x${target.height}")
    }

    private fun bind(program: Program, name: String, unit: Int, texture: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        GLES30.glUniform1i(program.location(name), unit)
    }

    private fun ensurePrograms() {
        for (program in programs) {
            if (program.id != 0) continue
            val vertex = GlUtils.compileShader(GLES30.GL_VERTEX_SHADER, Shaders.SIMPLE_VERTEX_SHADER)
            val fragment = GlUtils.compileShader(GLES30.GL_FRAGMENT_SHADER, program.source)
            if (vertex != 0 && fragment != 0) program.id = GlUtils.linkProgram(vertex, fragment)
            if (vertex != 0) GLES30.glDeleteShader(vertex)
            if (fragment != 0) GLES30.glDeleteShader(fragment)
            check(program.id != 0) { "Cinematic shader compile/link failed (${programs.indexOf(program)})" }
        }
    }

    private fun ensureTarget(target: Target, width: Int, height: Int) {
        if (target.texture != 0 && target.width == width && target.height == height) return
        val limit = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, limit, 0)
        check(width in 1..limit[0] && height in 1..limit[0]) { "Invalid target ${width}x$height, limit=${limit[0]}" }
        target.release()
        try {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            target.texture = ids[0]
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, target.texture)
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, target.format, width, height)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glGenFramebuffers(1, ids, 0)
            target.framebuffer = ids[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, target.framebuffer)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, target.texture, 0,
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            checkGl("allocation ${width}x$height format=${target.format}")
            check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer status=$status format=${target.format}" }
            target.width = width
            target.height = height
        } catch (failure: IllegalStateException) {
            target.release()
            throw failure
        }
    }

    private fun checkGl(stage: String) {
        val error = GLES30.glGetError()
        check(error == GLES30.GL_NO_ERROR) { "$stage glError=$error" }
    }

    /** The GL context is gone: forget every id without deleting, and give back a pending depth claim. */
    fun resetAfterContextLoss() {
        programs.forEach { it.reset() }
        targets.forEach { it.reset() }
        depthPrev = 0
        depthCurr = 0
        depthWidth = 0
        depthHeight = 0
        uploadedVersion = -1L
        pbos.fill(0)
        pendingPbo = -1
        pendingLane?.releaseClaim()
        pendingLane = null
    }

    fun release() {
        programs.forEach { GlUtils.deleteProgram(it.id); it.reset() }
        targets.forEach { it.release() }
        releaseDepthTextures()
        if (pbos[0] != 0) GLES30.glDeleteBuffers(2, pbos, 0)
        pbos.fill(0)
        pendingPbo = -1
        pendingLane?.releaseClaim()
        pendingLane = null
    }

    private companion object {
        const val GUIDE_SIGMA = 0.12f
    }
}
