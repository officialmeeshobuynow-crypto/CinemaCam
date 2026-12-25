package com.cinemacam.app.offline

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import com.cinemacam.app.gl.EglCore
import com.cinemacam.app.gl.GlFrameProcessor
import com.cinemacam.app.segmentation.PersonSegmenter
import com.cinemacam.app.stabilization.GyroSidecarReader
import com.cinemacam.app.stabilization.GyroStabilizer
import com.cinemacam.app.storage.ClipRecord
import com.cinemacam.app.storage.ClipStore
import com.google.mediapipe.tasks.vision.core.RunningMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

data class ExportOptions(
    val blurStrength: Float = 0.6f,
    val useMulticlassModel: Boolean = true,
    val applyGyroEis: Boolean = false,
    val cropFraction: Float = 0.15f
)

data class ExportProgress(
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val frameIndex: Int = 0,
    val totalFrames: Int = 0,
    val statusText: String = "",
    val resultUri: Uri? = null,
    val error: String? = null
)

/**
 * Fully offline re-blur & gyro-stabilization exporter:
 * Decodes preserved original master MP4 -> OpenGL ES 3.0 (Gyro EIS from gyro.bin ->
 * synchronous MediaPipe VIDEO segmentation -> temporal smoothing + edge refine -> Vogel bokeh)
 * -> Hardware MediaCodec H.264 encoder + lossless original audio track passthrough -> MediaStore Gallery.
 */
