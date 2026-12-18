package com.hinnka.mycamera.lut

import android.content.Context
import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Applies the precomputed offline motion path to each decoded frame during Media3 export. */
@UnstableApi
class OfflineEisGlEffect(
    private val motionPath: OfflineEisMotionAnalyzer.MotionPath,
    private val cropZoom: Float = 1.08f,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        OfflineEisShaderProgram(useHdr, motionPath, cropZoom.coerceIn(1.02f, 1.15f))
}

@UnstableApi
private class OfflineEisShaderProgram(
    useHdr: Boolean,
    private val path: OfflineEisMotionAnalyzer.MotionPath,
    private val zoom: Float,
) : BaseGlShaderProgram(useHdr, 1) {
    private var program = 0
    private var position = -1
    private var texCoord = -1
    private var sampler = -1
    private var offset = -1
    private var scale = -1
    private var width = 1
    private var height = 1
    private val vertices = floatArrayOf(
        -1f, -1f, 0f, 0f,
         1f, -1f, 1f, 0f,
        -1f,  1f, 0f, 1f,
         1f,  1f, 1f, 1f,
    )
    private val buffer = ByteBuffer.allocateDirect(vertices.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(vertices); position(0) }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth.coerceAtLeast(1)
        height = inputHeight.coerceAtLeast(1)
        ensureProgram()
        return Size(width, height)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        if (program == 0) throw VideoFrameProcessingException("Offline EIS shader unavailable", presentationTimeUs)
        val (dx, dy) = path.correctionAt(presentationTimeUs)
        GLES30.glUseProgram(program)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
        GLES30.glUniform1i(sampler, 0)
        GLES30.glUniform2f(offset, dx, -dy)
        GLES30.glUniform1f(scale, zoom)
        buffer.position(0)
        GLES30.glEnableVertexAttribArray(position)
        GLES30.glEnableVertexAttribArray(texCoord)
        GLES30.glVertexAttribPointer(position, 2, GLES30.GL_FLOAT, false, 16, buffer)
        buffer.position(2)
        GLES30.glVertexAttribPointer(texCoord, 2, GLES30.GL_FLOAT, false, 16, buffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(position)
        GLES30.glDisableVertexAttribArray(texCoord)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        GLES30.glUseProgram(0)
    }

    override fun release() {
        if (program != 0) GLES30.glDeleteProgram(program)
        program = 0
        super.release()
    }

    private fun ensureProgram() {
        if (program != 0) return
        val vertex = """
            #version 300 es
            in vec2 aPosition;
            in vec2 aTexCoord;
            out vec2 vTexCoord;
            void main() { gl_Position = vec4(aPosition, 0.0, 1.0); vTexCoord = aTexCoord; }
        """.trimIndent()
        val fragment = """
            #version 300 es
            precision highp float;
            uniform sampler2D uTexture;
            uniform vec2 uOffset;
            uniform float uScale;
            in vec2 vTexCoord;
            out vec4 outColor;
            void main() {
                vec2 uv = (vTexCoord - vec2(0.5)) / uScale + vec2(0.5) + uOffset;
                outColor = texture(uTexture, clamp(uv, vec2(0.0), vec2(1.0)));
            }
        """.trimIndent()
        val vs = compile(GLES30.GL_VERTEX_SHADER, vertex)
        val fs = compile(GLES30.GL_FRAGMENT_SHADER, fragment)
        program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glLinkProgram(program)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val message = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            program = 0
            throw IllegalStateException("Offline EIS shader link failed: $message")
        }
        position = GLES30.glGetAttribLocation(program, "aPosition")
        texCoord = GLES30.glGetAttribLocation(program, "aTexCoord")
        sampler = GLES30.glGetUniformLocation(program, "uTexture")
        offset = GLES30.glGetUniformLocation(program, "uOffset")
        scale = GLES30.glGetUniformLocation(program, "uScale")
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val message = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Offline EIS shader compile failed: $message")
        }
        return shader
    }
}
