package com.cinemacam.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.MirrorMode
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.cinemacam.app.gl.GlLiveRenderer
import com.cinemacam.app.offline.ExportOptions
import com.cinemacam.app.offline.ExportProgress
import com.cinemacam.app.offline.OfflineProcessor
import com.cinemacam.app.stabilization.GyroSidecarWriter
import com.cinemacam.app.stabilization.GyroStabilizer
import com.cinemacam.app.storage.ClipMetadata
import com.cinemacam.app.storage.ClipRecord
import com.cinemacam.app.storage.ClipStore
import com.cinemacam.app.storage.MasterClipHandle
import com.cinemacam.app.telemetry.ThermalLevel
import com.cinemacam.app.telemetry.ThermalMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class RecordingPhase { IDLE, COUNTDOWN, STARTING, RECORDING, PAUSED, FINALIZING, EXPORTING }

enum class StabilizationMode(val label: String) {
    OFF("Off"),
    STANDARD("Standard"),
    WALKING("Walking")
}

data class CameraUiState(
    val isReady: Boolean = false,
    val capabilities: DeviceCapabilitiesReport? = null,
    val activeLens: LensSide = LensSide.BACK,
    val activeResolution: VideoResolution = VideoResolution.FHD_1080P,
    val activeFps: Int = 30,
    val activeFpsRangeLabel: String = "30",
    val stabilizationMode: StabilizationMode = StabilizationMode.STANDARD,
    val activeStabilizationLabel: String = "Off",
    val liveBlurEnabled: Boolean = false,
    val blurStrength: Float = 0.65f,
    val eisCropPercent: Int = 15,
    val mlDelegateLabel: String = "INIT",
    val torchEnabled: Boolean = false,
    val aeLocked: Boolean = false,
    val awbLocked: Boolean = false,
    val gridEnabled: Boolean = false,
    val timerSeconds: Int = 0,
    val countdownRemaining: Int = 0,
    val zoomRatio: Float = 1f,
    val thermalLevel: ThermalLevel = ThermalLevel.NORMAL,
    val recordingPhase: RecordingPhase = RecordingPhase.IDLE,
    val recordedDurationMs: Long = 0L,
    val recordedBytes: Long = 0L,
    val audioAmplitude: Double = 0.0,
    val freeStorageMb: Long = 0L,
    val lastRollingShutterSkewMs: Double = 0.0,
    val lastExposureMs: Double = 0.0,
    val measuredFps: Double = 0.0,
    val lastSavedGalleryUri: Uri? = null,
    val savedClips: List<ClipRecord> = emptyList(),
    val statusMessage: String? = null,
    val errorMessage: String? = null
) {
    val activeCameraReport: CameraDeviceReport?
        get() = capabilities?.cameras?.get(activeLens)

    val supportedResolutions: List<VideoResolution>
        get() = activeCameraReport?.supportedResolutions().orEmpty()

    val supportedFpsForActiveRes: List<Int>
        get() = activeCameraReport?.supportedFpsFor(activeResolution).orEmpty()

    val useGlPipeline: Boolean
        get() = liveBlurEnabled || (stabilizationMode == StabilizationMode.WALKING && shouldUseGyroEis())

    fun shouldUseGyroEis(): Boolean {
        val cam = activeCameraReport ?: return false
        return cam.timing.gyroEisReady && (!cam.hasPreviewStabilization && !cam.hasBuiltinVideoEis || liveBlurEnabled)
    }
}