class OfflineProcessor(
    private val context: Context,
    private val clipStore: ClipStore
) {
    private val _progress = MutableStateFlow(ExportProgress())
    val progress: StateFlow<ExportProgress> = _progress.asStateFlow()

    private val cancelled = AtomicBoolean(false)

    fun cancel() {
        cancelled.set(true)
        _progress.value = _progress.value.copy(statusText = "Cancelling...")
    }

    fun clearStatus() {
        _progress.value = ExportProgress()
    }

    suspend fun exportClip(clip: ClipRecord, options: ExportOptions): Result<Uri> =
        withContext(Dispatchers.Default) {
            cancelled.set(false)
            val tempOut = File(context.cacheDir, "export_${clip.metadata.clipId}_${System.currentTimeMillis()}.mp4")
            var egl: EglCore? = null
            var glProc: GlFrameProcessor? = null
            var segmenter: PersonSegmenter? = null
            var decoder: MediaCodec? = null
            var encoder: MediaCodec? = null
            var extractor: MediaExtractor? = null
            var muxer: MediaMuxer? = null
            var decodeSt: SurfaceTexture? = null
            var decodeSurface: Surface? = null

            try {
                require(clip.originalVideoFile.exists()) { "Original master video missing" }
                _progress.value = ExportProgress(isRunning = true, statusText = "Analyzing clip...")

                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(clip.originalVideoFile.absolutePath)
                val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 1000L
                val srcW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: clip.metadata.width
                val srcH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: clip.metadata.height
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                retriever.release()

                // Keep export dimensions even and oriented cleanly
                val outW = ((if (rotation == 90 || rotation == 270) srcH else srcW) / 2) * 2
                val outH = ((if (rotation == 90 || rotation == 270) srcW else srcH) / 2) * 2
                val fps = clip.metadata.requestedFps.coerceIn(15, 60)
                val estTotalFrames = ((durationMs / 1000.0) * fps).toInt().coerceAtLeast(1)

                // Load gyro sidecar if requested and available
                val gyroTrack = if (options.applyGyroEis) GyroSidecarReader.read(clip.gyroFile) else null
                val gyroStab = if (gyroTrack != null) {
                    GyroStabilizer(null).apply {
                        gyroTrack.samples.forEach { pushExternalSample(it) }
                    }
                } else null

                val enableBlur = options.blurStrength > 0.01f
                if (enableBlur) {
                    _progress.value = ExportProgress(isRunning = true, statusText = "Loading AI matting model...")
                    val model = if (options.useMulticlassModel) {
                        PersonSegmenter.MODEL_OFFLINE_MULTICLASS
                    } else {
                        PersonSegmenter.MODEL_LIVE_FAST
                    }
                    segmenter = PersonSegmenter(context, modelAsset = model, runningMode = RunningMode.VIDEO)
                    val del = segmenter.initializeSync()
                    if (del == "ERR") error("Failed to initialize MediaPipe segmentation model")
                }

                extractor = MediaExtractor().apply { setDataSource(clip.originalVideoFile.absolutePath) }
                var videoTrackIdx = -1
                var audioTrackIdx = -1
                var videoInFormat: MediaFormat? = null
                var audioInFormat: MediaFormat? = null

                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") && videoTrackIdx < 0) {
                        videoTrackIdx = i; videoInFormat = fmt
                    } else if (mime.startsWith("audio/") && audioTrackIdx < 0) {
                        audioTrackIdx = i; audioInFormat = fmt
                    }
                }
                require(videoTrackIdx >= 0 && videoInFormat != null) { "No video track in clip" }
                extractor.selectTrack(videoTrackIdx)

                val encBitrate = if (outW >= 2160 || outH >= 2160) 28_000_000 else 12_000_000
                val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, encBitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }

                encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                    configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                val encSurface = encoder.createInputSurface()
                encoder.start()

                egl = EglCore(recordable = true)
                val eglEncSurface = egl.createWindowSurface(encSurface)
                egl.makeCurrent(eglEncSurface)

                glProc = GlFrameProcessor(outW, outH).apply { init() }

                val frameAvailable = AtomicBoolean(false)
                decodeSt = SurfaceTexture(glProc.oesTextureId).apply {
                    setOnFrameAvailableListener { frameAvailable.set(true) }
                }
                decodeSurface = Surface(decodeSt)

                val inMime = videoInFormat.getString(MediaFormat.KEY_MIME)!!
                decoder = MediaCodec.createDecoderByType(inMime).apply {
                    configure(videoInFormat, decodeSurface, null, 0)
                    start()
                }

                muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                var outVideoTrack = -1
                var outAudioTrack = -1
                var muxerStarted = false

                val decInfo = MediaCodec.BufferInfo()
                val encInfo = MediaCodec.BufferInfo()
                val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
                var inputDone = false
                var outputDone = false
                var processedFrames = 0

                val startGyroTs = gyroTrack?.firstTimestampNs ?: 0L

                while (!outputDone) {
                    if (cancelled.get()) error("Export cancelled")

                    if (!inputDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val decOutIdx = decoder.dequeueOutputBuffer(decInfo, 10_000L)
                    if (decOutIdx >= 0) {
                        val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val doRender = decInfo.size > 0
                        decoder.releaseOutputBuffer(decOutIdx, doRender)

                        if (doRender) {
                            val deadline = System.currentTimeMillis() + 500
                            while (!frameAvailable.compareAndSet(true, false) && System.currentTimeMillis() < deadline) {
                                Thread.sleep(2)
                            }
                            decodeSt.updateTexImage()
                            decodeSt.getTransformMatrix(texMatrix)

                            val frameTsNs = decInfo.presentationTimeUs * 1000L
                            val rowWarps = if (gyroStab != null && gyroTrack != null) {
                                gyroStab.computeRowWarps(
                                    frameTimestampNs = startGyroTs + frameTsNs,
                                    rsSkewNs = clip.metadata.rollingShutterSkewNs,
                                    cropFraction = options.cropFraction,
                                    sensorOrientationDeg = gyroTrack.sensorOrientationDeg,
                                    isFrontCamera = gyroTrack.isFrontCamera
                                )
                            } else identityRowWarps()

                            egl.makeCurrent(eglEncSurface)
                            glProc.renderStabilized(
                                texMatrix = texMatrix,
                                enableEis = gyroStab != null,
                                cropFraction = options.cropFraction,
                                rowWarps = rowWarps
                            )

                            if (enableBlur && segmenter != null) {
                                val bmp = glProc.readLowResBitmapForMl()
                                val mask = segmenter.segmentVideoFrameSync(bmp, decInfo.presentationTimeUs / 1000L)
                                if (mask != null) {
                                    glProc.uploadRawMask(mask.width, mask.height, mask.alphaBytes)
                                }
                            }

                            glProc.renderBokehPass(
                                enableBlur = enableBlur,
                                blurStrength = options.blurStrength,
                                temporalAlpha = 0.34f // Extra-smooth offline temporal stabilization
                            )
                            glProc.blitFinalToCurrentSurface(outW, outH, flipY = false)
                            egl.setPresentationTime(eglEncSurface, frameTsNs)
                            egl.swapBuffers(eglEncSurface)

                            processedFrames++
                            val pct = (processedFrames.toFloat() / estTotalFrames.toFloat()).coerceIn(0f, 0.96f)
                            _progress.value = ExportProgress(
                                isRunning = true,
                                progress = pct,
                                frameIndex = processedFrames,
                                totalFrames = estTotalFrames,
                                statusText = "Rendering frame $processedFrames / ~$estTotalFrames"
                            )
                        }

                        if (eos) {
                            encoder.signalEndOfInputStream()
                        }
                    }

                    // Drain encoder
                    while (true) {
                        val encOutIdx = encoder.dequeueOutputBuffer(encInfo, if (inputDone) 10_000L else 0L)
                        if (encOutIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (encOutIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxerStarted) {
                                outVideoTrack = muxer.addTrack(encoder.outputFormat)
                                if (audioTrackIdx >= 0 && audioInFormat != null) {
                                    outAudioTrack = muxer.addTrack(audioInFormat)
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                            continue
                        }
                        if (encOutIdx >= 0) {
                            val buf = encoder.getOutputBuffer(encOutIdx)
                            if (buf != null && encInfo.size > 0 && muxerStarted && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                buf.position(encInfo.offset)
                                buf.limit(encInfo.offset + encInfo.size)
                                muxer.writeSampleData(outVideoTrack, buf, encInfo)
                            }
                            val encEos = (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(encOutIdx, false)
                            if (encEos) {
                                outputDone = true
                                break
                            }
                        }
                    }
                }

                // Lossless audio passthrough copy
                if (muxerStarted && outAudioTrack >= 0 && audioTrackIdx >= 0) {
                    _progress.value = _progress.value.copy(progress = 0.97f, statusText = "Muxing synced audio...")
                    val aExtractor = MediaExtractor().apply { setDataSource(clip.originalVideoFile.absolutePath) }
                    aExtractor.selectTrack(audioTrackIdx)
                    val aBuf = ByteBuffer.allocateDirect(256 * 1024)
                    val aInfo = MediaCodec.BufferInfo()
                    while (true) {
                        val size = aExtractor.readSampleData(aBuf, 0)
                        if (size < 0) break
                        aInfo.offset = 0
                        aInfo.size = size
                        aInfo.presentationTimeUs = aExtractor.sampleTime
                        aInfo.flags = aExtractor.sampleFlags
                        muxer.writeSampleData(outAudioTrack, aBuf, aInfo)
                        aExtractor.advance()
                    }
                    aExtractor.release()
                }

                runCatching { muxer.stop() }
                runCatching { muxer.release() }; muxer = null

                _progress.value = _progress.value.copy(progress = 0.99f, statusText = "Saving to Gallery...")
                val tag = buildString {
                    append(clip.metadata.clipId)
                    if (options.applyGyroEis && gyroTrack != null) append("_EIS")
                    if (enableBlur) append("_BLUR${(options.blurStrength * 100).toInt()}")
                }
                val uri = clipStore.exportToGallery(tempOut, tag).getOrThrow()
                _progress.value = ExportProgress(
                    isRunning = false,
                    progress = 1f,
                    frameIndex = processedFrames,
                    totalFrames = processedFrames,
                    statusText = "Exported to Movies/CinemaCam",
                    resultUri = uri
                )
                Result.success(uri)
            } catch (t: Throwable) {
                Log.w(TAG, "Offline export ended with error: ${t.message}")
                val msg = if (cancelled.get()) "Export cancelled" else "Export failed: ${t.message}"
                _progress.value = ExportProgress(isRunning = false, error = msg)
                Result.failure(t)
            } finally {
                runCatching { segmenter?.close() }
                runCatching { decoder?.stop() }
                runCatching { decoder?.release() }
                runCatching { encoder?.stop() }
                runCatching { encoder?.release() }
                runCatching { extractor?.release() }
                runCatching { muxer?.release() }
                runCatching { decodeSurface?.release() }
                runCatching { decodeSt?.release() }
                runCatching { glProc?.release() }
                runCatching { egl?.release() }
                runCatching { tempOut.delete() }
            }
        }

    private fun identityRowWarps(): FloatArray = FloatArray(16 * 4).also { arr ->
        for (i in 0 until 16) {
            arr[i * 4 + 2] = 1f
        }
    }

    companion object {
        private const val TAG = "OfflineProcessor"
    }
}
