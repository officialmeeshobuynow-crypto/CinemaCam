package com.cinemacam.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.cinemacam.app.camera.CameraController
import com.cinemacam.app.camera.CameraUiState
import com.cinemacam.app.camera.RecordingPhase
import com.cinemacam.app.camera.StabilizationMode
import com.cinemacam.app.telemetry.ThermalLevel
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private lateinit var controller: CameraController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller = CameraController(applicationContext)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    CinemaCamRoot(controller = controller)
                }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        controller.stopRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        controller.release()
    }
}

@Composable
private fun CinemaCamRoot(controller: CameraController) {
    val context = LocalContext.current
    val requiredPermissions = remember {
        buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()
    }

    fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    var hasCamera by remember { mutableStateOf(hasPermission(Manifest.permission.CAMERA)) }
    var hasAudio by remember { mutableStateOf(hasPermission(Manifest.permission.RECORD_AUDIO)) }
    var requestedOnce by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        hasCamera = results[Manifest.permission.CAMERA] ?: hasPermission(Manifest.permission.CAMERA)
        hasAudio = results[Manifest.permission.RECORD_AUDIO] ?: hasPermission(Manifest.permission.RECORD_AUDIO)
        requestedOnce = true
    }

    LaunchedEffect(Unit) {
        if (!hasCamera || !hasAudio) launcher.launch(requiredPermissions)
    }

    if (!hasCamera) {
        PermissionGate(
            requestedOnce = requestedOnce,
            onRequestAgain = { launcher.launch(requiredPermissions) },
            onOpenSettings = {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", context.packageName, null)
                    )
                )
            }
        )
        return
    }

    CameraScreen(controller = controller, hasAudioPermission = hasAudio)
}

@Composable
private fun PermissionGate(
    requestedOnce: Boolean,
    onRequestAgain: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("CinemaCam", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(10.dp))
        Text(
            "Camera and microphone access are needed for live stabilization, background blur, and video recording.",
            color = Color(0xFFCCCCCC),
            fontSize = 14.sp
        )
        Spacer(Modifier.height(24.dp))
        Button(onClick = onRequestAgain) { Text(if (requestedOnce) "Grant Permissions" else "Continue") }
        if (requestedOnce) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = onOpenSettings) { Text("Open App Settings") }
        }
    }
}

