package com.cinemacam.app.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.LinkedBlockingQueue
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

data class GyroSample(
    val timestampNs: Long,
    val wx: Float,
    val wy: Float,
    val wz: Float,
    val rsSkewNs: Long = 0L
)

data class UnitQuat(val w: Float, val x: Float, val y: Float, val z: Float) {
    fun normalized(): UnitQuat {
        val n = sqrt(w * w + x * x + y * y + z * z)
        return if (n > 1e-8f) UnitQuat(w / n, x / n, y / n, z / n) else IDENTITY
    }

    fun conjugate(): UnitQuat = UnitQuat(w, -x, -y, -z)

    operator fun times(o: UnitQuat): UnitQuat = UnitQuat(
        w = w * o.w - x * o.x - y * o.y - z * o.z,
        x = w * o.x + x * o.w + y * o.z - z * o.y,
        y = w * o.y - x * o.z + y * o.w + z * o.x,
        z = w * o.z + x * o.y - y * o.x + z * o.w
    )

    fun toSmallAngleAxis(): FloatArray {
        val q = if (w < 0f) UnitQuat(-w, -x, -y, -z) else this
        val sinHalf = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        if (sinHalf < 1e-6f) return floatArrayOf(0f, 0f, 0f)
        val angle = 2f * kotlin.math.atan2(sinHalf, q.w.coerceIn(-1f, 1f))
        val inv = angle / sinHalf
        return floatArrayOf(q.x * inv, q.y * inv, q.z * inv)
    }

    companion object {
        val IDENTITY = UnitQuat(1f, 0f, 0f, 0f)

        fun fromOmegaDt(wx: Float, wy: Float, wz: Float, dtSec: Float): UnitQuat {
            val mag = sqrt(wx * wx + wy * wy + wz * wz)
            val halfAngle = 0.5f * mag * dtSec
            if (halfAngle < 1e-7f) {
                return UnitQuat(1f, 0.5f * wx * dtSec, 0.5f * wy * dtSec, 0.5f * wz * dtSec).normalized()
            }
            val s = sin(halfAngle) / mag
            return UnitQuat(cos(halfAngle), wx * s, wy * s, wz * s).normalized()
        }

        fun slerp(a: UnitQuat, bIn: UnitQuat, t: Float): UnitQuat {
            var dot = a.w * bIn.w + a.x * bIn.x + a.y * bIn.y + a.z * bIn.z
            val b = if (dot < 0f) {
                dot = -dot
                UnitQuat(-bIn.w, -bIn.x, -bIn.y, -bIn.z)
            } else bIn
            if (dot > 0.9995f) {
                return UnitQuat(
                    a.w + t * (b.w - a.w),
                    a.x + t * (b.x - a.x),
                    a.y + t * (b.y - a.y),
                    a.z + t * (b.z - a.z)
                ).normalized()
            }
            val theta0 = kotlin.math.acos(dot.coerceIn(-1f, 1f))
            val theta = theta0 * t
            val sinTheta = sin(theta)
            val sinTheta0 = sin(theta0)
            val s0 = cos(theta) - dot * sinTheta / sinTheta0
            val s1 = sinTheta / sinTheta0
            return UnitQuat(
                s0 * a.w + s1 * b.w,
                s0 * a.x + s1 * b.x,
                s0 * a.y + s1 * b.y,
                s0 * a.z + s1 * b.z
            ).normalized()
        }
    }
}

/**
 * Synchronized gyroscope orientation integrator, walking path smoother, and rolling-shutter
 * strip solver. Outputs 16 horizontal-strip UV corrections packed as [du, dv, cosR, sinR].
 */
class GyroStabilizer(context: Context? = null) : SensorEventListener {

    private val sensorManager: SensorManager? =
        context?.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gyroSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val ringCapacity = 512
    private val ring = arrayOfNulls<GyroSample>(ringCapacity)
    private val ringQuats = arrayOfNulls<UnitQuat>(ringCapacity)
    private var ringHead = 0
    private var ringCount = 0
    private val lock = Any()

    private var rawQuat = UnitQuat.IDENTITY
    private var smoothQuat = UnitQuat.IDENTITY
    private var lastSampleTsNs = 0L

    @Volatile
    private var latestRsSkewNs: Long = 20_000_000L // Conservative fallback: 20 ms

