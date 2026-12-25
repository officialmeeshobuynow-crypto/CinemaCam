package com.cinemacam.app.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaRecorder
import android.os.Build
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.DynamicRange
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.Recorder
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withTimeoutOrNull

enum class LensSide(val label: String, val facing: Int) {
    BACK("Back", CameraSelector.LENS_FACING_BACK),
    FRONT("Front", CameraSelector.LENS_FACING_FRONT)
}

enum class VideoResolution(val label: String, val quality: Quality, val nominalSize: Size) {
    UHD_4K("4K", Quality.UHD, Size(3840, 2160)),
    FHD_1080P("1080p", Quality.FHD, Size(1920, 1080)),
    HD_720P("720p", Quality.HD, Size(1280, 720)),
    SD_480P("480p", Quality.SD, Size(720, 480));

    companion object {
        fun fromQuality(q: Quality): VideoResolution? = entries.firstOrNull { it.quality == q }
    }
}

data class VideoProfile(
    val resolution: VideoResolution,
    val exactSize: Size,
    val maxReportedFps: Double,
    val supportedFps: List<Int>,
    val fixedFpsRanges: Map<Int, Range<Int>>
)

data class SensorTimingReport(
    val timestampSource: String,
    val isRealtimeClock: Boolean,
    val hasGyroscope: Boolean,
    val gyroMaxHz: Float,
    val hasUncalibratedGyro: Boolean,
    val hasIntrinsics: Boolean,
    val hasDistortion: Boolean,
    val focalLengthMm: FloatArray,
    val sensorOrientationDeg: Int
) {
    val gyroEisReady: Boolean
        get() = isRealtimeClock && (hasGyroscope || hasUncalibratedGyro) && gyroMaxHz >= 100f
}

data class ExtensionSupport(
    val name: String,
    val availableOnPreviewAndPhoto: Boolean,
    val appliesToVideo: Boolean = false
)

data class CameraDeviceReport(
    val cameraId: String,
    val lensSide: LensSide,
    val hardwareLevel: String,
    val isLogicalMultiCamera: Boolean,
    val physicalCameraIds: List<String>,
    val hasOis: Boolean,
    val hasBuiltinVideoEis: Boolean,
    val hasPreviewStabilization: Boolean,
    val cameraXStabilizationSupported: Boolean,
    val hasDepthOutput: Boolean,
    val depthSizes: List<Size>,
    val hasFlashUnit: Boolean,
    val supportsAeLock: Boolean,
    val supportsAwbLock: Boolean,
    val maxAfRegions: Int,
    val maxAeRegions: Int,
    val minZoomRatio: Float,
    val maxZoomRatio: Float,
    val dynamicRanges: List<String>,
    val allAeFpsRanges: List<Range<Int>>,
    val rawVideoSizes: List<Size>,
    val videoProfiles: List<VideoProfile>,
    val extensions: List<ExtensionSupport>,
    val timing: SensorTimingReport
) {
    fun supportedResolutions(): List<VideoResolution> = videoProfiles.map { it.resolution }

    fun supportedFpsFor(resolution: VideoResolution): List<Int> =
        videoProfiles.firstOrNull { it.resolution == resolution }?.supportedFps ?: emptyList()

    fun bestFpsRangeFor(resolution: VideoResolution, fps: Int): Range<Int>? =
        videoProfiles.firstOrNull { it.resolution == resolution }?.fixedFpsRanges?.get(fps)

    fun toDiagnosticText(): String = buildString {
        appendLine("=== ${lensSide.label} Camera (id=$cameraId) ===")
        appendLine("Hardware level : $hardwareLevel | Logical multi-cam: $isLogicalMultiCamera ${if (physicalCameraIds.isNotEmpty()) "(phys=$physicalCameraIds)" else ""}")
        appendLine("OIS            : ${yesNo(hasOis)}")
        appendLine("Built-in EIS   : ${yesNo(hasBuiltinVideoEis)} (CameraX isStabilizationSupported=${yesNo(cameraXStabilizationSupported)})")
        appendLine("Preview Stab   : ${yesNo(hasPreviewStabilization)}")
        appendLine("Depth Output   : ${yesNo(hasDepthOutput)}${if (depthSizes.isNotEmpty()) " sizes=${depthSizes.take(3).joinToString { "${it.width}x${it.height}" }}" else ""}")
        appendLine("Flash / Torch  : ${yesNo(hasFlashUnit)} | Zoom: ${"%.1f".format(minZoomRatio)}x–${"%.1f".format(maxZoomRatio)}x")
        appendLine("Locks / Meter  : AE lock=${yesNo(supportsAeLock)}, AWB lock=${yesNo(supportsAwbLock)}, AF reg=$maxAfRegions, AE reg=$maxAeRegions")
        appendLine("Dynamic Ranges : ${dynamicRanges.joinToString()}")
        appendLine("AE FPS Ranges  : ${allAeFpsRanges.joinToString { "[${it.lower}-${it.upper}]" }}")
        appendLine("Video Profiles :")
        videoProfiles.forEach { p ->
            appendLine("  • ${p.resolution.label} (${p.exactSize.width}x${p.exactSize.height}) max=${"%.1f".format(p.maxReportedFps)}fps | fps=${p.supportedFps}")
        }
        appendLine("Gyro EIS Ready : ${yesNo(timing.gyroEisReady)}")
        appendLine("  • Timestamp  : ${timing.timestampSource} (realtime=${yesNo(timing.isRealtimeClock)})")
        appendLine("  • Gyro       : cal=${yesNo(timing.hasGyroscope)} (${timing.gyroMaxHz.toInt()} Hz), uncal=${yesNo(timing.hasUncalibratedGyro)}")
        appendLine("  • Calibration: intrinsics=${yesNo(timing.hasIntrinsics)}, distortion=${yesNo(timing.hasDistortion)}, orient=${timing.sensorOrientationDeg}°")
        appendLine("  • Focal mm   : ${timing.focalLengthMm.joinToString { "%.2f".format(it) }}")
        appendLine("Vendor Ext (Preview/Photo ONLY, NOT Video):")
        val availExt = extensions.filter { it.availableOnPreviewAndPhoto }.map { it.name }
        appendLine("  • ${if (availExt.isEmpty()) "Pending / None" else availExt.joinToString()}")
    }

    private fun yesNo(v: Boolean): String = if (v) "YES" else "NO"
}