class CameraController(
    private val context: Context,
    val clipStore: ClipStore = ClipStore(context)
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private val _uiState = MutableStateFlow(CameraUiState(statusMessage = "Opening camera..."))
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    val thermalMonitor = ThermalMonitor(context)
    val gyroStabilizer = GyroStabilizer(context)
    val offlineProcessor = OfflineProcessor(context, clipStore)

    val glRenderer = GlLiveRenderer(
        context = context,
        gyroStabilizer = gyroStabilizer,
        onDelegateChanged = { del -> _uiState.update { it.copy(mlDelegateLabel = del) } },
        onRenderFps = { fps ->
            if (_uiState.value.useGlPipeline) {
                _uiState.update { it.copy(measuredFps = fps) }
            }
        },
        onError = { msg ->
            _uiState.update { it.copy(errorMessage = msg) }
        }
    )

    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var activeHandle: MasterClipHandle? = null
    private var activeGyroWriter: GyroSidecarWriter? = null
    private var currentPreviewView: PreviewView? = null
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var countdownJob: Job? = null
    private var exportJob: Job? = null

    private val lastRollingShutterSkewNs = AtomicLong(20_000_000L)
    private val lastMetricsUiPushNs = AtomicLong(0L)
    private val previewFrameCount = AtomicLong(0L)

    init {
        thermalMonitor.start()
        scope.launch {
            thermalMonitor.level.collect { lvl ->
                val prev = _uiState.value.thermalLevel
                _uiState.update { it.copy(thermalLevel = lvl) }
                if (lvl.severity > prev.severity) {
                    handleThermalEscalation(lvl)
                }
            }
        }
    }

    suspend fun initialize(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        currentLifecycleOwner = lifecycleOwner
        currentPreviewView = previewView
        refreshFreeStorage()
        refreshSavedClips()

        _uiState.update { it.copy(statusMessage = "Initializing camera...", errorMessage = null) }

        try {
            val provider = cameraProvider ?: withTimeoutOrNull(10_000L) {
                ProcessCameraProvider.getInstance(context).await()
            }?.also {
                cameraProvider = it
            } ?: error("CameraX provider timed out (try restarting the app)")

            val inspector = CameraCapabilityInspector(context)
            val report = inspector.inspectFast(provider)

            val initialLens = when {
                report.cameras.containsKey(LensSide.BACK) -> LensSide.BACK
                report.cameras.containsKey(LensSide.FRONT) -> LensSide.FRONT
                else -> error("No compatible camera found on this device")
            }

            val camReport = report.cameras.getValue(initialLens)
            val initialRes = pickDefaultResolution(camReport)
            val initialFps = pickDefaultFps(camReport, initialRes)
            val initialStab = when {
                camReport.hasOis || camReport.hasBuiltinVideoEis || camReport.hasPreviewStabilization -> StabilizationMode.STANDARD
                else -> StabilizationMode.OFF
            }

            _uiState.update {
                it.copy(
                    capabilities = report,
                    activeLens = initialLens,
                    activeResolution = initialRes,
                    activeFps = initialFps,
                    stabilizationMode = initialStab,
                    liveBlurEnabled = false,
                    errorMessage = null
                )
            }

            // Bind live camera preview FIRST so nothing can block it
            rebind()

            // Start gyro safely after camera preview is already live
            if (camReport.timing.hasGyroscope) {
                runCatching { gyroStabilizer.start() }
                    .onFailure { Log.w(TAG, "Gyro start failed: ${it.message}") }
            }

            // Start GL/MediaPipe lazily so Live Blur toggles fast when user enables it
            glRenderer.start(1080, 1920)

            // Query vendor Extensions asynchronously with strict timeout in background
            scope.launch {
                val enriched = runCatching { inspector.inspectExtensions(provider, report) }.getOrNull()
                if (enriched != null) {
                    _uiState.update { it.copy(capabilities = enriched) }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Camera initialization failed", t)
            _uiState.update {
                it.copy(
                    isReady = false,
                    statusMessage = "Init error",
                    errorMessage = "Camera init failed: ${t.message}"
                )
            }
        }
    }

    fun attachGlSurface(surface: Surface?, width: Int, height: Int) {
        glRenderer.setDisplaySurface(surface, width, height)
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun rebind() {
        val provider = cameraProvider ?: return
        val owner = currentLifecycleOwner ?: return
        val previewView = currentPreviewView ?: return
        val state = _uiState.value
        val camReport = state.activeCameraReport ?: return

        val glMode = state.useGlPipeline
        val resolution = if (state.liveBlurEnabled) VideoResolution.FHD_1080P else state.activeResolution
        val fps = if (state.liveBlurEnabled) 30 else state.activeFps
        val chosenRange = camReport.bestFpsRangeFor(resolution, fps)

        // Determine stabilization strategy — NEVER stack two EIS systems!
        var useBuiltinVideoEis = false
        var useBuiltinPreviewStab = false
        var useGyroEis = false
        var useOis = false
        val stabLabel: String

        when (state.stabilizationMode) {
            StabilizationMode.OFF -> {
                stabLabel = "Off"
            }
            StabilizationMode.STANDARD -> {
                if (camReport.hasOis) useOis = true
                if (glMode) {
                    // Never run OEM EIS inside GL blur pipeline; use OIS + optional Gyro EIS
                    stabLabel = if (useOis) "OIS" else "Off"
                } else {
                    if (camReport.hasBuiltinVideoEis) {
                        useBuiltinVideoEis = true
                        stabLabel = if (useOis) "OIS + EIS" else "Built-in EIS"
                    } else {
                        stabLabel = if (useOis) "OIS" else "Off"
                    }
                }
            }
            StabilizationMode.WALKING -> {
                if (glMode) {
                    // Force built-in EIS OFF, run our custom Gyro EIS with 10-20% crop & RS correction
                    if (camReport.timing.gyroEisReady) {
                        useGyroEis = true
                        useOis = false // Avoid hidden OIS drift conflicting with gyro EIS
                        stabLabel = "Gyro GL (${state.eisCropPercent}%)"
                    } else {
                        useOis = camReport.hasOis
                        stabLabel = if (useOis) "OIS (No Gyro)" else "Off"
                    }
                } else {
                    useOis = camReport.hasOis
                    when {
                        camReport.hasPreviewStabilization -> {
                            useBuiltinPreviewStab = true
                            stabLabel = if (useOis) "OIS + PrevStab" else "PrevStab"
                        }
                        camReport.hasBuiltinVideoEis -> {
                            useBuiltinVideoEis = true
                            stabLabel = if (useOis) "OIS + EIS" else "Built-in EIS"
                        }
                        camReport.timing.gyroEisReady -> {
                            // Fall through to GL gyro EIS next rebind
                            useGyroEis = true
                            useOis = false
                            stabLabel = "Gyro GL (${state.eisCropPercent}%)"
                        }
                        else -> stabLabel = if (useOis) "OIS" else "Off"
                    }
                }
            }
        }

        // Configure live GL renderer flags
        glRenderer.enableGyroEis = glMode && useGyroEis
        glRenderer.eisCropFraction = state.eisCropPercent / 100f
        glRenderer.enableBlur = state.liveBlurEnabled
        glRenderer.blurStrength = state.blurStrength
        glRenderer.sensorOrientationDeg = camReport.timing.sensorOrientationDeg
        glRenderer.isFrontCamera = state.activeLens == LensSide.FRONT

        val previewBuilder = Preview.Builder()
            .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)

        val interop = Camera2Interop.Extender(previewBuilder)
        if (camReport.hasOis) {
            interop.setCaptureRequestOption(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (useOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
            )
        }
        // Strictly enforce single EIS system
        if (useGyroEis || state.stabilizationMode == StabilizationMode.OFF) {
            interop.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        } else if (useBuiltinPreviewStab && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            interop.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
            )
        } else if (useBuiltinVideoEis) {
            interop.setCaptureRequestOption(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
        }

        interop.setSessionCaptureCallback(
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    val rsSkew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
                    val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                    if (rsSkew > 0L) {
                        lastRollingShutterSkewNs.set(rsSkew)
                        gyroStabilizer.updateRollingShutterSkew(rsSkew)
                    }
                    glRenderer.updateCameraSensorTimestamp(ts, rsSkew)

                    val prevPush = lastMetricsUiPushNs.get()
                    val count = previewFrameCount.incrementAndGet()
                    if (prevPush == 0L) {
                        lastMetricsUiPushNs.set(ts)
                        return
                    }
                    val elapsedNs = ts - prevPush
                    if (elapsedNs >= 1_000_000_000L && lastMetricsUiPushNs.compareAndSet(prevPush, ts)) {
                        val frames = previewFrameCount.getAndSet(0L)
                        val measured = frames * 1_000_000_000.0 / elapsedNs.toDouble()
                        val freeMb = clipStore.availableBytes() / (1024L * 1024L)
                        _uiState.update { s ->
                            s.copy(
                                lastRollingShutterSkewMs = rsSkew / 1_000_000.0,
                                lastExposureMs = expNs / 1_000_000.0,
                                measuredFps = if (!s.useGlPipeline) measured else s.measuredFps,
                                freeStorageMb = freeMb
                            )
                        }
                    } else if (count > 10_000) {
                        previewFrameCount.set(0L)
                    }
                }
            }
        )

        val preview = previewBuilder.build().also {
            it.surfaceProvider = if (glMode) glRenderer else previewView.surfaceProvider
        }

        val selector = CameraSelector.Builder().requireLensFacing(state.activeLens.facing).build()

        try {
            provider.unbindAll()
            if (glMode) {
                videoCapture = null
                boundCamera = provider.bindToLifecycle(owner, selector, preview)
            } else {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            resolution.quality,
                            FallbackStrategy.lowerQualityOrHigherThan(resolution.quality)
                        )
                    )
                    .build()

                val videoBuilder = VideoCapture.Builder(recorder)
                    .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                    .setVideoStabilizationEnabled(useBuiltinVideoEis)

                if (chosenRange != null) {
                    videoBuilder.setTargetFrameRate(chosenRange)
                }

                val newVc = videoBuilder.build()
                boundCamera = provider.bindToLifecycle(owner, selector, preview, newVc)
                videoCapture = newVc
            }

            // Re-apply torch / AE / AWB lock / zoom after rebind
            applyCameraControlsInternal()

            lastMetricsUiPushNs.set(0L)
            previewFrameCount.set(0L)

            val rangeLabel = chosenRange?.let { "[${it.lower}-${it.upper}]" } ?: "auto"
            _uiState.update {
                it.copy(
                    isReady = true,
                    activeResolution = resolution,
                    activeFps = fps,
                    activeFpsRangeLabel = rangeLabel,
                    activeStabilizationLabel = stabLabel,
                    statusMessage = "${state.activeLens.label} • ${resolution.label}@${fps} • $stabLabel" +
                        if (state.liveBlurEnabled) " • Live Blur" else "",
                    errorMessage = null
                )
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Bind failed, retrying safe fallback", t)
            runCatching {
                provider.unbindAll()
                val safePreview = Preview.Builder()
                    .setTargetRotation(previewView.display?.rotation ?: Surface.ROTATION_0)
                    .build().also { it.surfaceProvider = previewView.surfaceProvider }
                val safeRec = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(androidx.camera.video.Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(androidx.camera.video.Quality.FHD)))
                    .build()
                val safeVc = VideoCapture.Builder(safeRec)
                    .setMirrorMode(MirrorMode.MIRROR_MODE_ON_FRONT_ONLY)
                    .build()
                boundCamera = provider.bindToLifecycle(owner, selector, safePreview, safeVc)
                videoCapture = safeVc
                _uiState.update {
                    it.copy(
                        isReady = true,
                        liveBlurEnabled = false,
                        activeStabilizationLabel = "Safe Mode",
                        statusMessage = "Safe fallback active (1080p)",
                        errorMessage = "HAL rejected advanced options (${t.message?.take(60)}); using safe mode."
                    )
                }
            }.onFailure { fallbackErr ->
                _uiState.update {
                    it.copy(isReady = false, errorMessage = "Bind failed: ${fallbackErr.message}")
                }
            }
        }
    }

    fun switchCamera() {
        val state = _uiState.value
        if (state.recordingPhase != RecordingPhase.IDLE) return
        val targetLens = if (state.activeLens == LensSide.BACK) LensSide.FRONT else LensSide.BACK
        val targetReport = state.capabilities?.cameras?.get(targetLens) ?: return

        val res = if (targetReport.supportedResolutions().contains(state.activeResolution)) {
            state.activeResolution
        } else pickDefaultResolution(targetReport)
        val fps = if (targetReport.supportedFpsFor(res).contains(state.activeFps)) {
            state.activeFps
        } else pickDefaultFps(targetReport, res)

        _uiState.update {
            it.copy(
                activeLens = targetLens,
                activeResolution = res,
                activeFps = fps,
                torchEnabled = false,
                aeLocked = false,
                awbLocked = false,
                zoomRatio = targetReport.minZoomRatio.coerceAtLeast(1f)
            )
        }
        glRenderer.setSubjectTapNormalized(null, null)
        rebind()
    }

    fun selectResolution(resolution: VideoResolution) {
        val state = _uiState.value
        if (state.recordingPhase != RecordingPhase.IDLE) return
        val camReport = state.activeCameraReport ?: return
        if (!camReport.supportedResolutions().contains(resolution)) return

        val fps = if (camReport.supportedFpsFor(resolution).contains(state.activeFps)) {
            state.activeFps
        } else pickDefaultFps(camReport, resolution)

        val disableBlur = state.liveBlurEnabled && resolution != VideoResolution.FHD_1080P
        _uiState.update {
            it.copy(
                activeResolution = resolution,
                activeFps = fps,
                liveBlurEnabled = if (disableBlur) false else it.liveBlurEnabled
            )
        }
        rebind()
    }

    fun selectFps(fps: Int) {
        val state = _uiState.value
        if (state.recordingPhase != RecordingPhase.IDLE) return
        val camReport = state.activeCameraReport ?: return
        if (!camReport.supportedFpsFor(state.activeResolution).contains(fps)) return
        val disableBlur = state.liveBlurEnabled && fps != 30
        _uiState.update {
            it.copy(
                activeFps = fps,
                liveBlurEnabled = if (disableBlur) false else it.liveBlurEnabled
            )
        }
        rebind()
    }

    fun selectStabilizationMode(mode: StabilizationMode) {
        val state = _uiState.value
        if (!state.isReady || state.recordingPhase != RecordingPhase.IDLE) return
        _uiState.update { it.copy(stabilizationMode = mode) }
        rebind()
    }

    fun toggleLiveBlur() {
        val state = _uiState.value
        if (!state.isReady || state.recordingPhase != RecordingPhase.IDLE) return
        val next = !state.liveBlurEnabled
        if (next && state.thermalLevel.severity >= ThermalLevel.SEVERE.severity) {
            _uiState.update { it.copy(errorMessage = "Device too hot for Live Blur — let it cool first.") }
            return
        }
        _uiState.update {
            it.copy(
                liveBlurEnabled = next,
                activeResolution = if (next) VideoResolution.FHD_1080P else it.activeResolution,
                activeFps = if (next) 30 else it.activeFps
            )
        }
        rebind()
    }

    fun setBlurStrength(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        glRenderer.blurStrength = clamped
        _uiState.update { it.copy(blurStrength = clamped) }
    }

    fun setEisCropPercent(percent: Int) {
        val p = percent.coerceIn(10, 20)
        glRenderer.eisCropFraction = p / 100f
        _uiState.update { it.copy(eisCropPercent = p) }
    }

    fun toggleGrid() = _uiState.update { it.copy(gridEnabled = !it.gridEnabled) }

    fun cycleTimer() {
        val next = when (_uiState.value.timerSeconds) {
            0 -> 3; 3 -> 5; 5 -> 10; else -> 0
        }
        _uiState.update { it.copy(timerSeconds = next) }
    }

    fun toggleTorch() {
        val cam = _uiState.value.activeCameraReport ?: return
        if (!cam.hasFlashUnit) return
        val next = !_uiState.value.torchEnabled
        boundCamera?.cameraControl?.enableTorch(next)
        _uiState.update { it.copy(torchEnabled = next) }
    }

    fun toggleAeLock() {
        val cam = _uiState.value.activeCameraReport ?: return
        if (!cam.supportsAeLock) return
        _uiState.update { it.copy(aeLocked = !it.aeLocked) }
        applyCameraControlsInternal()
    }

    fun toggleAwbLock() {
        val cam = _uiState.value.activeCameraReport ?: return
        if (!cam.supportsAwbLock) return
        _uiState.update { it.copy(awbLocked = !it.awbLocked) }
        applyCameraControlsInternal()
    }

    fun setZoomRatio(ratio: Float) {
        val cam = _uiState.value.activeCameraReport ?: return
        val clamped = ratio.coerceIn(cam.minZoomRatio, cam.maxZoomRatio)
        boundCamera?.cameraControl?.setZoomRatio(clamped)
        _uiState.update { it.copy(zoomRatio = clamped) }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyCameraControlsInternal() {
        val camera = boundCamera ?: return
        val state = _uiState.value
        val report = state.activeCameraReport ?: return
        if (report.hasFlashUnit) camera.cameraControl.enableTorch(state.torchEnabled)
        camera.cameraControl.setZoomRatio(state.zoomRatio.coerceIn(report.minZoomRatio, report.maxZoomRatio))

        val c2Control = Camera2CameraControl.from(camera.cameraControl)
        val opts = CaptureRequestOptions.Builder().apply {
            if (report.supportsAeLock) setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, state.aeLocked)
            if (report.supportsAwbLock) setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, state.awbLocked)
        }.build()
        c2Control.setCaptureRequestOptions(opts)
    }

    fun tapAt(x: Float, y: Float, viewW: Float, viewH: Float) {
        val camera = boundCamera ?: return
        val factory: MeteringPointFactory = if (_uiState.value.useGlPipeline) {
            SurfaceOrientedMeteringPointFactory(viewW.coerceAtLeast(1f), viewH.coerceAtLeast(1f))
        } else {
            currentPreviewView?.meteringPointFactory ?: return
        }
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
        camera.cameraControl.startFocusAndMetering(action)

        // When Live Blur is active, also select the tapped person as subject
        if (_uiState.value.liveBlurEnabled && viewW > 1f && viewH > 1f) {
            val u = (x / viewW).coerceIn(0f, 1f)
            val v = (y / viewH).coerceIn(0f, 1f)
            glRenderer.setSubjectTapNormalized(u, v)
        }
    }

    fun onShutterPressed(hasAudioPermission: Boolean) {
        val state = _uiState.value
        when (state.recordingPhase) {
            RecordingPhase.COUNTDOWN -> {
                countdownJob?.cancel()
                _uiState.update { it.copy(recordingPhase = RecordingPhase.IDLE, countdownRemaining = 0) }
            }
            RecordingPhase.IDLE -> {
                if (state.timerSeconds > 0) {
                    countdownJob = scope.launch {
                        _uiState.update { it.copy(recordingPhase = RecordingPhase.COUNTDOWN) }
                        for (sec in state.timerSeconds downTo 1) {
                            _uiState.update { it.copy(countdownRemaining = sec) }
                            delay(1000)
                        }
                        _uiState.update { it.copy(countdownRemaining = 0, recordingPhase = RecordingPhase.IDLE) }
                        startRecordingInternal(hasAudioPermission)
                    }
                } else {
                    startRecordingInternal(hasAudioPermission)
                }
            }
            RecordingPhase.RECORDING, RecordingPhase.PAUSED -> stopRecording()
            else -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun startRecordingInternal(hasAudioPermission: Boolean) {
        refreshFreeStorage()
        if (!clipStore.hasEnoughSpaceToRecord()) {
            val mb = clipStore.availableBytes() / (1024L * 1024L)
            _uiState.update { it.copy(errorMessage = "Low storage (${mb} MB free). Free at least 250 MB.") }
            return
        }

        val state = _uiState.value
        val handle = clipStore.createNewMasterClip()
        activeHandle = handle
        val camReport = state.activeCameraReport

        // Start binary gyro sidecar for offline stabilization on clean recordings
        if (camReport?.timing?.hasGyroscope == true && !state.useGlPipeline) {
            val writer = GyroSidecarWriter(
                file = handle.gyroFile,
                sensorOrientationDeg = camReport.timing.sensorOrientationDeg,
                isFrontCamera = state.activeLens == LensSide.FRONT
            )
            activeGyroWriter = writer
            gyroStabilizer.attachSidecarWriter(writer)
        }

        _uiState.update {
            it.copy(
                recordingPhase = RecordingPhase.STARTING,
                recordedDurationMs = 0L,
                recordedBytes = 0L,
                errorMessage = null
            )
        }

        if (state.useGlPipeline) {
            glRenderer.startRecording(
                outputFile = handle.originalVideoFile,
                fps = state.activeFps,
                includeAudio = hasAudioPermission,
                onStats = { durMs, bytes, amp ->
                    val freeBytes = clipStore.availableBytes()
                    _uiState.update {
                        it.copy(
                            recordedDurationMs = durMs,
                            recordedBytes = bytes,
                            audioAmplitude = amp,
                            freeStorageMb = freeBytes / (1024L * 1024L)
                        )
                    }
                    if (freeBytes < clipStore.criticalStopBytes) {
                        _uiState.update { it.copy(errorMessage = "Low storage — stopping safely.") }
                        stopRecording()
                    }
                },
                onStarted = { ok, err ->
                    if (ok) {
                        _uiState.update {
                            it.copy(recordingPhase = RecordingPhase.RECORDING, statusMessage = "Recording Live Cinema...")
                        }
                    } else {
                        clipStore.deleteClip(handle)
                        _uiState.update {
                            it.copy(recordingPhase = RecordingPhase.IDLE, errorMessage = "GL record start failed: $err")
                        }
                    }
                }
            )
            return
        }

        // Standard / Clean CameraX VideoCapture path (best for 4K & 60fps clean masters)
        val vc = videoCapture ?: run {
            _uiState.update { it.copy(recordingPhase = RecordingPhase.IDLE, errorMessage = "Camera not ready") }
            return
        }

        val outputOptions = FileOutputOptions.Builder(handle.originalVideoFile)
            .setFileSizeLimit((clipStore.availableBytes() - clipStore.criticalStopBytes).coerceAtLeast(10L * 1024L * 1024L))
            .build()

        var pending = vc.output.prepareRecording(context, outputOptions)
        if (hasAudioPermission) pending = pending.withAudioEnabled()

        val profile = camReport?.videoProfiles?.firstOrNull { it.resolution == state.activeResolution }
        activeRecording = pending.start(mainExecutor) { event ->
            handleCameraXRecordEvent(
                event = event,
                handle = handle,
                cameraId = camReport?.cameraId ?: "0",
                lensFacing = state.activeLens.label,
                width = profile?.exactSize?.width ?: state.activeResolution.nominalSize.width,
                height = profile?.exactSize?.height ?: state.activeResolution.nominalSize.height,
                fps = state.activeFps
            )
        }
    }

    fun togglePauseResume() {
        val state = _uiState.value
        if (state.useGlPipeline) {
            when (state.recordingPhase) {
                RecordingPhase.RECORDING -> {
                    glRenderer.pauseRecording()
                    _uiState.update { it.copy(recordingPhase = RecordingPhase.PAUSED) }
                }
                RecordingPhase.PAUSED -> {
                    glRenderer.resumeRecording()
                    _uiState.update { it.copy(recordingPhase = RecordingPhase.RECORDING) }
                }
                else -> Unit
            }
            return
        }
        val rec = activeRecording ?: return
        when (state.recordingPhase) {
            RecordingPhase.RECORDING -> rec.pause()
            RecordingPhase.PAUSED -> rec.resume()
            else -> Unit
        }
    }

    fun stopRecording() {
        val state = _uiState.value
        if (state.recordingPhase == RecordingPhase.COUNTDOWN) {
            countdownJob?.cancel()
            _uiState.update { it.copy(recordingPhase = RecordingPhase.IDLE, countdownRemaining = 0) }
            return
        }
        if (state.recordingPhase != RecordingPhase.RECORDING && state.recordingPhase != RecordingPhase.PAUSED) return

        _uiState.update { it.copy(recordingPhase = RecordingPhase.FINALIZING, statusMessage = "Finalizing...") }

        if (state.useGlPipeline) {
            val handle = activeHandle
            val camReport = state.activeCameraReport
            glRenderer.stopRecording {
                activeHandle = null
                if (handle != null) {
                    finalizeAndExport(
                        handle = handle,
                        cameraId = camReport?.cameraId ?: "0",
                        lensFacing = state.activeLens.label,
                        width = 1080,
                        height = 1920,
                        fps = state.activeFps,
                        gyroSamples = 0,
                        isLiveBlurBaked = state.liveBlurEnabled
                    )
                } else {
                    _uiState.update { it.copy(recordingPhase = RecordingPhase.IDLE) }
                }
            }
        } else {
            activeRecording?.stop()
        }
    }

    private fun handleCameraXRecordEvent(
        event: VideoRecordEvent,
        handle: MasterClipHandle,
        cameraId: String,
        lensFacing: String,
        width: Int,
        height: Int,
        fps: Int
    ) {
        when (event) {
            is VideoRecordEvent.Start -> _uiState.update {
                it.copy(recordingPhase = RecordingPhase.RECORDING, statusMessage = "Recording clean master...")
            }
            is VideoRecordEvent.Pause -> _uiState.update { it.copy(recordingPhase = RecordingPhase.PAUSED) }
            is VideoRecordEvent.Resume -> _uiState.update { it.copy(recordingPhase = RecordingPhase.RECORDING) }
            is VideoRecordEvent.Status -> {
                val stats = event.recordingStats
                val freeBytes = clipStore.availableBytes()
                _uiState.update {
                    it.copy(
                        recordedDurationMs = stats.recordedDurationNanos / 1_000_000L,
                        recordedBytes = stats.numBytesRecorded,
                        audioAmplitude = stats.audioStats.audioAmplitude,
                        freeStorageMb = freeBytes / (1024L * 1024L)
                    )
                }
                if (freeBytes < clipStore.criticalStopBytes) {
                    _uiState.update { it.copy(errorMessage = "Low storage — stopping safely.") }
                    stopRecording()
                }
            }
            is VideoRecordEvent.Finalize -> {
                activeRecording = null
                activeHandle = null
                val gyroCount = closeGyroWriter()

                if (event.hasError() && event.error != VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED) {
                    clipStore.deleteClip(handle)
                    _uiState.update {
                        it.copy(
                            recordingPhase = RecordingPhase.IDLE,
                            audioAmplitude = 0.0,
                            errorMessage = "Recording error (${event.error}): ${event.cause?.message ?: "unknown"}"
                        )
                    }
                    return
                }

                finalizeAndExport(handle, cameraId, lensFacing, width, height, fps, gyroCount, isLiveBlurBaked = false)
            }
        }
    }

    private fun finalizeAndExport(
        handle: MasterClipHandle,
        cameraId: String,
        lensFacing: String,
        width: Int,
        height: Int,
        fps: Int,
        gyroSamples: Int,
        isLiveBlurBaked: Boolean
    ) {
        _uiState.update {
            it.copy(
                recordingPhase = RecordingPhase.EXPORTING,
                audioAmplitude = 0.0,
                statusMessage = "Saving to Gallery (master preserved)..."
            )
        }
        val state = _uiState.value
        scope.launch {
            val exportResult = clipStore.exportToGallery(handle.originalVideoFile, handle.clipId)
            val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date())
            val uri = exportResult.getOrNull()

            clipStore.writeMetadata(
                handle,
                ClipMetadata(
                    clipId = handle.clipId,
                    createdAtIso = iso,
                    cameraId = cameraId,
                    lensFacing = lensFacing,
                    width = width,
                    height = height,
                    requestedFps = fps,
                    rollingShutterSkewNs = lastRollingShutterSkewNs.get(),
                    stabilizationMode = state.activeStabilizationLabel,
                    blurMode = if (isLiveBlurBaked) "LIVE_BLUR" else "NONE",
                    blurStrength = if (isLiveBlurBaked) state.blurStrength else 0f,
                    isLiveBlurBaked = isLiveBlurBaked,
                    hasGyroSidecar = gyroSamples > 10,
                    galleryUri = uri?.toString()
                )
            )
            refreshFreeStorage()
            refreshSavedClips()

            _uiState.update {
                if (exportResult.isSuccess) {
                    it.copy(
                        recordingPhase = RecordingPhase.IDLE,
                        lastSavedGalleryUri = uri,
                        statusMessage = "Saved ${handle.clipId} to Movies/CinemaCam"
                    )
                } else {
                    it.copy(
                        recordingPhase = RecordingPhase.IDLE,
                        errorMessage = "Saved locally, Gallery export failed: ${exportResult.exceptionOrNull()?.message}"
                    )
                }
            }
        }
    }

    private fun closeGyroWriter(): Int {
        gyroStabilizer.attachSidecarWriter(null)
        val count = activeGyroWriter?.close() ?: 0
        activeGyroWriter = null
        return count
    }

    fun refreshSavedClips() {
        scope.launch {
            val clips = clipStore.listMasterClips()
            _uiState.update { it.copy(savedClips = clips) }
        }
    }

    fun deleteClip(record: ClipRecord) {
        clipStore.deleteClipRecord(record)
        refreshSavedClips()
        refreshFreeStorage()
    }

    fun startOfflineExport(record: ClipRecord, options: ExportOptions) {
        if (exportJob?.isActive == true) return
        exportJob = scope.launch {
            val res = offlineProcessor.exportClip(record, options)
            if (res.isSuccess) {
                refreshFreeStorage()
                _uiState.update {
                    it.copy(lastSavedGalleryUri = res.getOrNull(), statusMessage = "Re-rendered clip saved to Gallery!")
                }
            }
        }
    }

    fun cancelOfflineExport() {
        offlineProcessor.cancel()
    }

    private fun handleThermalEscalation(level: ThermalLevel) {
        val state = _uiState.value
        if (level.severity >= ThermalLevel.CRITICAL.severity &&
            (state.recordingPhase == RecordingPhase.RECORDING || state.recordingPhase == RecordingPhase.PAUSED)
        ) {
            _uiState.update { it.copy(errorMessage = "Critical heat — stopped recording safely.") }
            stopRecording()
            return
        }
        if (level.severity >= ThermalLevel.SEVERE.severity && state.recordingPhase == RecordingPhase.IDLE) {
            if (state.liveBlurEnabled) {
                _uiState.update {
                    it.copy(
                        liveBlurEnabled = false,
                        errorMessage = "Device hot — Live Blur turned off automatically."
                    )
                }
                rebind()
            } else if (state.activeResolution == VideoResolution.UHD_4K || state.activeFps > 30) {
                _uiState.update {
                    it.copy(
                        activeResolution = VideoResolution.FHD_1080P,
                        activeFps = 30,
                        errorMessage = "Device hot — stepped down to 1080p 30fps."
                    )
                }
                rebind()
            }
        }
    }

    fun clearError() = _uiState.update { it.copy(errorMessage = null) }

    private fun refreshFreeStorage() {
        _uiState.update { it.copy(freeStorageMb = clipStore.availableBytes() / (1024L * 1024L)) }
    }

    private fun pickDefaultResolution(report: CameraDeviceReport): VideoResolution {
        val supported = report.supportedResolutions()
        return when {
            supported.contains(VideoResolution.FHD_1080P) -> VideoResolution.FHD_1080P
            supported.contains(VideoResolution.UHD_4K) -> VideoResolution.UHD_4K
            supported.contains(VideoResolution.HD_720P) -> VideoResolution.HD_720P
            supported.isNotEmpty() -> supported.first()
            else -> VideoResolution.FHD_1080P
        }
    }

    private fun pickDefaultFps(report: CameraDeviceReport, res: VideoResolution): Int {
        val fpsList = report.supportedFpsFor(res)
        return when {
            fpsList.contains(30) -> 30
            fpsList.isNotEmpty() -> fpsList.first()
            else -> 30
        }
    }

    fun release() {
        countdownJob?.cancel()
        exportJob?.cancel()
        closeGyroWriter()
        runCatching { activeRecording?.stop() }
        activeRecording = null
        gyroStabilizer.stop()
        thermalMonitor.stop()
        glRenderer.release()
        cameraProvider?.unbindAll()
        boundCamera = null
        videoCapture = null
        currentPreviewView = null
        currentLifecycleOwner = null
        scope.cancel()
    }

    companion object {
        private const val TAG = "CinemaCamController"
    }
}
