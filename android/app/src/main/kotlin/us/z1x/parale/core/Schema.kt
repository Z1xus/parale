package us.z1x.parale.core

import androidx.compose.runtime.Immutable

@Immutable
class FrozenList<T>(items: Collection<T>) : AbstractList<T>() {
    private val values = items.toList()
    override val size get() = values.size
    override fun get(index: Int) = values[index]
}

enum class PhotoFormat { RAW_DNG, HEIC_10, RAW_AND_HEIC }

enum class VideoResolution { UHD_4K, FHD_1080 }

enum class VideoFps { FPS_30, FPS_60 }

enum class PreviewSize(val pixels: Int) { PX_1600(1600), PX_2048(2048), OFF(0) }

enum class ImuRateMode { DIRECT_MAX, HZ_200 }

@Immutable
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
    val markerSizeMm: Float = 0f,
    val compactShare: Boolean = false,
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
    val supportsHeic: Boolean?,
    val supportsYuv: Boolean?,
    val timestampSource: String,
    val intrinsicsSource: String,
    val poseReference: Int?,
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
    val orientationDeg: Int?,
    val bytes: Long,
    val frameCount: Int,
    val unmatchedFrames: Int?,
    val mime: String?,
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
    val colorPath: String? = null,
    val frameTimestampNs: Long = timestampNs,
    val passId: Int = 0,
    val cameraTimestampNs: Long = 0L,
)

data class SegmentRecord(
    val index: Int,
    val mode: String,
    val startNs: Long,
    val endNs: Long,
    val cameraId: String,
)

@Immutable
data class SessionSummary(
    val id: String,
    val createdEpochMs: Long,
    val durationMs: Long,
    val photoCount: Int,
    val videoCount: Int,
    val depthCount: Int,
    val sizeBytes: Long,
    val zipPath: String?,
    val thumbnailPaths: FrozenList<String>,
    val exportedUri: String?,
    val arCoreUsed: Boolean,
) {
    val incomplete get() = zipPath == null
}

enum class FinishStage { IDLE, STOPPING_VIDEO, COMPRESSING_RAW, WRITING_INDEX, PACKING_ARCHIVE, DONE, ERROR }

@Immutable
data class FinishProgress(
    val stage: FinishStage = FinishStage.IDLE,
    val fraction: Float = 0f,
    val detail: String = "",
    val outputSession: SessionSummary? = null,
)

@Immutable
sealed interface ExportProgress {
    data object Idle : ExportProgress
    data class Writing(val bytesDone: Long, val bytesTotal: Long) : ExportProgress {
        val fraction get() = (bytesDone.toFloat() / bytesTotal.coerceAtLeast(1)).coerceIn(0f, 1f)
    }
    data class Saved(val label: String) : ExportProgress
    data class Failed(val message: String) : ExportProgress
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object Downloading : UpdateState
    data object Staged : UpdateState
    data class Installing(val id: Int) : UpdateState
    data object UpToDate : UpdateState
    data object Failed : UpdateState
    val updating get() = this == Downloading || this is Installing
}

@Immutable
data class LensOption(
    val cameraId: String,
    val physicalId: String,
    val label: String,
    val zoomRatio: Float,
)

@Immutable
sealed interface ActiveMode {
    data object Camera : ActiveMode
    data class Video(val locked: Boolean = false, val startedMs: Long? = null) : ActiveMode
    data object ReleasingCamera : ActiveMode
    data class Depth(val generation: Long, val stopping: Boolean = false) : ActiveMode
    data object StoppingVideo : ActiveMode
}

@Immutable
data class Scan(
    val width: Int,
    val height: Int,
    val rotation: Int,
    val aspect: Float,
    val points: FloatArray,
    val ages: IntArray,
    val timestampNs: Long,
    val intervalNs: Long,
    val previous: Scan?,
)

@Immutable
data class CaptureHudState(
    val mode: ActiveMode = ActiveMode.Camera,
    val elapsedMs: Long = 0L,
    val photoCount: Int = 0,
    val videoCount: Int = 0,
    val depthCount: Int = 0,
    val predictedBytes: Long = 0L,
    val videoElapsedMs: Long = 0L,
    val activeLensIndex: Int = 0,
    val lenses: FrozenList<LensOption> = FrozenList(emptyList()),
    val deviceOrientationDeg: Int = 0,
    val orientationLocked: Boolean = false,
    val blurWarning: Boolean = false,
    val guidance: String? = null,
    val aeAfLocked: Boolean = false,
    val arCoreAvailable: Boolean = false,
    val depthTrackingOk: Boolean = false,
    val focusPointX: Float = -1f,
    val focusPointY: Float = -1f,
    val flashTick: Long = 0L,
) {
    val arCoreActive get() = mode is ActiveMode.Depth
    val isRecordingVideo get() = mode is ActiveMode.Video || mode == ActiveMode.StoppingVideo
    val isVideoLocked get() = mode is ActiveMode.Video && mode.locked
}
