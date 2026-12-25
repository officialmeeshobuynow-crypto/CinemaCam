package com.cinemacam.app.recording

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Hardware MediaCodec video (Surface input) + AudioRecord AAC encoder + MediaMuxer
 * for Live Cinema Mode (Gyro EIS and/or Live Blur).
 * Handles Pause/Resume with monotonic PTS offset compensation to keep A/V locked in sync.
 */
class GlVideoAudioRecorder(
    private val outputFile: File,
    val width: Int,
    val height: Int,
    private val fps: Int,
    private val bitrateBps: Int,
    private val includeAudio: Boolean,
    private val onStats: ((durationMs: Long, bytesWritten: Long, audioAmp: Double) -> Unit)? = null
) {
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    var inputSurface: Surface? = null
        private set

    private val muxerLock = Any()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var videoPtsOffsetUs = -1L

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private var pauseStartNs = 0L
    private var totalPausedNs = 0L
    private var firstFrameNs = 0L
    private var lastReportedDurationMs = 0L

    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    @Volatile
    var lastAudioAmplitude: Double = 0.0
        private set

    @SuppressLint("MissingPermission")
    fun start() {
        outputFile.parentFile?.mkdirs()

        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        var audioEnabled = includeAudio
        if (audioEnabled) {
            runCatching {
                val sampleRate = 48_000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = (minBuf * 2).coerceAtLeast(8192)
                val ar = AudioRecord(
                    MediaRecorder.AudioSource.CAMCORDER,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (ar.state != AudioRecord.STATE_INITIALIZED) {
                    ar.release()
                    error("AudioRecord not initialized")
                }
                val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufSize)
                }
                val ac = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
                audioRecord = ar
                audioEncoder = ac
            }.onFailure {
                Log.w(TAG, "Audio init failed, continuing video-only: ${it.message}")
                audioEnabled = false
            }
        }

        running.set(true)
        paused.set(false)
        firstFrameNs = 0L
        totalPausedNs = 0L

        videoDrainThread = Thread({ drainVideoLoop() }, "CinemaCam-VideoDrain").apply { start() }
        if (audioEnabled && audioRecord != null && audioEncoder != null) {
            audioThread = Thread({ runAudioLoop() }, "CinemaCam-AudioEnc").apply { start() }
        }
    }

    fun isPaused(): Boolean = paused.get()

    fun pause() {
        if (!running.get() || paused.get()) return
        pauseStartNs = System.nanoTime()
        paused.set(true)
    }

    fun resume() {
        if (!running.get() || !paused.get()) return
        totalPausedNs += (System.nanoTime() - pauseStartNs).coerceAtLeast(0L)
        paused.set(false)
    }

    /** Computes adjusted monotonic timestamp (ns) for the current video frame, or null if paused. */
    fun nextPresentationTimeNs(rawTimestampNs: Long): Long? {
        if (!running.get() || paused.get()) return null
        if (firstFrameNs == 0L) firstFrameNs = rawTimestampNs
        val adj = (rawTimestampNs - firstFrameNs - totalPausedNs).coerceAtLeast(0L)
        return adj
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        paused.set(false)

        runCatching { videoEncoder?.signalEndOfInputStream() }
        runCatching { audioThread?.join(2000) }
        runCatching { videoDrainThread?.join(3000) }

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }.onFailure { Log.w(TAG, "muxer stop error: ${it.message}") }
            }
            runCatching { muxer?.release() }
            muxer = null
            muxerStarted = false
        }

        runCatching { videoEncoder?.stop() }
        runCatching { videoEncoder?.release() }
        videoEncoder = null

        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null

        runCatching { audioEncoder?.stop() }
        runCatching { audioEncoder?.release() }
        audioEncoder = null

        runCatching { inputSurface?.release() }
        inputSurface = null
    }

    private fun startMuxerIfReadyLocked() {
        if (muxerStarted) return
        val needAudio = audioEncoder != null
        if (videoTrackIndex >= 0 && (!needAudio || audioTrackIndex >= 0)) {
            muxer?.start()
            muxerStarted = true
        }
    }

    private fun drainVideoLoop() {
        val encoder = videoEncoder ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = runCatching { encoder.dequeueOutputBuffer(info, 10_000L) }.getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!running.get()) {
                        // Give encoder a moment to emit EOS
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = muxer?.addTrack(encoder.outputFormat) ?: -1
                            startMuxerIfReadyLocked()
                        }
                    }
                }
                idx >= 0 -> {
                    val buf = encoder.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && videoTrackIndex >= 0) {
                                if (videoPtsOffsetUs < 0L) videoPtsOffsetUs = info.presentationTimeUs
                                info.presentationTimeUs = (info.presentationTimeUs - videoPtsOffsetUs).coerceAtLeast(0L)
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrackIndex, buf, info)

                                val durMs = info.presentationTimeUs / 1000L
                                if (durMs - lastReportedDurationMs >= 200L) {
                                    lastReportedDurationMs = durMs
                                    onStats?.invoke(durMs, outputFile.length(), lastAudioAmplitude)
                                }
                            }
                        }
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(idx, false)
                    if (eos) break
                }
            }
        }
    }

    private fun runAudioLoop() {
        val ar = audioRecord ?: return
        val enc = audioEncoder ?: return
        val pcmBuf = ByteArray(2048)
        val info = MediaCodec.BufferInfo()
        var totalSamples = 0L
        val sampleRate = 48_000.0

        runCatching { ar.startRecording() }.onFailure { return }

        while (running.get()) {
            val read = ar.read(pcmBuf, 0, pcmBuf.size)
            if (read <= 0) continue

            // Compute peak audio amplitude for UI meter
            var peak = 0
            var i = 0
            while (i + 1 < read) {
                val sample = ((pcmBuf[i + 1].toInt() shl 8) or (pcmBuf[i].toInt() and 0xFF)).toShort().toInt()
                val a = abs(sample)
                if (a > peak) peak = a
                i += 2
            }
            lastAudioAmplitude = (peak / 32767.0).coerceIn(0.0, 1.0)

            if (paused.get()) continue

            val inIdx = enc.dequeueInputBuffer(10_000L)
            if (inIdx >= 0) {
                val inBuf = enc.getInputBuffer(inIdx) ?: continue
                inBuf.clear()
                inBuf.put(pcmBuf, 0, read)
                val ptsUs = (totalSamples * 1_000_000.0 / sampleRate).toLong()
                totalSamples += (read / 2)
                enc.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
            }
            drainAudio(enc, info, false)
        }

        // Send EOS to audio encoder
        val eosIdx = enc.dequeueInputBuffer(10_000L)
        if (eosIdx >= 0) {
            val ptsUs = (totalSamples * 1_000_000.0 / sampleRate).toLong()
            enc.queueInputBuffer(eosIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainAudio(enc, info, true)
    }

    private fun drainAudio(enc: MediaCodec, info: MediaCodec.BufferInfo, waitEos: Boolean) {
        while (true) {
            val outIdx = runCatching { enc.dequeueOutputBuffer(info, if (waitEos) 10_000L else 0L) }
                .getOrDefault(MediaCodec.INFO_TRY_AGAIN_LATER)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!waitEos) break
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (audioTrackIndex < 0) {
                            audioTrackIndex = muxer?.addTrack(enc.outputFormat) ?: -1
                            startMuxerIfReadyLocked()
                        }
                    }
                }
                outIdx >= 0 -> {
                    val buf = enc.getOutputBuffer(outIdx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted && audioTrackIndex >= 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer?.writeSampleData(audioTrackIndex, buf, info)
                            }
                        }
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    enc.releaseOutputBuffer(outIdx, false)
                    if (eos) break
                }
            }
        }
    }

    companion object {
        private const val TAG = "GlVideoAudioRecorder"
    }
}
