package us.z1x.parale.capture

import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.util.Rational
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.PreviewSize
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.writePreview

internal sealed interface ImagePart

internal class RawPart(
    val buffer: ByteBuffer,
    val width: Int,
    val height: Int,
    val rowStride: Int,
    val format: Int,
) : ImagePart

internal class StillPart(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
    val format: Int,
) : ImagePart

internal sealed interface Slot<out T> {
    data object Absent : Slot<Nothing>
    class Waiting(val surface: Surface) : Slot<Nothing>
    class Ready<T>(val value: T) : Slot<T>
}

internal sealed interface Assembly {
    data object Queued : Assembly
    data object CheckingSharpness : Assembly
    data object Retired : Assembly
    class Awaiting(
        val cameraId: String,
        val physicalId: String,
        val orientation: Int,
        val keepStill: Boolean,
        var raw: Slot<RawPart>,
        var still: Slot<StillPart>,
    ) : Assembly {
        var timestamp: Long? = null
        var depthPass: Int? = null
        var result: TotalCaptureResult? = null
    }
}

internal class Shot(
    val files: SessionFiles,
    val captureOrientationDeg: Int,
    val nextIndex: () -> Int,
    val settings: SettingsState,
    val gravity: FloatArray,
    val angularVel: Float,
    val cct: Float,
    val onQueued: () -> Unit,
    val onSaved: (ShotRecord) -> Unit,
    val onError: (String) -> Unit,
) {
    var assembly: Assembly = Assembly.Queued
}

internal fun writePhoto(
    shot: Shot,
    index: Int,
    parts: Assembly.Awaiting,
    result: TotalCaptureResult,
    c: CameraCharacteristics,
    blur: Float?,
    tracking: () -> JSONObject?,
): ShotRecord {
    val raw = (parts.raw as? Slot.Ready)?.value
    val still = (parts.still as? Slot.Ready)?.value
    val name = "%04d".format(Locale.US, index)
    val physical = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: parts.physicalId
    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: checkNotNull(parts.timestamp)
    val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
    val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
    val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
    val skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
    val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
    val aperture = result.get(CaptureResult.LENS_APERTURE) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
    val ois = result.get(CaptureResult.STATISTICS_OIS_SAMPLES).orEmpty()
    val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() }?.toFloatArray() ?: floatArrayOf(1f, 1f, 1f)
    val black =
        result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.map { it.roundToInt() }?.toIntArray()
            ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p -> IntArray(4).also { p.copyTo(it, 0) } }
            ?: IntArray(4)
    val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
    var bytes = 0L
    val rawFile =
        raw?.let { r ->
            val matrix =
                c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { t ->
                    Array(9) { Rational.ZERO }.also { t.copyElements(it, 0) }.map { it.toFloat() }.toFloatArray()
                } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            val out = shot.files.raw(name).apply { parentFile?.mkdirs() }
            val n =
                NativeBridge.writeCompressedDng(
                    r.buffer.slice(),
                    r.width,
                    r.height,
                    r.rowStride,
                    r.format,
                    white,
                    black,
                    c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
                    matrix,
                    neutral,
                    exposure,
                    iso,
                    focal,
                    aperture,
                    parts.orientation,
                    shot.settings.losslessRaw,
                    out.path,
                )
            if (n < 0) {
                out.delete()
                error("Could not write the DNG")
            }
            bytes += n
            out
        }
    val stillFile =
        still?.takeIf { parts.keepStill }?.let { s ->
            val ext = if (s.format == ImageFormat.JPEG) "jpg" else "heic"
            shot.files.still(name, ext).apply {
                parentFile?.mkdirs()
                writeBytes(s.bytes)
                bytes += length()
            }
        }
    val previewFile =
        still?.takeIf { shot.settings.previewSize != PreviewSize.OFF }?.let { s ->
            val preview = shot.files.preview(name)
            try {
                writeWebp(s.bytes, shot.settings.previewSize.pixels, preview)
                bytes += preview.length()
                preview
            } catch (_: java.io.IOException) {
                null
            }
        }
    val meta =
        JSONObject()
            .put("timestamp_ns", ts)
            .put("depth_pass_id", parts.depthPass)
            .put("camera_id", parts.cameraId)
            .put("physical_id", physical)
            .put("exposure_ns", exposure)
            .put("iso", iso)
            .put("focus_diopters", focus.toDouble())
            .put("rolling_shutter_skew_ns", skew)
            .put("frame_duration_ns", result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L)
            .put("focal_length_mm", focal.toDouble())
            .put("aperture", aperture.toDouble())
            .put("zoom_ratio", (result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f).toDouble())
            .put("orientation_deg", parts.orientation)
            .put("device_orientation_deg", shot.captureOrientationDeg)
            .put("black_level", JSONArray(black.toList()))
            .put("white_level", white)
            .put("neutral_color_point", JSONArray(neutral.map { it.toDouble() }))
            .put("blur_score", blur?.toDouble() ?: JSONObject.NULL)
            .put("tracking", tracking())
            .put("distortion_correction_mode", result.get(CaptureResult.DISTORTION_CORRECTION_MODE))
            .put("intrinsics_px", result.get(CaptureResult.LENS_INTRINSIC_CALIBRATION)?.let { JSONArray(it.toList()) })
            .put("crop_ltrb_px", result.get(CaptureResult.SCALER_CROP_REGION)?.let { JSONArray(listOf(it.left, it.top, it.right, it.bottom)) })
    result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
        meta.put("color_correction_transform", JSONArray(Array(9) { Rational.ZERO }.also { t.copyElements(it, 0) }.map { it.toDouble() }))
    }
    result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
        meta.put("color_correction_gains", JSONArray(listOf(g.red, g.greenEven, g.greenOdd, g.blue).map { it.toDouble() }))
    }
    meta.put("ois_samples", JSONArray(ois.map { JSONArray(listOf(it.timestamp, it.xshift.toDouble(), it.yshift.toDouble())) }))
    shot.files.metadata(name).apply {
        parentFile?.mkdirs()
        writeText(meta.toString())
    }
    return ShotRecord(
        id = name,
        timestampNs = ts,
        cameraId = parts.cameraId,
        physicalId = physical,
        format = when {
            stillFile == null -> "RAW_DNG"
            stillFile.extension == "jpg" -> if (rawFile == null) "JPEG" else "RAW_AND_JPEG"
            rawFile == null -> if (still.format == ImageFormat.HEIC) "HEIC" else "HEIC_10"
            else -> "RAW_AND_HEIC"
        },
        rawPath = rawFile?.path,
        previewPath = previewFile?.path,
        heicPath = stillFile?.path,
        width = raw?.width ?: still?.width ?: 0,
        height = raw?.height ?: still?.height ?: 0,
        exposureNs = exposure,
        iso = iso,
        focusDistanceDiopters = focus,
        rollingShutterSkewNs = skew,
        gravity3 = shot.gravity,
        blurScore = blur ?: 0f,
        angularVelRadS = shot.angularVel,
        bytes = bytes,
        ambientCct = shot.cct,
        oisSamplesCount = ois.size,
    )
}

private fun writeWebp(
    bytes: ByteArray,
    target: Int,
    out: File,
) {
    val bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(bytes)) { decoder, info, _ ->
            val scale = min(1f, target.toFloat() / max(info.size.width, info.size.height))
            if (scale < 1f) decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1), (info.size.height * scale).roundToInt().coerceAtLeast(1))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    try {
        bitmap.writePreview(out)
    } finally {
        bitmap.recycle()
    }
}
