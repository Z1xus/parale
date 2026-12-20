package us.z1x.parale.core

enum class PhotoFormat { RAW_DNG, HEIC_10, RAW_AND_HEIC }

enum class VideoResolution { UHD_4K, FHD_1080 }

enum class VideoFps { FPS_30, FPS_60 }

enum class PreviewSize { PX_1600, PX_2048, OFF }

enum class ImuRateMode { DIRECT_MAX, HZ_200 }

data class SettingsState(
    val photoFormat: PhotoFormat = PhotoFormat.RAW_DNG,
    val maxResolution: Boolean = true,
    val losslessRaw: Boolean = true,
    val videoRes: VideoResolution = VideoResolution.UHD_4K,
    val videoFps: VideoFps = VideoFps.FPS_30,
    val shortGop: Boolean = true,
    val previewSize: PreviewSize = PreviewSize.PX_1600,
    val lockExposureOnSweep: Boolean = false,
    val volumeShutter: Boolean = true,
    val imuRate: ImuRateMode = ImuRateMode.DIRECT_MAX,
    val recordMag: Boolean = true,
    val recordBaro: Boolean = true,
    val recordSpectral: Boolean = true,
    val blurGate: Boolean = true,
    val arCoreEnabled: Boolean = true,
    val exportTreeUri: String = "",
    val autoSaveOnFinish: Boolean = false,
    val keepLocalAfterExport: Boolean = true,
    val dynamicTheme: Boolean = false,
    val ambientGlow: Boolean = true,
    val autoUpdates: Boolean = true,
)

data class CameraSpec(
    val id: String,
    val physicalId: String,
    val label: String,
    val focalLengthMm: Float,
    val aperture: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val activeWidth: Int,
    val activeHeight: Int,
    val intrinsics5: FloatArray,
    val distortion5: FloatArray,
    val distortionCalibrated: Boolean,
    val poseTranslation3: FloatArray,
    val poseRotation4: FloatArray,
    val minFocusDiopters: Float,
    val supportsRaw: Boolean,
    val supports10Bit: Boolean,
    val timestampSource: String,
)

data class ShotRecord(
    val id: String,
    val timestampNs: Long,
    val cameraId: String,
    val physicalId: String,
    val format: String,
    val rawPath: String?,
    val previewPath: String?,
    val heicPath: String?,
    val width: Int,
    val height: Int,
    val exposureNs: Long,
    val iso: Int,
    val focusDistanceDiopters: Float,
    val rollingShutterSkewNs: Long,
    val gravity3: FloatArray,
    val blurScore: Float,
    val angularVelRadS: Float,
    val bytes: Long,
    val ambientCct: Float,
    val oisSamplesCount: Int,
)

data class VideoRecord(
    val id: String,
    val startNs: Long,
    val endNs: Long,
    val cameraId: String,
    val physicalId: String,
    val videoPath: String,
    val framesMetaPath: String,
    val previewPath: String?,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitDepth: Int,
    val bytes: Long,
    val frameCount: Int,
)

data class DepthRecord(
    val id: String,
    val timestampNs: Long,
    val depthPath: String,
    val confPath: String,
    val width: Int,
    val height: Int,
    val intrinsics4: FloatArray,
    val pose7: FloatArray,
    val bytes: Long,
)

data class SegmentRecord(
    val index: Int,
    val mode: String,
    val startNs: Long,
    val endNs: Long,
    val cameraId: String,
)

data class SessionSummary(
    val id: String,
    val createdEpochMs: Long,
    val durationMs: Long,
    val photoCount: Int,
    val videoCount: Int,
    val depthCount: Int,
    val sizeBytes: Long,
    val zipPath: String?,
    val workDirPath: String,
    val thumbnailPaths: List<String>,
    val incomplete: Boolean,
    val exportedUri: String?,
    val arCoreUsed: Boolean,
)

enum class FinishStage { IDLE, STOPPING_VIDEO, COMPRESSING_RAW, WRITING_INDEX, PACKING_ARCHIVE, DONE, ERROR }

data class FinishProgress(
    val stage: FinishStage = FinishStage.IDLE,
    val fraction: Float = 0f,
    val current: Int = 0,
    val total: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val detail: String = "",
    val outputSession: SessionSummary? = null,
)

data class ExportProgress(
    val active: Boolean = false,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val done: Boolean = false,
    val savedLabel: String = "",
    val error: String? = null,
)

enum class UpdateState { IDLE, CHECKING, DOWNLOADING, UP_TO_DATE, FAILED }

data class LensOption(
    val cameraId: String,
    val physicalId: String,
    val label: String,
    val focalLengthMm: Float,
    val zoomRatio: Float,
)

data class CaptureHudState(
    val sessionActive: Boolean = false,
    val elapsedMs: Long = 0L,
    val photoCount: Int = 0,
    val videoCount: Int = 0,
    val depthCount: Int = 0,
    val predictedBytes: Long = 0L,
    val isRecordingVideo: Boolean = false,
    val isVideoLocked: Boolean = false,
    val videoElapsedMs: Long = 0L,
    val activeLensIndex: Int = 0,
    val lenses: List<LensOption> = emptyList(),
    val gyroStability: Float = 1f,
    val blurWarning: Boolean = false,
    val aeAfLocked: Boolean = false,
    val arCoreActive: Boolean = false,
    val arCoreAvailable: Boolean = false,
    val depthTrackingOk: Boolean = false,
    val pendingWrites: Int = 0,
    val focusPointX: Float = -1f,
    val focusPointY: Float = -1f,
    val flashTick: Long = 0L,
)
