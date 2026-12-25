package com.cinemacam.app.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGLSurface
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import com.cinemacam.app.recording.GlVideoAudioRecorder
import com.cinemacam.app.segmentation.PersonSegmenter
import com.cinemacam.app.stabilization.GyroStabilizer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Dedicated GL thread rendering CameraX Preview frames through:
 *   1. Gyro EIS (16-strip RS warp + 10-20% crop) — ONLY when enableGyroEis=true (camera EIS forced OFF)
 *   2. Low-res 256x256 downsample -> MediaPipe PersonSegmenter (LIVE_STREAM, GPU w/ CPU fallback)
 *   3. Joint-bilateral luma edge refinement + temporal EMA smoothing
 *   4. Golden-angle Vogel disc depth-graded bokeh
 *   5. Dual EGL output: Preview SurfaceView + optional GlVideoAudioRecorder MediaCodec Surface
 */
class GlLiveRenderer(
    private val context: Context,
    private val gyroStabilizer: GyroStabilizer,
    private val onDelegateChanged: (String) -> Unit,
    private val onRenderFps: (Double) -> Unit,
    private val onError: (String) -> Unit = {}
) : Preview.SurfaceProvider {

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null

    private var eglCore: EglCore? = null
    private var offscreenSurface: EGLSurface? = null
    private var displaySurface: EGLSurface? = null
    private var recorderSurface: EGLSurface? = null
    private var displayW = 1080
    private var displayH = 1920
    private var workW = 1080
    private var workH = 1920

    private var glProcessor: GlFrameProcessor? = null
    private var cameraSt: SurfaceTexture? = null
    private var cameraSurface: Surface? = null
    private val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val identityWarps = FloatArray(16 * 4).also { arr ->
        for (i in 0 until 16) arr[i * 4 + 2] = 1f
    }

    private var segmenter: PersonSegmenter? = null
    private var activeRecorder: GlVideoAudioRecorder? = null

    private val maskLock = Any()
    private var pendingMaskW = 0
    private var pendingMaskH = 0
    private var pendingMaskArray: ByteArray? = null
    private var pendingMaskBuffer: ByteBuffer? = null
    private var hasNewMask = false

    @Volatile var enableGyroEis: Boolean = false
    @Volatile var eisCropFraction: Float = 0.15f
    @Volatile var enableBlur: Boolean = false
    @Volatile var blurStrength: Float = 0.65f
    @Volatile var sensorOrientationDeg: Int = 90
    @Volatile var isFrontCamera: Boolean = false
    @Volatile var latestRsSkewNs: Long = 20_000_000L

    private val latestCameraSensorTsNs = AtomicLong(0L)
    private val started = AtomicBoolean(false)
    private var frameCount = 0
    private var lastFpsPushMs = 0L

    private var pendingDisplaySurface: Surface? = null

    private val glExecutor = Executor { runnable ->
        glHandler?.post(runnable) ?: runnable.run()
    }

    fun start(workWidth: Int = 1080, workHeight: Int = 1920) {
        if (!started.compareAndSet(false, true)) return
        workW = (workWidth / 2) * 2
        workH = (workHeight / 2) * 2

        val ht = HandlerThread("CinemaCam-GL").apply { start() }
        glThread = ht
        val handler = Handler(ht.looper)
        glHandler = handler

        handler.post {
            try {
                val egl = EglCore(recordable = true)
                eglCore = egl
                val pbuf = egl.createOffscreenSurface(16, 16)
                offscreenSurface = pbuf
                egl.makeCurrent(pbuf)

                glProcessor = GlFrameProcessor(workW, workH).apply { init() }

                pendingDisplaySurface?.let { s ->
                    if (s.isValid) displaySurface = egl.createWindowSurface(s)
                }

                // Start MediaPipe segmenter lazily/immediately so toggling Blur is instant
                val seg = PersonSegmenter(
                    context = context,
                    modelAsset = PersonSegmenter.MODEL_LIVE_FAST,
                    onLiveMask = { mask ->
                        val size = mask.width * mask.height
                        synchronized(maskLock) {
                            if (pendingMaskArray == null || pendingMaskArray!!.size < size) {
                                pendingMaskArray = ByteArray(size)
                                pendingMaskBuffer = ByteBuffer.allocateDirect(size)
                            }
                            mask.alphaBytes.rewind()
                            mask.alphaBytes.get(pendingMaskArray!!, 0, size)
                            pendingMaskW = mask.width
                            pendingMaskH = mask.height
                            hasNewMask = true
                        }
                    }
                )
                segmenter = seg
                seg.initializeAsync { delegate ->
                    onDelegateChanged(delegate)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "GL pipeline init failed", t)
                onDelegateChanged("ERR")
                onError("Live GL init failed: ${t.message}")
            }
        }
    }

    fun setDisplaySurface(surface: Surface?, width: Int, height: Int) {
        pendingDisplaySurface = surface
        displayW = width.coerceAtLeast(1)
        displayH = height.coerceAtLeast(1)
        glHandler?.post {
            val egl = eglCore ?: return@post
            offscreenSurface?.let { egl.makeCurrent(it) }
            egl.releaseSurface(displaySurface)
            displaySurface = null
            if (surface != null && surface.isValid) {
                displaySurface = runCatching { egl.createWindowSurface(surface) }.getOrNull()
            }
        }
    }

    fun setSubjectTapNormalized(u: Float?, v: Float?) {
        segmenter?.setSubjectTap(u, v)
    }

    fun updateCameraSensorTimestamp(tsNs: Long, rsSkewNs: Long) {
        latestCameraSensorTsNs.set(tsNs)
        if (rsSkewNs > 0L) latestRsSkewNs = rsSkewNs
    }

    override fun onSurfaceRequested(request: SurfaceRequest) {
        val handler = glHandler ?: run {
            request.willNotProvideSurface()
            return
        }
        handler.post {
            val proc = glProcessor ?: run {
                request.willNotProvideSurface()
                return@post
            }
            cameraSurface?.release()
            cameraSt?.release()

            val res = request.resolution
            val st = SurfaceTexture(proc.oesTextureId).apply {
                setDefaultBufferSize(res.width, res.height)
                setOnFrameAvailableListener({ renderFrame() }, handler)
            }
            val surf = Surface(st)
            cameraSt = st
            cameraSurface = surf
            proc.resetTemporalState()

            request.provideSurface(surf, glExecutor) {
                handler.post {
                    surf.release()
                    if (cameraSurface === surf) cameraSurface = null
                    st.release()
                    if (cameraSt === st) cameraSt = null
                }
            }
        }
    }

    fun startRecording(
        outputFile: File,
        fps: Int,
        includeAudio: Boolean,
        onStats: (durationMs: Long, bytesWritten: Long, audioAmp: Double) -> Unit,
        onStarted: (Boolean, String?) -> Unit
    ) {
        glHandler?.post {
            try {
                val egl = eglCore ?: error("GL not initialized")
                val rec = GlVideoAudioRecorder(
                    outputFile = outputFile,
                    width = workW,
                    height = workH,
                    fps = fps,
                    bitrateBps = if (workW >= 1080 || workH >= 1080) 12_000_000 else 8_000_000,
                    includeAudio = includeAudio,
                    onStats = onStats
                )
                rec.start()
                val inp = rec.inputSurface ?: error("Recorder inputSurface is null")
                recorderSurface = egl.createWindowSurface(inp)
                activeRecorder = rec
                onStarted(true, null)
            } catch (t: Throwable) {
                Log.e(TAG, "GL recording start failed", t)
                activeRecorder?.stop()
                activeRecorder = null
                eglCore?.releaseSurface(recorderSurface)
                recorderSurface = null
                onStarted(false, t.message)
            }
        }
    }

    fun pauseRecording() {
        activeRecorder?.pause()
    }

    fun resumeRecording() {
        activeRecorder?.resume()
    }

    fun stopRecording(onStopped: () -> Unit) {
        glHandler?.post {
            val egl = eglCore
            val rec = activeRecorder
            activeRecorder = null
            offscreenSurface?.let { egl?.makeCurrent(it) }
            egl?.releaseSurface(recorderSurface)
            recorderSurface = null
            rec?.stop()
            onStopped()
        }
    }

    private fun renderFrame() {
        val egl = eglCore ?: return
        val proc = glProcessor ?: return
        val st = cameraSt ?: return
        val pbuf = offscreenSurface ?: return

        try {
            egl.makeCurrent(pbuf)
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            // Sync gyro frame timestamp: prefer Camera2 SENSOR_TIMESTAMP, fallback to SurfaceTexture/boottime
            val sensorTs = latestCameraSensorTsNs.get().let {
                if (it > 0L) it else SystemClock.elapsedRealtimeNanos()
            }

            val rowWarps = if (enableGyroEis) {
                gyroStabilizer.computeRowWarps(
                    frameTimestampNs = sensorTs,
                    rsSkewNs = latestRsSkewNs,
                    cropFraction = eisCropFraction,
                    sensorOrientationDeg = sensorOrientationDeg,
                    isFrontCamera = isFrontCamera
                )
            } else identityWarps

            // 1. Stabilize camera OES -> working FBO
            proc.renderStabilized(
                texMatrix = texMatrix,
                enableEis = enableGyroEis,
                cropFraction = eisCropFraction,
                rowWarps = rowWarps
            )

            // 2. If Live Blur enabled, grab low-res 256x256 frame for async MediaPipe inference
            if (enableBlur && segmenter?.isReady == true) {
                val bmp = proc.readLowResBitmapForMl()
                segmenter?.submitLiveFrame(bmp, SystemClock.uptimeMillis())

                // Upload freshest completed mask if available
                var uploadW = 0
                var uploadH = 0
                var bufToUpload: ByteBuffer? = null
                synchronized(maskLock) {
                    if (hasNewMask && pendingMaskArray != null && pendingMaskBuffer != null) {
                        val size = pendingMaskW * pendingMaskH
                        pendingMaskBuffer!!.clear()
                        pendingMaskBuffer!!.put(pendingMaskArray!!, 0, size)
                        pendingMaskBuffer!!.flip()
                        uploadW = pendingMaskW
                        uploadH = pendingMaskH
                        bufToUpload = pendingMaskBuffer
                        hasNewMask = false
                    }
                }
                if (bufToUpload != null && uploadW > 0) {
                    proc.uploadRawMask(uploadW, uploadH, bufToUpload!!)
                }
            }

            // 3 & 4. Edge-refined temporal-smoothed mask + depth-graded lens bokeh
            proc.renderBokehPass(
                enableBlur = enableBlur,
                blurStrength = blurStrength,
                temporalAlpha = 0.40f
            )

            // 5a. Present to preview SurfaceView
            val ds = displaySurface
            if (ds != null) {
                egl.makeCurrent(ds)
                proc.blitFinalToCurrentSurface(displayW, displayH, flipY = false)
                egl.swapBuffers(ds)
            }

            // 5b. Encode to MediaCodec Surface with adjusted PTS (if recording)
            val rec = activeRecorder
            val rs = recorderSurface
            if (rec != null && rs != null) {
                val ptsNs = rec.nextPresentationTimeNs(System.nanoTime())
                if (ptsNs != null) {
                    egl.makeCurrent(rs)
                    proc.blitFinalToCurrentSurface(rec.width, rec.height, flipY = false)
                    egl.setPresentationTime(rs, ptsNs)
                    egl.swapBuffers(rs)
                }
            }

            // FPS meter
            frameCount++
            val nowMs = SystemClock.uptimeMillis()
            if (lastFpsPushMs == 0L) lastFpsPushMs = nowMs
            val dt = nowMs - lastFpsPushMs
            if (dt >= 1000L) {
                onRenderFps(frameCount * 1000.0 / dt.toDouble())
                frameCount = 0
                lastFpsPushMs = nowMs
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Frame render error: ${t.message}")
        }
    }

    fun release() {
        if (!started.compareAndSet(true, false)) return
        val handler = glHandler
        val done = java.util.concurrent.CountDownLatch(1)
        handler?.post {
            runCatching { activeRecorder?.stop() }
            activeRecorder = null
            runCatching { segmenter?.close() }
            segmenter = null
            runCatching { cameraSurface?.release() }
            cameraSurface = null
            runCatching { cameraSt?.release() }
            cameraSt = null
            runCatching { glProcessor?.release() }
            glProcessor = null
            val egl = eglCore
            egl?.releaseSurface(recorderSurface); recorderSurface = null
            egl?.releaseSurface(displaySurface); displaySurface = null
            egl?.releaseSurface(offscreenSurface); offscreenSurface = null
            egl?.release()
            eglCore = null
            done.countDown()
        }
        runCatching { done.await(2, java.util.concurrent.TimeUnit.SECONDS) }
        glThread?.quitSafely()
        glThread = null
        glHandler = null
    }

    companion object {
        private const val TAG = "GlLiveRenderer"
    }
}