@Composable
private fun CameraScreen(controller: CameraController, hasAudioPermission: Boolean) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by controller.uiState.collectAsStateWithLifecycle()
    val exportProgress by controller.offlineProcessor.progress.collectAsStateWithLifecycle()

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    val glSurfaceView = remember {
        SurfaceView(context).apply {
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val f = holder.surfaceFrame
                    controller.attachGlSurface(holder.surface, f.width(), f.height())
                }
                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    controller.attachGlSurface(holder.surface, width, height)
                }
                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    controller.attachGlSurface(null, 0, 0)
                }
            })
        }
    }

    var showCapabilitiesSheet by remember { mutableStateOf(false) }
    var showStudioSheet by remember { mutableStateOf(false) }
    var focusTapOffset by remember { mutableStateOf<Offset?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize(1080, 1920)) }

    LaunchedEffect(previewView, lifecycleOwner) {
        controller.initialize(lifecycleOwner, previewView)
    }

    LaunchedEffect(focusTapOffset) {
        if (focusTapOffset != null) {
            delay(1200)
            focusTapOffset = null
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onSizeChanged { viewportSize = it }
    ) {
        // Compose ONLY the active preview surface (never stack two SurfaceViews with alpha=0!)
        if (state.useGlPipeline) {
            AndroidView(
                factory = { glSurfaceView },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            AndroidView(
                factory = { previewView },
                modifier = Modifier.fillMaxSize()
            )
        }

        // Unified gesture layer: tap-to-focus (+ tap subject when blur ON) & pinch-to-zoom
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(state.zoomRatio) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        if (kotlin.math.abs(zoomChange - 1f) > 0.01f) {
                            controller.setZoomRatio(state.zoomRatio * zoomChange)
                        }
                    }
                }
                .pointerInput(viewportSize) {
                    detectTapGestures { offset ->
                        focusTapOffset = offset
                        controller.tapAt(offset.x, offset.y, viewportSize.width.toFloat(), viewportSize.height.toFloat())
                    }
                }
        )

        // Rule-of-thirds Grid
        if (state.gridEnabled) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val c = Color(0x55FFFFFF)
                val sw = 1.dp.toPx()
                drawLine(c, Offset(size.width / 3f, 0f), Offset(size.width / 3f, size.height), sw)
                drawLine(c, Offset(size.width * 2f / 3f, 0f), Offset(size.width * 2f / 3f, size.height), sw)
                drawLine(c, Offset(0f, size.height / 3f), Offset(size.width, size.height / 3f), sw)
                drawLine(c, Offset(0f, size.height * 2f / 3f), Offset(size.width, size.height * 2f / 3f), sw)
            }
        }

        // Focus / subject ring indicator
        focusTapOffset?.let { pt ->
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    color = if (state.liveBlurEnabled) Color(0xFF38BDF8) else Color(0xFFFFD54F),
                    radius = 34.dp.toPx(),
                    center = pt,
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

        // Self-timer big countdown
        if (state.recordingPhase == RecordingPhase.COUNTDOWN && state.countdownRemaining > 0) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "${state.countdownRemaining}",
                    color = Color.White,
                    fontSize = 96.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // Main HUD overlay
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // TOP HUD
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        state.supportedResolutions.forEach { res ->
                            ModeChip(
                                label = res.label,
                                selected = state.activeResolution == res,
                                enabled = state.recordingPhase == RecordingPhase.IDLE && !state.liveBlurEnabled,
                                onClick = { controller.selectResolution(res) }
                            )
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // Clips / Re-Blur Studio button
                        Box {
                            IconButton(
                                onClick = {
                                    controller.refreshSavedClips()
                                    showStudioSheet = true
                                },
                                enabled = state.recordingPhase == RecordingPhase.IDLE,
                                modifier = Modifier.size(38.dp).clip(CircleShape).background(Color(0x88000000))
                            ) {
                                Icon(Icons.Filled.VideoLibrary, contentDescription = "Clips Studio", tint = Color.White, modifier = Modifier.size(20.dp))
                            }
                            if (state.savedClips.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFFFFD54F)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text("${state.savedClips.size.coerceAtMost(9)}", color = Color.Black, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }

                        // Capabilities Info button
                        IconButton(
                            onClick = { showCapabilitiesSheet = true },
                            modifier = Modifier.size(38.dp).clip(CircleShape).background(Color(0x88000000))
                        ) {
                            Icon(Icons.Filled.Info, contentDescription = "Capabilities", tint = Color.White, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                // FPS + Quick Pro Tools Scroll Strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    state.supportedFpsForActiveRes.forEach { fps ->
                        ModeChip(
                            label = "${fps}fps",
                            selected = state.activeFps == fps,
                            enabled = state.recordingPhase == RecordingPhase.IDLE && !state.liveBlurEnabled,
                            onClick = { controller.selectFps(fps) }
                        )
                    }

                    // Live Blur toggle
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (state.liveBlurEnabled) Color(0xFF0284C7) else Color(0x88000000))
                            .border(1.dp, if (state.liveBlurEnabled) Color(0xFF38BDF8) else Color(0x44FFFFFF), RoundedCornerShape(14.dp))
                            .clickable(enabled = state.isReady && state.recordingPhase == RecordingPhase.IDLE) { controller.toggleLiveBlur() }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Filled.BlurOn, contentDescription = "Live Blur", tint = if (state.isReady) Color.White else Color.Gray, modifier = Modifier.size(14.dp))
                        Text(
                            if (state.liveBlurEnabled) "BLUR ${state.mlDelegateLabel}" else "BLUR",
                            color = if (state.isReady) Color.White else Color.Gray,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    // Grid toggle
                    IconChip(Icons.Filled.GridOn, state.gridEnabled) { controller.toggleGrid() }

                    // Timer cycle
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (state.timerSeconds > 0) Color(0xFFFFD54F) else Color(0x88000000))
                            .clickable(enabled = state.recordingPhase == RecordingPhase.IDLE) { controller.cycleTimer() }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(Icons.Filled.Timer, contentDescription = "Timer", tint = if (state.timerSeconds > 0) Color.Black else Color.White, modifier = Modifier.size(14.dp))
                        Text(if (state.timerSeconds > 0) "${state.timerSeconds}s" else "0s", color = if (state.timerSeconds > 0) Color.Black else Color.White, fontSize = 11.sp)
                    }

                    // Torch (only if hardware flash exists)
                    if (state.activeCameraReport?.hasFlashUnit == true) {
                        IconChip(
                            if (state.torchEnabled) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                            state.torchEnabled
                        ) { controller.toggleTorch() }
                    }

                    // AE Lock (only if supported)
                    if (state.activeCameraReport?.supportsAeLock == true) {
                        LockChip("AE", state.aeLocked) { controller.toggleAeLock() }
                    }
                    // AWB Lock (only if supported)
                    if (state.activeCameraReport?.supportsAwbLock == true) {
                        LockChip("AWB", state.awbLocked) { controller.toggleAwbLock() }
                    }
                }

                // Stabilization Mode Selector + Telemetry Line
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        StabilizationMode.entries.forEach { mode ->
                            ModeChip(
                                label = mode.label,
                                selected = state.stabilizationMode == mode,
                                enabled = state.isReady && state.recordingPhase == RecordingPhase.IDLE,
                                onClick = { controller.selectStabilizationMode(mode) }
                            )
                        }
                    }

                    if (state.thermalLevel.severity >= ThermalLevel.LIGHT.severity) {
                        Text(
                            text = "TEMP: ${state.thermalLevel.label}",
                            color = if (state.thermalLevel.severity >= ThermalLevel.SEVERE.severity) Color(0xFFFCA5A5) else Color(0xFFFDE68A),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xAA7F1D1D))
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }

                // Active engine readout badge
                Text(
                    text = buildTelemetryLine(state),
                    color = Color(0xFFD6E4F0),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0x77000000))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                )

                // Error banner
                AnimatedVisibility(visible = state.errorMessage != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xDD991B1B))
                            .padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(state.errorMessage.orEmpty(), color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        IconButton(onClick = { controller.clearError() }, modifier = Modifier.size(26.dp)) {
                            Icon(Icons.Filled.Close, contentDescription = "Dismiss", tint = Color.White)
                        }
                    }
                }
            }

            // BOTTOM HUD
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Live Blur strength slider
                AnimatedVisibility(visible = state.liveBlurEnabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x99000000))
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Bokeh Blur: ${(state.blurStrength * 100).toInt()}%", color = Color(0xFF7DD3FC), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text("Tap person to lock subject", color = Color(0xFFCCCCCC), fontSize = 10.sp)
                        }
                        Slider(
                            value = state.blurStrength,
                            onValueChange = { controller.setBlurStrength(it) },
                            colors = SliderDefaults.colors(thumbColor = Color(0xFF38BDF8), activeTrackColor = Color(0xFF38BDF8)),
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                // Gyro EIS crop slider when Gyro GL is active
                AnimatedVisibility(visible = state.useGlPipeline && state.stabilizationMode == StabilizationMode.WALKING && state.activeCameraReport?.timing?.gyroEisReady == true && state.recordingPhase == RecordingPhase.IDLE) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x88000000))
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("EIS Crop ${state.eisCropPercent}%", color = Color(0xFFFFD54F), fontSize = 11.sp)
                        Slider(
                            value = state.eisCropPercent.toFloat(),
                            onValueChange = { controller.setEisCropPercent(it.toInt()) },
                            valueRange = 10f..20f,
                            modifier = Modifier.weight(1f).height(26.dp)
                        )
                    }
                }

                // Zoom pills
                state.activeCameraReport?.let { cam ->
                    if (cam.maxZoomRatio > 1.2f) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0x77000000))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            val options = buildList {
                                if (cam.minZoomRatio < 0.9f) add(cam.minZoomRatio)
                                add(1f)
                                if (cam.maxZoomRatio >= 2f) add(2f)
                                if (cam.maxZoomRatio >= 5f) add(5f)
                            }
                            options.forEach { z ->
                                val selected = kotlin.math.abs(state.zoomRatio - z) < 0.15f
                                Text(
                                    text = if (z < 1f) "${"%.1f".format(z)}x" else "${z.toInt()}x",
                                    color = if (selected) Color(0xFFFFD54F) else Color.White,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    fontSize = 12.sp,
                                    modifier = Modifier.clickable { controller.setZoomRatio(z) }.padding(horizontal = 4.dp)
                                )
                            }
                        }
                    }
                }

                // Recording Timer Pill or Status Message
                if (state.recordingPhase == RecordingPhase.RECORDING || state.recordingPhase == RecordingPhase.PAUSED) {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xAA000000))
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(if (state.recordingPhase == RecordingPhase.PAUSED) Color(0xFFFFB300) else Color(0xFFEF4444))
                        )
                        Text(formatDuration(state.recordedDurationMs), color = Color.White, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Text("${state.recordedBytes / (1024L * 1024L)} MB", color = Color(0xFFCCCCCC), fontSize = 12.sp)
                        Box(modifier = Modifier.width(34.dp).height(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0x55FFFFFF))) {
                            Box(
                                modifier = Modifier
                                    .width((34f * state.audioAmplitude.toFloat().coerceIn(0f, 1f)).dp)
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(Color(0xFF4ADE80))
                            )
                        }
                    }
                } else {
                    state.statusMessage?.let { msg ->
                        Text(
                            text = msg,
                            color = Color(0xFFEEEEEE),
                            fontSize = 11.sp,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0x77000000)).padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                // Shutter Row
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.recordingPhase == RecordingPhase.RECORDING || state.recordingPhase == RecordingPhase.PAUSED) {
                        IconButton(
                            onClick = { controller.togglePauseResume() },
                            modifier = Modifier.size(54.dp).clip(CircleShape).background(Color(0x99000000)).border(1.dp, Color(0x55FFFFFF), CircleShape)
                        ) {
                            Icon(
                                imageVector = if (state.recordingPhase == RecordingPhase.PAUSED) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                                contentDescription = "Pause/Resume",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.size(54.dp))
                    }

                    ShutterButton(
                        phase = state.recordingPhase,
                        enabled = state.isReady && state.recordingPhase != RecordingPhase.STARTING &&
                            state.recordingPhase != RecordingPhase.FINALIZING &&
                            state.recordingPhase != RecordingPhase.EXPORTING,
                        onClick = { controller.onShutterPressed(hasAudioPermission) }
                    )

                    IconButton(
                        onClick = { controller.switchCamera() },
                        enabled = state.recordingPhase == RecordingPhase.IDLE,
                        modifier = Modifier.size(54.dp).clip(CircleShape).background(Color(0x99000000)).border(1.dp, Color(0x55FFFFFF), CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Cameraswitch,
                            contentDescription = "Switch Camera",
                            tint = if (state.recordingPhase == RecordingPhase.IDLE) Color.White else Color.Gray,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
            }
        }

        if (showStudioSheet) {
            ClipsStudioOverlay(
                clips = state.savedClips,
                exportProgress = exportProgress,
                onExport = { clip, opts -> controller.startOfflineExport(clip, opts) },
                onCancelExport = { controller.cancelOfflineExport() },
                onDelete = { controller.deleteClip(it) },
                onClose = {
                    controller.offlineProcessor.clearStatus()
                    showStudioSheet = false
                }
            )
        }

        if (showCapabilitiesSheet) {
            val reportText = state.capabilities?.toFullDiagnosticText() ?: "Inspecting camera hardware..."
            CapabilitiesOverlay(
                reportText = reportText,
                onCopy = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("CinemaCam Capabilities", reportText))
                    Toast.makeText(context, "Capability report copied", Toast.LENGTH_SHORT).show()
                },
                onClose = { showCapabilitiesSheet = false }
            )
        }
    }
}

