package com.cinemacam.app.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MasterClipHandle(
    val clipId: String,
    val directory: File,
    val originalVideoFile: File,
    val metaFile: File,
    val gyroFile: File
)

data class ClipMetadata(
    val clipId: String,
    val createdAtIso: String,
    val cameraId: String,
    val lensFacing: String,
    val width: Int,
    val height: Int,
    val requestedFps: Int,
    val rollingShutterSkewNs: Long,
    val stabilizationMode: String = "OFF",
    val blurMode: String = "NONE",
    val blurStrength: Float = 0f,
    val isLiveBlurBaked: Boolean = false,
    val hasGyroSidecar: Boolean = false,
    val galleryUri: String? = null
) {
    fun toJsonString(): String = JSONObject().apply {
        put("clipId", clipId)
        put("createdAtIso", createdAtIso)
        put("cameraId", cameraId)
        put("lensFacing", lensFacing)
        put("width", width)
        put("height", height)
        put("requestedFps", requestedFps)
        put("rollingShutterSkewNs", rollingShutterSkewNs)
        put("stabilizationMode", stabilizationMode)
        put("blurMode", blurMode)
        put("blurStrength", blurStrength.toDouble())
        put("isLiveBlurBaked", isLiveBlurBaked)
        put("hasGyroSidecar", hasGyroSidecar)
        put("galleryUri", galleryUri ?: JSONObject.NULL)
    }.toString(2)

    companion object {
        fun fromJsonString(raw: String): ClipMetadata? = runCatching {
            val j = JSONObject(raw)
            ClipMetadata(
                clipId = j.getString("clipId"),
                createdAtIso = j.optString("createdAtIso", ""),
                cameraId = j.optString("cameraId", "0"),
                lensFacing = j.optString("lensFacing", "Back"),
                width = j.optInt("width", 1920),
                height = j.optInt("height", 1080),
                requestedFps = j.optInt("requestedFps", 30),
                rollingShutterSkewNs = j.optLong("rollingShutterSkewNs", 0L),
                stabilizationMode = j.optString("stabilizationMode", "OFF"),
                blurMode = j.optString("blurMode", "NONE"),
                blurStrength = j.optDouble("blurStrength", 0.0).toFloat(),
                isLiveBlurBaked = j.optBoolean("isLiveBlurBaked", false),
                hasGyroSidecar = j.optBoolean("hasGyroSidecar", false),
                galleryUri = if (j.isNull("galleryUri")) null else j.optString("galleryUri")
            )
        }.getOrNull()
    }
}

data class ClipRecord(
    val directory: File,
    val originalVideoFile: File,
    val gyroFile: File,
    val metadata: ClipMetadata,
    val fileSizeMb: Double
) {
    val hasValidGyro: Boolean get() = metadata.hasGyroSidecar && gyroFile.exists() && gyroFile.length() > 40L
}

class ClipStore(private val context: Context) {

    private val mastersRoot: File
        get() = File(context.filesDir, "masters").apply { mkdirs() }

    val minStartBytes: Long = 250L * 1024L * 1024L // 250 MB
    val criticalStopBytes: Long = 100L * 1024L * 1024L // 100 MB

    fun availableBytes(): Long = runCatching {
        val stat = StatFs(mastersRoot.absolutePath)
        stat.availableBlocksLong * stat.blockSizeLong
    }.getOrDefault(0L)

    fun hasEnoughSpaceToRecord(): Boolean = availableBytes() >= minStartBytes

    fun createNewMasterClip(): MasterClipHandle {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val clipId = "CC_$stamp"
        val dir = File(mastersRoot, clipId).apply { mkdirs() }
        return MasterClipHandle(
            clipId = clipId,
            directory = dir,
            originalVideoFile = File(dir, "original.mp4"),
            metaFile = File(dir, "meta.json"),
            gyroFile = File(dir, "gyro.bin")
        )
    }

    suspend fun writeMetadata(handle: MasterClipHandle, metadata: ClipMetadata) {
        withContext(Dispatchers.IO) {
            handle.metaFile.writeText(metadata.toJsonString())
        }
    }

    suspend fun listMasterClips(): List<ClipRecord> = withContext(Dispatchers.IO) {
        val dirs = mastersRoot.listFiles()?.filter { it.isDirectory } ?: return@withContext emptyList()
        dirs.mapNotNull { dir ->
            val video = File(dir, "original.mp4")
            val metaFile = File(dir, "meta.json")
            val gyroFile = File(dir, "gyro.bin")
            if (!video.exists() || !metaFile.exists()) return@mapNotNull null
            val meta = ClipMetadata.fromJsonString(runCatching { metaFile.readText() }.getOrDefault("")) ?: return@mapNotNull null
            ClipRecord(
                directory = dir,
                originalVideoFile = video,
                gyroFile = gyroFile,
                metadata = meta,
                fileSizeMb = video.length() / (1024.0 * 1024.0)
            )
        }.sortedByDescending { it.metadata.clipId }
    }

    suspend fun exportToGallery(sourceFile: File, displayName: String): Result<Uri> =
        withContext(Dispatchers.IO) {
            runCatching {
                require(sourceFile.exists() && sourceFile.length() > 0L) {
                    "Recorded file is missing or empty"
                }

                val resolver = context.contentResolver
                val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                }

                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "$displayName.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Video.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_MOVIES}/CinemaCam"
                        )
                        put(MediaStore.Video.Media.IS_PENDING, 1)
                    } else {
                        val moviesDir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                            "CinemaCam"
                        ).apply { mkdirs() }
                        put(
                            MediaStore.Video.Media.DATA,
                            File(moviesDir, "$displayName.mp4").absolutePath
                        )
                    }
                }

                val uri = resolver.insert(collection, values)
                    ?: error("Failed to create MediaStore entry")

                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        FileInputStream(sourceFile).use { input ->
                            input.copyTo(out, bufferSize = 256 * 1024)
                        }
                    } ?: error("Failed to open MediaStore output stream")

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        resolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                            null,
                            null
                        )
                    }
                    uri
                } catch (t: Throwable) {
                    resolver.delete(uri, null, null)
                    throw t
                }
            }
        }

    fun deleteClip(handle: MasterClipHandle) {
        runCatching { handle.directory.deleteRecursively() }
    }

    fun deleteClipRecord(record: ClipRecord) {
        runCatching { record.directory.deleteRecursively() }
    }
}
