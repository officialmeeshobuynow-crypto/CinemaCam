package com.cinemacam.app.segmentation

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenterResult
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

data class MaskOutput(
    val width: Int,
    val height: Int,
    val alphaBytes: ByteBuffer // Single-channel 0..255 person probability mask
)

/**
 * On-device MediaPipe ImageSegmenter wrapper:
 * - Supports fast `selfie_segmenter.tflite` (244 KB, live 1080p30) and richer
 *   `selfie_multiclass_256x256.tflite` (16 MB, hair/face/body/clothes separation for offline).
 * - Tries GPU delegate first; falls back cleanly to CPU delegate if unsupported by driver.
 * - Includes optional connected-component selection around a tapped subject coordinate.
 */
class PersonSegmenter(
    private val context: Context,
    private val modelAsset: String = MODEL_LIVE_FAST,
    private val runningMode: RunningMode = RunningMode.LIVE_STREAM,
    private val onLiveMask: ((MaskOutput) -> Unit)? = null
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CinemaCam-ML").apply { isDaemon = true }
    }
    private val busy = AtomicBoolean(false)
    private var segmenter: ImageSegmenter? = null
    private var alphaByteArray = ByteArray(256 * 256)
    private var alphaBuffer: ByteBuffer = ByteBuffer.allocateDirect(256 * 256)
    private var visitedArray = BooleanArray(256 * 256)
    private var bfsQueue = IntArray(256 * 256)
    private var lastTimestampMs = 0L

    @Volatile
    var activeDelegate: String = "INIT"
        private set

    @Volatile
    var isReady: Boolean = false
        private set

    @Volatile
    private var subjectTapUv: FloatArray? = null

    fun setSubjectTap(u: Float?, v: Float?) {
        subjectTapUv = if (u != null && v != null) {
            floatArrayOf(u.coerceIn(0f, 1f), v.coerceIn(0f, 1f))
        } else null
    }

    fun initializeAsync(onReady: ((String) -> Unit)? = null) {
        executor.execute {
            initInternal()
            onReady?.invoke(activeDelegate)
        }
    }

    fun initializeSync(): String {
        val f = executor.submit<String> {
            initInternal()
            activeDelegate
        }
        return f.get()
    }

    private fun initInternal() {
        if (isReady) return
        val gpuOk = tryCreate(Delegate.GPU)
        if (gpuOk) {
            activeDelegate = "GPU"
            isReady = true
            return
        }
        val cpuOk = tryCreate(Delegate.CPU)
        if (cpuOk) {
            activeDelegate = "CPU"
            isReady = true
        } else {
            activeDelegate = "ERR"
            isReady = false
        }
    }

    private fun tryCreate(delegate: Delegate): Boolean {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAsset)
                .setDelegate(delegate)
                .build()
            val builder = ImageSegmenter.ImageSegmenterOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(runningMode)
                .setOutputConfidenceMasks(true)
                .setOutputCategoryMask(false)

            if (runningMode == RunningMode.LIVE_STREAM) {
                builder.setResultListener { result, _ ->
                    val mask = extractMask(result)
                    if (mask != null) onLiveMask?.invoke(mask)
                    busy.set(false)
                }
                builder.setErrorListener { error ->
                    Log.w(TAG, "MediaPipe async error: ${error.message}")
                    busy.set(false)
                }
            }

            segmenter = ImageSegmenter.createFromOptions(context, builder.build())
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to init segmenter with $delegate: ${t.message}")
            runCatching { segmenter?.close() }
            segmenter = null
            false
        }
    }

    /**
     * Submits a low-res bitmap (e.g. 256×256) for asynchronous live inference.
     * Drops gracefully if the previous inference is still running so camera FPS never stalls.
     */
    fun submitLiveFrame(bitmap: Bitmap, timestampMs: Long) {
        if (!isReady || runningMode != RunningMode.LIVE_STREAM) return
        if (!busy.compareAndSet(false, true)) return

        val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        executor.execute {
            try {
                val seg = segmenter ?: run {
                    copy.recycle()
                    busy.set(false)
                    return@execute
                }
                val ts = if (timestampMs <= lastTimestampMs) lastTimestampMs + 1L else timestampMs
                lastTimestampMs = ts
                val mpImage = BitmapImageBuilder(copy).build()
                seg.segmentAsync(mpImage, ts)
                // Copy recycled by MPImage? Keep GC-safe without recycling mid-async
            } catch (t: Throwable) {
                Log.w(TAG, "segmentAsync failed: ${t.message}")
                copy.recycle()
                busy.set(false)
            }
        }
    }

    /**
     * Synchronous per-frame segmentation for offline 4K/1080p video export (RunningMode.VIDEO).
     */
    fun segmentVideoFrameSync(bitmap: Bitmap, timestampMs: Long): MaskOutput? {
        if (!isReady || runningMode != RunningMode.VIDEO) return null
        return executor.submit<MaskOutput?> {
            try {
                val seg = segmenter ?: return@submit null
                val ts = if (timestampMs <= lastTimestampMs) lastTimestampMs + 1L else timestampMs
                lastTimestampMs = ts
                val mpImage = BitmapImageBuilder(bitmap).build()
                val result = seg.segmentForVideo(mpImage, ts)
                val out = extractMask(result)
                mpImage.close()
                out
            } catch (t: Throwable) {
                Log.w(TAG, "segmentForVideo failed: ${t.message}")
                null
            }
        }.get()
    }

    private fun extractMask(result: ImageSegmenterResult): MaskOutput? {
        val masksOpt = result.confidenceMasks()
        if (!masksOpt.isPresent) return null
        val masks = masksOpt.get()
        if (masks.isEmpty()) return null

        val first = masks[0]
        val w = first.width
        val h = first.height
        val count = w * h
        ensureBuffers(count)

        val fb = ByteBufferExtractor.extract(first).asFloatBuffer()
        fb.rewind()
        val isMulticlass = masks.size > 1

        for (i in 0 until count) {
            val raw = fb.get()
            // selfie_segmenter (1 mask): channel 0 = person prob
            // selfie_multiclass (6 masks): channel 0 = background prob
            val personProb = if (isMulticlass) 1f - raw else raw
            val v = (personProb.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            alphaByteArray[i] = v.toByte()
        }

        // If user tapped a specific person in a multi-person frame, keep only the connected component
        // near that tap point (falls back to full mask if tap lands on background).
        val tap = subjectTapUv
        if (tap != null) {
            applyConnectedSubjectFilter(w, h, tap[0], tap[1])
        }

        alphaBuffer.clear()
        alphaBuffer.put(alphaByteArray, 0, count)
        alphaBuffer.flip()

        for (m in masks) {
            runCatching { m.close() }
        }
        return MaskOutput(w, h, alphaBuffer)
    }

    private fun applyConnectedSubjectFilter(w: Int, h: Int, tapU: Float, tapV: Float) {
        val sx = (tapU * (w - 1)).toInt().coerceIn(0, w - 1)
        val sy = (tapV * (h - 1)).toInt().coerceIn(0, h - 1)

        // Small search radius around tap so slightly missed taps still lock onto the nearest person
        var seedIdx = -1
        var bestDist = Int.MAX_VALUE
        val radius = 12
        val thresh = 115
        for (dy in -radius..radius) {
            val y = sy + dy
            if (y !in 0 until h) continue
            for (dx in -radius..radius) {
                val x = sx + dx
                if (x !in 0 until w) continue
                val idx = y * w + x
                if ((alphaByteArray[idx].toInt() and 0xFF) >= thresh) {
                    val d = abs(dx) + abs(dy)
                    if (d < bestDist) {
                        bestDist = d
                        seedIdx = idx
                    }
                }
            }
        }
        if (seedIdx < 0) return

        visitedArray.fill(false, 0, w * h)
        var head = 0
        var tail = 0
        visitedArray[seedIdx] = true
        bfsQueue[tail++] = seedIdx

        while (head < tail) {
            val cur = bfsQueue[head++]
            val cx = cur % w
            val cy = cur / w
            if (cx > 0) {
                val n = cur - 1
                if (!visitedArray[n] && (alphaByteArray[n].toInt() and 0xFF) >= 75) {
                    visitedArray[n] = true
                    bfsQueue[tail++] = n
                }
            }
            if (cx + 1 < w) {
                val n = cur + 1
                if (!visitedArray[n] && (alphaByteArray[n].toInt() and 0xFF) >= 75) {
                    visitedArray[n] = true
                    bfsQueue[tail++] = n
                }
            }
            if (cy > 0) {
                val n = cur - w
                if (!visitedArray[n] && (alphaByteArray[n].toInt() and 0xFF) >= 75) {
                    visitedArray[n] = true
                    bfsQueue[tail++] = n
                }
            }
            if (cy + 1 < h) {
                val n = cur + w
                if (!visitedArray[n] && (alphaByteArray[n].toInt() and 0xFF) >= 75) {
                    visitedArray[n] = true
                    bfsQueue[tail++] = n
                }
            }
        }

        // Only apply if a meaningful connected region was found
        if (tail > 32) {
            for (i in 0 until w * h) {
                if (!visitedArray[i]) alphaByteArray[i] = 0
            }
        }
    }

    private fun ensureBuffers(count: Int) {
        if (alphaByteArray.size < count) {
            alphaByteArray = ByteArray(count)
            alphaBuffer = ByteBuffer.allocateDirect(count)
            visitedArray = BooleanArray(count)
            bfsQueue = IntArray(count)
        }
    }

    fun close() {
        isReady = false
        executor.execute {
            runCatching { segmenter?.close() }
            segmenter = null
        }
        executor.shutdown()
    }

    companion object {
        private const val TAG = "PersonSegmenter"
        const val MODEL_LIVE_FAST = "selfie_segmenter.tflite"
        const val MODEL_OFFLINE_MULTICLASS = "selfie_multiclass_256x256.tflite"
    }
}