data class DeviceCapabilitiesReport(
    val deviceModel: String,
    val androidVersion: String,
    val cameras: Map<LensSide, CameraDeviceReport>
) {
    fun toFullDiagnosticText(): String = buildString {
        appendLine("CinemaCam Capability Report")
        appendLine("Device  : $deviceModel")
        appendLine("Android : $androidVersion")
        appendLine()
        cameras.values.forEach {
            appendLine(it.toDiagnosticText())
            appendLine()
        }
    }.trimEnd()
}

class CameraCapabilityInspector(private val context: Context) {

    /**
     * Fast, non-blocking Camera2/CameraX inspection. Intentionally skips vendor
     * ExtensionsManager so buggy OEM extension HALs can never block camera startup.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun inspectFast(cameraProvider: ProcessCameraProvider): DeviceCapabilitiesReport {
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val gyroUncal = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
        val gyroMaxHz = gyro?.let { if (it.minDelay > 0) 1_000_000f / it.minDelay else 0f } ?: 0f

        val reports = linkedMapOf<LensSide, CameraDeviceReport>()

        for (side in LensSide.entries) {
            val selector = CameraSelector.Builder().requireLensFacing(side.facing).build()
            val hasCamera = runCatching { cameraProvider.hasCamera(selector) }.getOrDefault(false)
            if (!hasCamera) continue

            val cameraInfo = findPrimaryCameraInfo(cameraProvider, side.facing) ?: continue
            val cameraId = runCatching { Camera2CameraInfo.from(cameraInfo).cameraId }.getOrNull() ?: continue
            val chars = runCatching { cameraManager.getCameraCharacteristics(cameraId) }.getOrNull() ?: continue

            val hwLevelInt = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            val hwLevel = when (hwLevelInt) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
                else -> "UNKNOWN($hwLevelInt)"
            }

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val isLogicalMulti = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            val physIds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching { chars.physicalCameraIds.sorted() }.getOrDefault(emptyList())
            } else emptyList()

            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val hasOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

            val eisModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
            val hasVideoEis = eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON)
            val hasPreviewStab = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                eisModes.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION)

            val videoCaps = runCatching { Recorder.getVideoCapabilities(cameraInfo) }.getOrNull()
            val cameraXStab = runCatching { videoCaps?.isStabilizationSupported ?: false }.getOrDefault(false)

            val hasDepth = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val depthSizes = if (hasDepth && map != null) {
                runCatching { map.getOutputSizes(ImageFormat.DEPTH16)?.toList().orEmpty() }.getOrDefault(emptyList())
            } else emptyList()

            val aeFpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.toList().orEmpty()
                .sortedWith(compareBy({ it.upper }, { it.lower }))

            val rawVideoSizes = runCatching {
                map?.getOutputSizes(MediaRecorder::class.java)?.toList().orEmpty()
            }.getOrDefault(emptyList())
                .sortedByDescending { it.width.toLong() * it.height.toLong() }

            val supportedQualities = runCatching {
                videoCaps?.getSupportedQualities(DynamicRange.SDR).orEmpty()
            }.getOrDefault(emptyList())
            val targetFpsCandidates = listOf(24, 30, 60)

            val videoProfiles = VideoResolution.entries.mapNotNull { res ->
                if (supportedQualities.isNotEmpty() && !supportedQualities.contains(res.quality)) {
                    return@mapNotNull null
                }
                if (supportedQualities.isEmpty() && res != VideoResolution.FHD_1080P && res != VideoResolution.HD_720P) {
                    return@mapNotNull null
                }

                val exactSize = rawVideoSizes.firstOrNull {
                    (it.width == res.nominalSize.width && it.height == res.nominalSize.height) ||
                        (it.height == res.nominalSize.width && it.width == res.nominalSize.height)
                } ?: res.nominalSize

                val minDurationNs = runCatching {
                    map?.getOutputMinFrameDuration(MediaRecorder::class.java, exactSize) ?: 0L
                }.getOrDefault(0L)
                val maxReportedFps = if (minDurationNs > 0L) {
                    1_000_000_000.0 / minDurationNs.toDouble()
                } else {
                    aeFpsRanges.maxOfOrNull { it.upper.toDouble() } ?: 30.0
                }

                val fixedRanges = linkedMapOf<Int, Range<Int>>()
                for (fps in targetFpsCandidates) {
                    if (maxReportedFps + 0.5 < fps) continue
                    val exact = aeFpsRanges.firstOrNull { it.lower == fps && it.upper == fps }
                    val covering = aeFpsRanges
                        .filter { it.upper == fps && it.lower <= fps }
                        .maxByOrNull { it.lower }
                    val chosen = exact ?: covering
                    if (chosen != null) fixedRanges[fps] = chosen
                }

                if (fixedRanges.isEmpty()) {
                    val fallback = aeFpsRanges.firstOrNull { it.upper >= 30 } ?: aeFpsRanges.firstOrNull()
                    if (fallback != null) fixedRanges[30] = fallback
                }
                if (fixedRanges.isEmpty()) return@mapNotNull null

                VideoProfile(
                    resolution = res,
                    exactSize = exactSize,
                    maxReportedFps = maxReportedFps,
                    supportedFps = fixedRanges.keys.toList(),
                    fixedFpsRanges = fixedRanges
                )
            }.ifEmpty {
                listOf(
                    VideoProfile(
                        resolution = VideoResolution.FHD_1080P,
                        exactSize = Size(1920, 1080),
                        maxReportedFps = 30.0,
                        supportedFps = listOf(30),
                        fixedFpsRanges = mapOf(30 to Range(30, 30))
                    )
                )
            }

            val dynamicRanges = runCatching {
                videoCaps?.supportedDynamicRanges?.map { dr ->
                    when (dr) {
                        DynamicRange.SDR -> "SDR"
                        DynamicRange.HLG_10_BIT -> "HLG10"
                        DynamicRange.HDR10_10_BIT -> "HDR10"
                        DynamicRange.HDR10_PLUS_10_BIT -> "HDR10+"
                        DynamicRange.DOLBY_VISION_8_BIT -> "DV8"
                        DynamicRange.DOLBY_VISION_10_BIT -> "DV10"
                        else -> "DR(${dr.encoding}/${dr.bitDepth}b)"
                    }
                }.orEmpty().ifEmpty { listOf("SDR") }
            }.getOrDefault(listOf("SDR"))

            val tsSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            val isRealtime = tsSource == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
            val tsName = when (tsSource) {
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
                else -> "OTHER($tsSource)"
            }

            val hasIntrinsics = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) != null
            val hasDistortion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                chars.get(CameraCharacteristics.LENS_DISTORTION) != null
            } else {
                @Suppress("DEPRECATION")
                chars.get(CameraCharacteristics.LENS_RADIAL_DISTORTION) != null
            }
            val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS) ?: FloatArray(0)
            val sensorOrient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val zoomState = cameraInfo.zoomState.value

            reports[side] = CameraDeviceReport(
                cameraId = cameraId,
                lensSide = side,
                hardwareLevel = hwLevel,
                isLogicalMultiCamera = isLogicalMulti,
                physicalCameraIds = physIds,
                hasOis = hasOis,
                hasBuiltinVideoEis = hasVideoEis,
                hasPreviewStabilization = hasPreviewStab,
                cameraXStabilizationSupported = cameraXStab,
                hasDepthOutput = hasDepth,
                depthSizes = depthSizes,
                hasFlashUnit = cameraInfo.hasFlashUnit(),
                supportsAeLock = chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true,
                supportsAwbLock = chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true,
                maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0,
                maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0,
                minZoomRatio = zoomState?.minZoomRatio ?: 1f,
                maxZoomRatio = zoomState?.maxZoomRatio ?: 1f,
                dynamicRanges = dynamicRanges,
                allAeFpsRanges = aeFpsRanges,
                rawVideoSizes = rawVideoSizes,
                videoProfiles = videoProfiles,
                extensions = emptyList(),
                timing = SensorTimingReport(
                    timestampSource = tsName,
                    isRealtimeClock = isRealtime,
                    hasGyroscope = gyro != null,
                    gyroMaxHz = gyroMaxHz,
                    hasUncalibratedGyro = gyroUncal != null,
                    hasIntrinsics = hasIntrinsics,
                    hasDistortion = hasDistortion,
                    focalLengthMm = focalLengths,
                    sensorOrientationDeg = sensorOrient
                )
            )
        }

        return DeviceCapabilitiesReport(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})",
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            cameras = reports
        )
    }

    /**
     * Queries vendor Extensions asynchronously with a strict timeout so hanging OEM HALs
     * never stall the camera preview.
     */
    suspend fun inspectExtensions(
        cameraProvider: ProcessCameraProvider,
        baseReport: DeviceCapabilitiesReport
    ): DeviceCapabilitiesReport {
        val extensionsManager = withTimeoutOrNull(2500L) {
            runCatching { ExtensionsManager.getInstanceAsync(context, cameraProvider).await() }.getOrNull()
        } ?: return baseReport

        val updated = linkedMapOf<LensSide, CameraDeviceReport>()
        for ((side, cam) in baseReport.cameras) {
            val selector = CameraSelector.Builder().requireLensFacing(side.facing).build()
            val exts = listOf(
                "AUTO" to ExtensionMode.AUTO,
                "HDR" to ExtensionMode.HDR,
                "NIGHT" to ExtensionMode.NIGHT,
                "BOKEH" to ExtensionMode.BOKEH,
                "FACE_RETOUCH" to ExtensionMode.FACE_RETOUCH
            ).map { (name, mode) ->
                val avail = runCatching {
                    extensionsManager.isExtensionAvailable(selector, mode)
                }.getOrDefault(false)
                ExtensionSupport(name = name, availableOnPreviewAndPhoto = avail, appliesToVideo = false)
            }
            updated[side] = cam.copy(extensions = exts)
        }
        return baseReport.copy(cameras = updated)
    }

    private fun findPrimaryCameraInfo(
        cameraProvider: ProcessCameraProvider,
        lensFacing: Int
    ): CameraInfo? = cameraProvider.availableCameraInfos.firstOrNull { it.lensFacing == lensFacing }
}
