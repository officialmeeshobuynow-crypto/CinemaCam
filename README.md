# CinemaCam

Third-party Android video camera app in Kotlin featuring CameraX + Camera2 interop, built-in and OpenGL ES gyro stabilization, and fully on-device MediaPipe background blur.

## Download APK
Install the latest compiled debug APK directly from [Releases](https://github.com/officialmeeshobuynow-crypto/CinemaCam/releases).

## Features (v1.0.0)
- **CameraX 1.6.2 + Camera2 Interop:** Auto-detects per-camera resolutions, FPS (`24`/`30`/`60`), OIS, EIS, Preview Stabilization, Depth output, vendor extensions (Preview/Photo only), gyroscope rate, clock source, and rolling shutter skew. Copyable diagnostic sheet via `(i)`.
- **Stabilization (`Off` / `Standard` / `Walking`):** Prefers built-in OIS + EIS / Preview Stabilization. In GL mode or when built-in EIS is absent, switches to OpenGL ES 3.0 gyro-based EIS with 16-strip rolling shutter warp, SLERP path smoothing, and 10–20% crop. Never stacks two EIS systems.
- **Live Blur (1080p 30fps):** Bundled MediaPipe `selfie_segmenter.tflite` (244 KB, GPU delegate with CPU fallback), luma-guided bilateral edge refinement, temporal EMA mask smoothing, golden-angle Vogel disc bokeh, adjustable blur strength, and tap-to-choose subject.
- **Offline Re-Blur & Gyro EIS Studio:** Clean recordings preserve untouched `original.mp4`, `meta.json`, and `gyro.bin` in app-private storage so clips can be re-blurred (`selfie_multiclass_256x256.tflite` or fast FP16) and gyro-stabilized offline with progress and cancel.
- **Pro Controls & Reliability:** Front/back switch, AE/AWB lock, pinch & preset zoom, torch, grid, self-timer (`0s`/`3s`/`5s`/`10s`), pause/resume, thermal status monitoring with automatic step-down, low-storage guard, and `Movies/CinemaCam` Gallery export.

## Build
Open in Android Studio (AGP `8.9.1`, Gradle `8.11.1`, Kotlin `2.1.20`, `compileSdk = 36`, `minSdk = 26`).
