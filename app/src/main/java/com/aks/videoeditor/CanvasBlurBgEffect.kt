package com.aks.videoeditor

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

@OptIn(UnstableApi::class)
class CanvasBlurBgEffect(
    private val outW: Int,
    private val outH: Int,
    private val blurStrengthPx: Float
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return CanvasBlurShaderProgram(useHdr, outW, outH, blurStrengthPx)
    }
}

@OptIn(UnstableApi::class)
private class CanvasBlurShaderProgram(
    useHdr: Boolean,
    private val outW: Int,
    private val outH: Int,
    private val blurStrengthPx: Float
) : BaseGlShaderProgram(useHdr, 1) {

    private var programId: Int = 0
    private var aPosLoc: Int = -1
    private var aTexLoc: Int = -1
    private var uTexLoc: Int = -1
    private var uInSizeLoc: Int = -1
    private var uOutSizeLoc: Int = -1
    private var uBlurLoc: Int = -1
    private var inW: Int = outW
    private var inH: Int = outH

    private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        inW = inputWidth.coerceAtLeast(1)
        inH = inputHeight.coerceAtLeast(1)
        return Size(outW, outH)
    }

    private fun ensureProgram() {
        if (programId != 0) return
        val vs = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = aTex;
            }
        """.trimIndent()

        val fs = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uInSize;
            uniform vec2 uOutSize;
            uniform float uBlurPx;
            varying vec2 vTex;

            void main() {
                float inAr = uInSize.x / max(1.0, uInSize.y);
                float outAr = uOutSize.x / max(1.0, uOutSize.y);

                vec2 fitMin = vec2(0.0, 0.0);
                vec2 fitMax = vec2(1.0, 1.0);
                if (inAr > outAr) {
                    float fitH = outAr / inAr;
                    fitMin.y = (1.0 - fitH) * 0.5;
                    fitMax.y = fitMin.y + fitH;
                } else {
                    float fitW = inAr / outAr;
                    fitMin.x = (1.0 - fitW) * 0.5;
                    fitMax.x = fitMin.x + fitW;
                }

                if (vTex.x >= fitMin.x && vTex.x <= fitMax.x && vTex.y >= fitMin.y && vTex.y <= fitMax.y) {
                    vec2 fitUv = (vTex - fitMin) / max(vec2(0.0001), (fitMax - fitMin));
                    gl_FragColor = texture2D(uTex, fitUv);
                    return;
                }

                vec2 coverUv = vTex;
                if (inAr > outAr) {
                    float coverW = outAr / inAr;
                    coverUv.x = (vTex.x - 0.5) * coverW + 0.5;
                } else {
                    float coverH = inAr / outAr;
                    coverUv.y = (vTex.y - 0.5) * coverH + 0.5;
                }

                float minDim = min(uInSize.x, uInSize.y);
                float blurNorm = (uBlurPx / 720.0) * 1.25;
                vec2 stepUv = vec2(blurNorm * (minDim / max(1.0, uInSize.x)), blurNorm * (minDim / max(1.0, uInSize.y))) * 0.42;

                vec4 sum = vec4(0.0);
                float totalW = 0.0;
                for (int dx = -4; dx <= 4; dx++) {
                    for (int dy = -4; dy <= 4; dy++) {
                        float fx = float(dx);
                        float fy = float(dy);
                        float w = exp(-(fx * fx + fy * fy) / 11.5);
                        vec2 uv = clamp(coverUv + vec2(fx, fy) * stepUv, vec2(0.002), vec2(0.998));
                        sum += texture2D(uTex, uv) * w;
                        totalW += w;
                    }
                }
                vec4 blurred = sum / max(0.0001, totalW);
                gl_FragColor = vec4(blurred.rgb * 0.78, 1.0);
            }
        """.trimIndent()

        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vShader)
        GLES20.glAttachShader(prog, fShader)
        GLES20.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vShader)
        GLES20.glDeleteShader(fShader)
        if (linkStatus[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw VideoFrameProcessingException("CanvasBlur link error: $log")
        }
        programId = prog
        aPosLoc = GLES20.glGetAttribLocation(prog, "aPos")
        aTexLoc = GLES20.glGetAttribLocation(prog, "aTex")
        uTexLoc = GLES20.glGetUniformLocation(prog, "uTex")
        uInSizeLoc = GLES20.glGetUniformLocation(prog, "uInSize")
        uOutSizeLoc = GLES20.glGetUniformLocation(prog, "uOutSize")
        uBlurLoc = GLES20.glGetUniformLocation(prog, "uBlurPx")
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES20.glCreateShader(type)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(sh)
            GLES20.glDeleteShader(sh)
            throw VideoFrameProcessingException("CanvasBlur shader error: $log")
        }
        return sh
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        ensureProgram()
        GLES20.glUseProgram(programId)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glUniform1i(uTexLoc, 0)
        GLES20.glUniform2f(uInSizeLoc, inW.toFloat(), inH.toFloat())
        GLES20.glUniform2f(uOutSizeLoc, outW.toFloat(), outH.toFloat())
        GLES20.glUniform1f(uBlurLoc, blurStrengthPx.coerceIn(4f, 40f))

        vertexData.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)

        vertexData.position(2)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosLoc)
        GLES20.glDisableVertexAttribArray(aTexLoc)
    }

    override fun release() {
        if (programId != 0) {
            GLES20.glDeleteProgram(programId)
            programId = 0
        }
        super.release()
    }
}