@Composable
private fun ModeChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Color(0xFFFFD54F) else Color(0x88000000)
    val fg = if (selected) Color.Black else if (enabled) Color.White else Color.Gray
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .border(1.dp, if (selected) Color(0xFFFFD54F) else Color(0x44FFFFFF), RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(label, color = fg, fontSize = 11.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
private fun IconChip(icon: androidx.compose.ui.graphics.vector.ImageVector, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .background(if (active) Color(0xFFFFD54F) else Color(0x88000000))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(icon, contentDescription = null, tint = if (active) Color.Black else Color.White, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun LockChip(label: String, locked: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (locked) Color(0xFFFFD54F) else Color(0x88000000))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (locked) Icon(Icons.Filled.Lock, contentDescription = null, tint = Color.Black, modifier = Modifier.size(11.dp))
        Text(label, color = if (locked) Color.Black else Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ShutterButton(phase: RecordingPhase, enabled: Boolean, onClick: () -> Unit) {
    val isActive = phase == RecordingPhase.RECORDING || phase == RecordingPhase.PAUSED
    val isCountdown = phase == RecordingPhase.COUNTDOWN
    Box(
        modifier = Modifier
            .size(78.dp)
            .clip(CircleShape)
            .border(4.dp, Color.White, CircleShape)
            .clickable(enabled = enabled || isCountdown, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        when {
            isActive -> Box(modifier = Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFEF4444)))
            isCountdown -> Box(modifier = Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFFFD54F)))
            else -> Box(modifier = Modifier.size(62.dp).clip(CircleShape).background(if (enabled) Color(0xFFEF4444) else Color(0xFF666666)))
        }
    }
}

@Composable
private fun CapabilitiesOverlay(reportText: String, onCopy: () -> Unit, onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEE0B0E14))
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(16.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Device Camera Capabilities", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Row {
                    IconButton(onClick = onCopy) {
                        Icon(Icons.Filled.ContentCopy, contentDescription = "Copy", tint = Color(0xFFFFD54F))
                    }
                    IconButton(onClick = onClose) {
                        Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = reportText,
                color = Color(0xFFD6E4F0),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                lineHeight = 17.sp,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF141923))
                    .padding(12.dp)
            )
        }
    }
}

private fun buildTelemetryLine(state: CameraUiState): String {
    if (!state.isReady) {
        return "${state.statusMessage ?: "Opening camera..."} | Free ${state.freeStorageMb}MB"
    }
    val fps = "%.1f".format(state.measuredFps)
    val rs = "%.1f".format(state.lastRollingShutterSkewMs)
    val mode = if (state.useGlPipeline) "GL" else "NAT"
    return "$mode | ${state.activeStabilizationLabel} | ${fps}fps | RS ${rs}ms | ${state.freeStorageMb}MB"
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000L
    return "%02d:%02d".format(totalSec / 60L, totalSec % 60L)
}
