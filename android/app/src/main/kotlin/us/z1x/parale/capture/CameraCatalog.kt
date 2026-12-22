package us.z1x.parale.capture

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import us.z1x.parale.core.CameraSpec
import us.z1x.parale.core.FrozenList
import us.z1x.parale.core.LensOption

internal class CameraCatalog(private val manager: CameraManager) {
    private val charsCache = ConcurrentHashMap<String, CameraCharacteristics>()

    @Volatile var lenses = FrozenList<LensOption>(emptyList())
        private set

    @Volatile var specs = emptyList<CameraSpec>()
        private set

    fun probe(): Int {
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        val back = ids.filter { chars(it)?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK }
        val primaryId = back.firstOrNull()
        val primary = primaryId?.let(::chars)
        if (primaryId == null || primary == null) return 0
        val logical = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in primary.caps()
        val physical = if (logical) primary.physicalCameraIds.filter { chars(it) != null } else emptyList()
        val members =
            (physical.ifEmpty { listOf(primaryId) } + back.drop(1).filter { it !in physical && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA !in (chars(it)?.caps() ?: IntArray(0)) })
                .filter { chars(it) != null }
        val primaryEquiv = equivalent(primary)
        val main = members.minByOrNull { abs(equivalent(chars(it)!!) - primaryEquiv) } ?: primaryId
        val mainEquiv = equivalent(chars(main)!!)
        val zoomRange = primary.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val built =
            members
                .mapNotNull { m ->
                    val c = chars(m)!!
                    var ratio = equivalent(c) / mainEquiv
                    if (zoomRange != null && ratio < 1f && abs(ratio - zoomRange.lower) < 0.15f) ratio = zoomRange.lower
                    val (openId, zoom) =
                        when {
                            m == main -> primaryId to 1f
                            m in ids -> m to 1f
                            logical && zoomRange != null && ratio >= zoomRange.lower * 0.97f && ratio <= zoomRange.upper -> primaryId to ratio.coerceIn(zoomRange.lower, zoomRange.upper)
                            else -> return@mapNotNull null
                        }
                    Triple(m, ratio, openId to zoom)
                }.sortedBy { it.second }
                .distinctBy { (it.second * 10).roundToInt() }
        val entries =
            built.map { (m, ratio, target) ->
                val c = chars(m)!!
                val label = label(ratio)
                LensOption(target.first, m, label, target.second) to spec(target.first, m, label, c)
            }
        specs = entries.map { it.second }
        lenses = FrozenList(entries.map { it.first })
        return lenses.indexOfFirst { it.physicalId == main }.coerceAtLeast(0)
    }

    private fun spec(
        openId: String,
        physicalId: String,
        label: String,
        c: CameraCharacteristics,
    ): CameraSpec {
        val open = chars(openId) ?: c
        val formats = open.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.outputFormats
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val w = active?.width() ?: 0
        val h = active?.height() ?: 0
        val reported = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 5 && it[0] > 0f && it[1] > 0f }
        val intrinsics =
            reported?.copyOf(5)
                ?: floatArrayOf(
                    if (sensor != null && sensor.width > 0f) focal * w / sensor.width else 0f,
                    if (sensor != null && sensor.height > 0f) focal * h / sensor.height else 0f,
                    w / 2f,
                    h / 2f,
                    0f,
                )
        val distortion = c.get(CameraCharacteristics.LENS_DISTORTION)?.copyOf(5) ?: FloatArray(5)
        return CameraSpec(
            id = openId,
            physicalId = physicalId,
            label = label,
            focalLengthMm = focal,
            aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
            sensorWidthMm = sensor?.width ?: 0f,
            sensorHeightMm = sensor?.height ?: 0f,
            activeWidth = w,
            activeHeight = h,
            intrinsics5 = intrinsics,
            intrinsicsSource = if (reported != null) "camera2" else "nominal",
            poseReference = c.get(CameraCharacteristics.LENS_POSE_REFERENCE),
            distortion5 = distortion,
            distortionCalibrated = distortion.any { abs(it) > 1e-6f },
            poseTranslation3 = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.copyOf(3) ?: FloatArray(3),
            poseRotation4 = c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.copyOf(4) ?: floatArrayOf(0f, 0f, 0f, 1f),
            minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            supportsRaw = rawFormat(open) != null,
            supports10Bit = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in open.caps(),
            supportsHeic = formats?.contains(ImageFormat.HEIC),
            supportsYuv = formats?.contains(ImageFormat.YUV_420_888),
            timestampSource =
                if (c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN",
        )
    }

    fun chars(id: String): CameraCharacteristics? = charsCache[id] ?: runCatching { manager.getCameraCharacteristics(id) }.getOrNull()?.also { charsCache[id] = it }

    private fun equivalent(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return 1f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return focal
        val diagonal = hypot(sensor.width, sensor.height)
        return if (diagonal > 0f) focal * 43.27f / diagonal else focal
    }

    private fun label(ratio: Float): String {
        val rounded = ratio.roundToInt()
        return if (ratio >= 0.95f && abs(ratio - rounded) < 0.15f) rounded.toString() else String.format(Locale.US, "%.1f", ratio)
    }
}

internal fun CameraCharacteristics.caps(): IntArray = get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

internal fun rawFormat(c: CameraCharacteristics): Int? {
    if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in c.caps()) return null
    val formats = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.outputFormats ?: return null
    return listOf(ImageFormat.RAW10, ImageFormat.RAW_SENSOR).firstOrNull { it in formats }
}
