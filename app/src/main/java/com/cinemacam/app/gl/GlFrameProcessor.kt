package com.cinemacam.app.gl

import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Shared OpenGL ES 4-pass frame processor used by both Live Cinema Mode and Offline Export:
 *  1. EIS_OES_FRAGMENT   : Camera OES -> stabilized RGB FBO (16-strip RS warp + 10-20% crop)
 *  2. BLIT_FRAGMENT      : Downsample stabilized FBO -> 256x256 RGBA for MediaPipe segmentation
 *  3. MASK_REFINE_FRAG   : Luma-guided bilateral edge snap + temporal EMA smoothing (ping-pong FBO)
 *  4. BOKEH_FRAGMENT     : Golden-angle Vogel disc depth-graded bokeh -> final FBO / target Surface
 */
class GlFrameProcessor(private val workWidth: Int, private val workHeight: Int) {

    private val quadPos: FloatBuffer = floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f
    ).toFloatBuffer()

    private val quadUv: FloatBuffer = floatArrayOf(
        0f, 0f,
        1f, 0f,
        0f, 1f,
        1f, 1f
    ).toFloatBuffer()

    var oesTextureId: Int = 0
        private set

    private var eisProgram = 0
    private var blitProgram = 0
    private var maskProgram = 0
    private var bokehProgram = 0

    // Framebuffers
    private var stabFbo = 0
    private var stabTex = 0
    private var smallFbo = 0
    private var smallTex = 0
    private var finalFbo = 0
    private var finalTex = 0

    // Ping-pong refined masks (half res for speed + smooth edges)
    private val maskW = (workWidth / 2).coerceAtLeast(128)
    private val maskH = (workHeight / 2).coerceAtLeast(128)
    private var maskFboA = 0
    private var maskTexA = 0
    private var maskFboB = 0
    private var maskTexB = 0
    private var useMaskAAsOutput = true
    private var hasPrevMask = false

    // Raw 256x256 segmentation upload texture
    private var rawMaskTex = 0
    private var rawMaskW = 0
    private var rawMaskH = 0

    // Reusable low-res readback buffer (zero GC per frame)
    val smallWidth = 256
    val smallHeight = 256
    private val smallRgbaBuffer: ByteBuffer =
        ByteBuffer.allocateDirect(smallWidth * smallHeight * 4).order(ByteOrder.nativeOrder())
    private val reusableBitmap: Bitmap =
        Bitmap.createBitmap(smallWidth, smallHeight, Bitmap.Config.ARGB_8888)

    fun init() {
        oesTextureId = createOesTexture()

        eisProgram = GlShaders.createProgram(GlShaders.FULLSCREEN_VERTEX, GlShaders.EIS_OES_FRAGMENT)
        blitProgram = GlShaders.createProgram(GlShaders.FULLSCREEN_VERTEX, GlShaders.BLIT_FRAGMENT)
        maskProgram = GlShaders.createProgram(GlShaders.FULLSCREEN_VERTEX, GlShaders.MASK_REFINE_FRAGMENT)
        bokehProgram = GlShaders.createProgram(GlShaders.FULLSCREEN_VERTEX, GlShaders.BOKEH_FRAGMENT)

        val stab = createFboWithTexture(workWidth, workHeight)
        stabFbo = stab.first; stabTex = stab.second

        val small = createFboWithTexture(smallWidth, smallHeight)
        smallFbo = small.first; smallTex = small.second

        val fin = createFboWithTexture(workWidth, workHeight)
        finalFbo = fin.first; finalTex = fin.second

        val mA = createFboWithTexture(maskW, maskH)
        maskFboA = mA.first; maskTexA = mA.second

        val mB = createFboWithTexture(maskW, maskH)
        maskFboB = mB.first; maskTexB = mB.second

        rawMaskTex = create2dTexture()
    }

    fun resetTemporalState() {
        hasPrevMask = false
        useMaskAAsOutput = true
    }

    /**
     * Pass 1: Renders camera OES frame into the stabilized working FBO.
     */
    fun renderStabilized(
        texMatrix: FloatArray,
        enableEis: Boolean,
        cropFraction: Float,
        rowWarps: FloatArray,
        aspectScaleX: Float = 1f,
        aspectScaleY: Float = 1f
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stabFbo)
        GLES20.glViewport(0, 0, workWidth, workHeight)
        GLES20.glUseProgram(eisProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(eisProgram, "uOesTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(eisProgram, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(eisProgram, "uEnableEis"), if (enableEis) 1 else 0)
        val cropScale = 1f / (1f - cropFraction.coerceIn(0f, 0.25f))
        GLES20.glUniform1f(GLES20.glGetUniformLocation(eisProgram, "uCropScale"), cropScale)
        GLES20.glUniform4fv(GLES20.glGetUniformLocation(eisProgram, "uRowWarps"), 16, rowWarps, 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(eisProgram, "uOutputAspectScale"), aspectScaleX, aspectScaleY)

        drawQuad(eisProgram)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /**
     * Pass 2: Downsamples stabilized FBO into a 256x256 Bitmap for MediaPipe segmentation.
     */
    fun readLowResBitmapForMl(): Bitmap {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, smallFbo)
        GLES20.glViewport(0, 0, smallWidth, smallHeight)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stabTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProgram, "uTex"), 0)
        // Flip Y so Bitmap origin (top-left) matches upright image orientation
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProgram, "uFlipY"), 1)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(blitProgram, "uScale"), 1f, 1f)
        drawQuad(blitProgram)

        smallRgbaBuffer.rewind()
        GLES20.glReadPixels(0, 0, smallWidth, smallHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, smallRgbaBuffer)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        smallRgbaBuffer.rewind()
        reusableBitmap.copyPixelsFromBuffer(smallRgbaBuffer)
        return reusableBitmap
    }

    /**
     * Uploads a single-channel 0..255 person mask (from MediaPipe) into the raw mask texture.
     */
    fun uploadRawMask(width: Int, height: Int, alphaBytes: ByteBuffer) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rawMaskTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        alphaBytes.rewind()
        if (width != rawMaskW || height != rawMaskH) {
            rawMaskW = width
            rawMaskH = height
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE,
                width, height, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, alphaBytes
            )
        } else {
            GLES20.glTexSubImage2D(
                GLES20.GL_TEXTURE_2D, 0, 0, 0,
                width, height, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, alphaBytes
            )
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    /**
     * Pass 3 & 4: Runs luma-guided edge refinement + temporal smoothing, then depth-graded bokeh
     * into the final RGB FBO.
     */
    fun renderBokehPass(
        enableBlur: Boolean,
        blurStrength: Float,
        temporalAlpha: Float = 0.42f
    ) {
        val currentMaskTex = if (enableBlur && rawMaskW > 0) {
            val outFbo = if (useMaskAAsOutput) maskFboA else maskFboB
            val outTex = if (useMaskAAsOutput) maskTexA else maskTexB
            val prevTex = if (useMaskAAsOutput) maskTexB else maskTexA

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
            GLES20.glViewport(0, 0, maskW, maskH)
            GLES20.glUseProgram(maskProgram)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stabTex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(maskProgram, "uColorTex"), 0)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rawMaskTex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(maskProgram, "uRawMaskTex"), 1)

            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevTex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(maskProgram, "uPrevMaskTex"), 2)

            GLES20.glUniform2f(GLES20.glGetUniformLocation(maskProgram, "uTexelSize"), 1f / maskW, 1f / maskH)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(maskProgram, "uTemporalAlpha"), temporalAlpha)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(maskProgram, "uHasPrev"), if (hasPrevMask) 1 else 0)

            drawQuad(maskProgram)
            hasPrevMask = true
            useMaskAAsOutput = !useMaskAAsOutput
            outTex
        } else {
            maskTexA
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, finalFbo)
        GLES20.glViewport(0, 0, workWidth, workHeight)
        GLES20.glUseProgram(bokehProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, stabTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(bokehProgram, "uColorTex"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currentMaskTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(bokehProgram, "uMaskTex"), 1)

        GLES20.glUniform2f(GLES20.glGetUniformLocation(bokehProgram, "uTexelSize"), 1f / workWidth, 1f / workHeight)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(bokehProgram, "uBlurStrength"), blurStrength.coerceIn(0f, 1f))
        GLES20.glUniform1i(
            GLES20.glGetUniformLocation(bokehProgram, "uEnableBlur"),
            if (enableBlur && rawMaskW > 0) 1 else 0
        )

        drawQuad(bokehProgram)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /**
     * Blits the processed final FBO to the currently bound EGLSurface (Preview or MediaCodec encoder).
     */
    fun blitFinalToCurrentSurface(viewportW: Int, viewportH: Int, flipY: Boolean = false) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, viewportW, viewportH)
        GLES20.glUseProgram(blitProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, finalTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProgram, "uTex"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blitProgram, "uFlipY"), if (flipY) 1 else 0)

        val srcAspect = workWidth.toFloat() / workHeight.toFloat()
        val dstAspect = viewportW.toFloat() / viewportH.coerceAtLeast(1).toFloat()
        val scaleX = if (dstAspect < srcAspect) dstAspect / srcAspect else 1f
        val scaleY = if (dstAspect > srcAspect) srcAspect / dstAspect else 1f
        GLES20.glUniform2f(GLES20.glGetUniformLocation(blitProgram, "uScale"), scaleX, scaleY)

        drawQuad(blitProgram)
    }

    private fun drawQuad(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPosition")
        val uvLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadPos)
        GLES20.glEnableVertexAttribArray(uvLoc)
        GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 0, quadUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posLoc)
        GLES20.glDisableVertexAttribArray(uvLoc)
    }

    fun release() {
        val fbos = intArrayOf(stabFbo, smallFbo, finalFbo, maskFboA, maskFboB)
        GLES20.glDeleteFramebuffers(fbos.size, fbos, 0)
        val texs = intArrayOf(oesTextureId, stabTex, smallTex, finalTex, maskTexA, maskTexB, rawMaskTex)
        GLES20.glDeleteTextures(texs.size, texs, 0)
        intArrayOf(eisProgram, blitProgram, maskProgram, bokehProgram).forEach {
            if (it != 0) GLES20.glDeleteProgram(it)
        }
        reusableBitmap.recycle()
    }

    private fun createOesTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun create2dTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun createFboWithTexture(w: Int, h: Int): Pair<Int, Int> {
        val fbo = IntArray(1)
        val tex = IntArray(1)
        GLES20.glGenFramebuffers(1, fbo, 0)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[0], 0)
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        check(status == GLES20.GL_FRAMEBUFFER_COMPLETE) { "Incomplete FBO: $status" }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return fbo[0] to tex[0]
    }

    private fun FloatArray.toFloatBuffer(): FloatBuffer =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(this@toFloatBuffer)
            position(0)
        }
}