    @Volatile
    private var sidecarWriter: GyroSidecarWriter? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    fun start() {
        val sm = sensorManager ?: return
        val g = gyroSensor ?: return
        if (isRunning) return
        reset()
        val ok = runCatching {
            sm.registerListener(this, g, SensorManager.SENSOR_DELAY_FASTEST)
        }.getOrElse {
            // Fallback to 200 Hz (5000 us) or SENSOR_DELAY_GAME if OEM blocks fastest rate
            runCatching { sm.registerListener(this, g, 5000) }.getOrElse {
                runCatching { sm.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME) }.getOrDefault(false)
            }
        }
        isRunning = ok
    }

    fun stop() {
        if (!isRunning) return
        sensorManager?.unregisterListener(this)
        isRunning = false
    }

    fun reset() {
        synchronized(lock) {
            ring.fill(null)
            ringQuats.fill(null)
            ringHead = 0
            ringCount = 0
            rawQuat = UnitQuat.IDENTITY
            smoothQuat = UnitQuat.IDENTITY
            lastSampleTsNs = 0L
        }
    }

    fun updateRollingShutterSkew(skewNs: Long) {
        if (skewNs in 1_000_000L..60_000_000L) {
            latestRsSkewNs = skewNs
        }
    }

    fun attachSidecarWriter(writer: GyroSidecarWriter?) {
        sidecarWriter = writer
    }

    fun pushExternalSample(sample: GyroSample) {
        recordSample(sample)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val sample = GyroSample(
            timestampNs = event.timestamp,
            wx = event.values[0],
            wy = event.values[1],
            wz = event.values[2],
            rsSkewNs = latestRsSkewNs
        )
        recordSample(sample)
        sidecarWriter?.enqueue(sample)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun recordSample(sample: GyroSample) {
        synchronized(lock) {
            if (lastSampleTsNs != 0L) {
                val dtNs = sample.timestampNs - lastSampleTsNs
                if (dtNs in 1L..100_000_000L) {
                    val dtSec = dtNs * 1e-9f
                    rawQuat = (rawQuat * UnitQuat.fromOmegaDt(sample.wx, sample.wy, sample.wz, dtSec)).normalized()
                }
            }
            lastSampleTsNs = sample.timestampNs
            ring[ringHead] = sample
            ringQuats[ringHead] = rawQuat
            ringHead = (ringHead + 1) % ringCapacity
            if (ringCount < ringCapacity) ringCount++
        }
    }

    /**
     * Computes 16-row warp correction uniforms packed as float[64] = 16 * vec4(du, dv, cosR, sinR).
     * Guaranteed clamped within the safe crop margin so no black borders ever appear.
     */
    fun computeRowWarps(
        frameTimestampNs: Long,
        rsSkewNs: Long,
        cropFraction: Float,
        sensorOrientationDeg: Int,
        isFrontCamera: Boolean,
        fovRadX: Float = 1.15f, // ~66 deg horizontal FOV default
        fovRadY: Float = 1.75f  // vertical FOV in portrait 9:16
    ): FloatArray {
        val out = FloatArray(NUM_STRIPS * 4)
        for (i in 0 until NUM_STRIPS) {
            out[i * 4 + 2] = 1f // cosR
            out[i * 4 + 3] = 0f // sinR
        }

        val effectiveRs = if (rsSkewNs in 1_000_000L..60_000_000L) rsSkewNs else latestRsSkewNs
        val safeMaxShift = (cropFraction.coerceIn(0.08f, 0.24f) * 0.44f)

        synchronized(lock) {
            if (ringCount < 2) return out
            val centerQ = queryQuatLocked(frameTimestampNs) ?: return out
            val centerSample = queryLatestSampleLocked()
            val omegaMag = if (centerSample != null) {
                hypot(hypot(centerSample.wx, centerSample.wy), centerSample.wz)
            } else 0f

            // Adaptive smoothing: strong damping when walking, faster follow during intentional pans
            val alpha = when {
                omegaMag > 1.8f -> 0.24f
                omegaMag > 0.9f -> 0.14f
                else -> 0.065f
            }
            smoothQuat = UnitQuat.slerp(smoothQuat, centerQ, alpha)

            val orientRad = Math.toRadians(sensorOrientationDeg.toDouble()).toFloat()
            val cosO = cos(orientRad)
            val sinO = sin(orientRad)
            val frontSign = if (isFrontCamera) -1f else 1f

            for (row in 0 until NUM_STRIPS) {
                val frac = (row + 0.5f) / NUM_STRIPS.toFloat() - 0.5f
                val rowTs = frameTimestampNs + (frac * effectiveRs).toLong()
                val qRow = queryQuatLocked(rowTs) ?: centerQ
                val qCorr = (smoothQuat.conjugate() * qRow).normalized()
                val rotVec = qCorr.toSmallAngleAxis()

                // Map device gyro axes (X right, Y up, Z out) into rotated camera UV space
                val rx = rotVec[0]
                val ry = rotVec[1]
                val rz = rotVec[2]

                val camPitch = cosO * rx + sinO * ry
                val camYaw = -sinO * rx + cosO * ry

                var du = (camYaw / fovRadX) * frontSign
                var dv = (camPitch / fovRadY)
                val roll = (rz * 0.85f * frontSign).coerceIn(-0.08f, 0.08f)

                // Softly pull back if nearing crop limit to prevent hard clamping hits
                du = (du).coerceIn(-safeMaxShift, safeMaxShift)
                dv = (dv).coerceIn(-safeMaxShift, safeMaxShift)

                // Pull smooth path slightly toward raw if saturated so panning stays natural
                if (abs(du) >= safeMaxShift * 0.92f || abs(dv) >= safeMaxShift * 0.92f) {
                    smoothQuat = UnitQuat.slerp(smoothQuat, qRow, 0.18f)
                }

                out[row * 4] = du
                out[row * 4 + 1] = dv
                out[row * 4 + 2] = cos(roll)
                out[row * 4 + 3] = sin(roll)
            }
        }
        return out
    }

    private fun queryLatestSampleLocked(): GyroSample? {
        if (ringCount == 0) return null
        val idx = (ringHead - 1 + ringCapacity) % ringCapacity
        return ring[idx]
    }

    private fun queryQuatLocked(tsNs: Long): UnitQuat? {
        if (ringCount == 0) return null
        val oldestIdx = (ringHead - ringCount + ringCapacity) % ringCapacity
        val newestIdx = (ringHead - 1 + ringCapacity) % ringCapacity
        val oldest = ring[oldestIdx] ?: return null
        val newest = ring[newestIdx] ?: return null
        if (tsNs <= oldest.timestampNs) return ringQuats[oldestIdx]
        if (tsNs >= newest.timestampNs) return ringQuats[newestIdx]

        var prevIdx = oldestIdx
        for (i in 1 until ringCount) {
            val idx = (oldestIdx + i) % ringCapacity
            val s = ring[idx] ?: continue
            if (s.timestampNs >= tsNs) {
                val prev = ring[prevIdx] ?: return ringQuats[idx]
                val q0 = ringQuats[prevIdx] ?: return ringQuats[idx]
                val q1 = ringQuats[idx] ?: return q0
                val span = (s.timestampNs - prev.timestampNs).coerceAtLeast(1L)
                val t = ((tsNs - prev.timestampNs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                return UnitQuat.slerp(q0, q1, t)
            }
            prevIdx = idx
        }
        return ringQuats[newestIdx]
    }

    companion object {
        const val NUM_STRIPS = 16
    }
}

/**
 * Asynchronous binary sidecar writer for clean 4K / 1080p clips so offline gyro stabilization
 * can run with exact recorded sensor samples and rolling shutter skew.
 */
class GyroSidecarWriter(
    private val file: File,
    private val sensorOrientationDeg: Int,
    private val isFrontCamera: Boolean
) {
    private val queue = LinkedBlockingQueue<GyroSample>(4096)
    @Volatile private var running = true
    private var sampleCount = 0

    private val thread = Thread({
        runCatching {
            file.parentFile?.mkdirs()
            DataOutputStream(BufferedOutputStream(FileOutputStream(file), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeInt(sensorOrientationDeg)
                out.writeInt(if (isFrontCamera) 1 else 0)
                while (running || queue.isNotEmpty()) {
                    val sample = queue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    out.writeLong(sample.timestampNs)
                    out.writeFloat(sample.wx)
                    out.writeFloat(sample.wy)
                    out.writeFloat(sample.wz)
                    out.writeInt(sample.rsSkewNs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
                    sampleCount++
                }
                out.flush()
            }
        }
    }, "CinemaCam-GyroWriter").apply { isDaemon = true; start() }

    fun enqueue(sample: GyroSample) {
        if (running) queue.offer(sample)
    }

    fun close(): Int {
        running = false
        runCatching { thread.join(1500) }
        return sampleCount
    }

    companion object {
        const val MAGIC = 0x43434759 // "CCGY"
        const val VERSION = 1
    }
}

data class GyroTrack(
    val sensorOrientationDeg: Int,
    val isFrontCamera: Boolean,
    val samples: List<GyroSample>
) {
    val firstTimestampNs: Long get() = samples.firstOrNull()?.timestampNs ?: 0L
}

object GyroSidecarReader {
    fun read(file: File): GyroTrack? {
        if (!file.exists() || file.length() < 16L) return null
        return runCatching {
            DataInputStream(BufferedInputStream(FileInputStream(file), 64 * 1024)).use { input ->
                val magic = input.readInt()
                if (magic != GyroSidecarWriter.MAGIC) return@use null
                val version = input.readInt()
                if (version != GyroSidecarWriter.VERSION) return@use null
                val orient = input.readInt()
                val isFront = input.readInt() == 1
                val list = ArrayList<GyroSample>(4096)
                while (input.available() >= 24) {
                    val ts = input.readLong()
                    val wx = input.readFloat()
                    val wy = input.readFloat()
                    val wz = input.readFloat()
                    val rs = input.readInt().toLong()
                    list.add(GyroSample(ts, wx, wy, wz, rs))
                }
                if (list.size < 2) null else GyroTrack(orient, isFront, list)
            }
        }.getOrNull()
    }
}
