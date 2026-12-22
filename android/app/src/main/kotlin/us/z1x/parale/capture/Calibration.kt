package us.z1x.parale.capture

import android.os.Build
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.hypot
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import us.z1x.parale.core.ShotRecord

internal fun readCalibration(input: InputStream): JSONObject {
    val data = input.readNBytes(65537)
    require(data.size <= 65536)
    val source = JSONObject(String(data, Charsets.UTF_8))
    require(source.getString("device_model") == Build.MODEL && source.getString("physical_id").isNotBlank())
    val width = source.getInt("width")
    val height = source.getInt("height")
    require(width > 0 && height > 0)
    val k = source.getJSONArray("intrinsics_px")
    val d = source.getJSONArray("distortion_5")
    require(k.length() == 5 && d.length() == 5)
    require((0..4).all { k.getDouble(it).isFinite() && d.getDouble(it).isFinite() })
    require(k.getDouble(0) > 0 && k.getDouble(1) > 0)
    require(k.getDouble(2) in 0.0..width.toDouble() && k.getDouble(3) in 0.0..height.toDouble())
    if (source.has("focus_diopters")) {
        val range = source.getJSONArray("focus_diopters")
        require(range.length() == 2 && range.getDouble(0) in 0.0..range.getDouble(1) && range.getDouble(1).isFinite())
    }
    return lensProfile(source)
}

internal fun lensProfile(source: JSONObject): JSONObject {
    val keys = arrayOf("device_model", "physical_id", "width", "height", "intrinsics_px", "distortion_5", "focus_diopters")
    val profile = JSONObject(source, keys)
    for (field in listOf("rms_px", "focal_std_px")) {
        val error = source.optDouble(field)
        if (error.isFinite() && error >= 0) profile.put(field, error)
    }
    return profile
}

private fun markerCorners(shot: ShotRecord, meta: JSONObject): List<Point>? {
    val geometry = meta.optJSONObject("geometry") ?: return null
    val markers = geometry.optJSONArray("markers") ?: return null
    val index = (0 until markers.length()).singleOrNull { markers.getJSONObject(it).getInt("id") == 0 } ?: return null
    val corners = markers.getJSONObject(index).getJSONArray("corners_px")
    val size = geometry.getJSONArray("preview_size_px")
    val rotation = meta.getInt("orientation_deg")
    val width = shot.width.toDouble()
    val height = shot.height.toDouble()
    val swap = rotation == 90 || rotation == 270
    val sx = size.getInt(0) / (if (swap) height else width)
    val sy = size.getInt(1) / (if (swap) width else height)
    if (abs(sx / sy - 1) > 0.005) return null
    if (rotation !in 0..270 || rotation % 90 != 0) return null
    val transform = previewToShot(shot, size.getInt(0), size.getInt(1), rotation)
    val points = List(4) {
        val corner = corners.getJSONArray(it)
        val x = corner.getDouble(0)
        val y = corner.getDouble(1)
        Point(
            transform[0] * x + transform[1] * y + transform[2] + 0.5,
            transform[3] * x + transform[4] * y + transform[5] + 0.5,
        )
    }
    for (i in points.indices) {
        val a = points[i]
        val b = points[(i + 1) % 4]
        if (hypot(a.x - b.x, a.y - b.y) < minOf(width, height) * 0.1) return null
    }
    return points
}

internal fun calibrate(shots: List<ShotRecord>, markerSizeMm: Float, observations: Map<String, JSONObject>): JSONObject? {
    if (markerSizeMm <= 0f || shots.size < 10) return null
    val views =
        shots.mapNotNull { shot ->
            val meta = observations[shot.id] ?: return@mapNotNull null
            markerCorners(shot, meta)?.let { shot to it }
        }.groupBy { (s, _) -> Triple(s.physicalId, s.width, s.height) }.values.maxByOrNull { it.size } ?: return null
    if (views.size < 10) return null
    val shot = views.first().first
    val size = Size(shot.width.toDouble(), shot.height.toDouble())
    val unique = views.distinctBy { (_, corners) ->
        corners.map { (it.x * 32 / size.width).toInt() to (it.y * 32 / size.height).toInt() }
    }
    if (unique.size < 10) return null
    val used = if (unique.size <= 24) unique else List(24) { unique[it * unique.lastIndex / 23] }
    val centers = used.map { (_, p) -> Point(p.sumOf { it.x } / 4, p.sumOf { it.y } / 4) }
    if (centers.maxOf { it.x } - centers.minOf { it.x } < size.width * 0.35 ||
        centers.maxOf { it.y } - centers.minOf { it.y } < size.height * 0.35
    ) {
        return null
    }

    if (!OpenCVLoader.initLocal()) return null
    val d = markerSizeMm.toDouble()
    val square = MatOfPoint3f(Point3(), Point3(d, 0.0, 0.0), Point3(d, d, 0.0), Point3(0.0, d, 0.0))
    val images = used.map { (_, corners) -> MatOfPoint2f(*corners.toTypedArray()) }
    val camera = Mat.eye(3, 3, CvType.CV_64F)
    val distortion = Mat()
    val rotations = mutableListOf<Mat>()
    val translations = mutableListOf<Mat>()
    val uncertainty = Mat()
    val extrinsics = Mat()
    val errors = Mat()
    val rotation = Mat()
    try {
        val flags = Calib3d.CALIB_FIX_ASPECT_RATIO or Calib3d.CALIB_ZERO_TANGENT_DIST or Calib3d.CALIB_FIX_K3 or Calib3d.CALIB_USE_LU
        val rms = Calib3d.calibrateCameraExtended(
            List(used.size) { square }, images, size, camera, distortion, rotations, translations,
            uncertainty, extrinsics, errors, flags, TermCriteria(TermCriteria.COUNT or TermCriteria.EPS, 30, 1e-8),
        )
        if (rms !in 0.0..1.5 || used.indices.any { errors.get(it, 0)[0] !in 0.0..3.0 }) return null
        val f = camera.get(0, 0)[0]
        val cx = camera.get(0, 2)[0]
        val cy = camera.get(1, 2)[0]
        if (f / size.width !in 0.2..4.0 || cx / size.width !in 0.45..0.55 || cy / size.height !in 0.45..0.55) return null
        val sigma = DoubleArray(6)
        uncertainty.get(0, 0, sigma)
        if (sigma[1] !in 0.0..f * 0.015 || sigma[2] !in 0.0..size.width * 0.015 || sigma[3] !in 0.0..size.height * 0.015) return null
        val radial = DoubleArray(2)
        distortion.get(0, 0, radial)
        val radius = hypot(maxOf(cx, size.width - cx), maxOf(cy, size.height - cy)) / f
        val r2 = radius * radius
        if (r2 * (sigma[4] + r2 * sigma[5]) !in 0.0..0.05) return null
        if (r2 * (radial[0] + r2 * radial[1]) !in -0.5..0.5) return null
        if (1 + r2 * (3 * radial[0] + 5 * r2 * radial[1]) < 0.2) return null
        val tilted = rotations.count {
            Calib3d.Rodrigues(it, rotation)
            abs(rotation.get(2, 2)[0]) < 0.94
        }
        if (tilted < 3) return null
        return JSONObject()
            .put("device_model", Build.MODEL)
            .put("physical_id", shot.physicalId)
            .put("width", shot.width)
            .put("height", shot.height)
            .put("intrinsics_px", JSONArray(listOf(f, f, cx, cy, 0)))
            .put("distortion_5", JSONArray(listOf(radial[0], radial[1], 0, 0, 0)))
            .put("rms_px", rms)
            .put("focal_std_px", sigma[1])
            .put("marker_size_mm", markerSizeMm.toDouble())
            .put("focus_diopters", JSONArray(listOf(used.minOf { it.first.focusDistanceDiopters }, used.maxOf { it.first.focusDistanceDiopters })))
            .put("shot_ids", JSONArray(used.map { it.first.id }))
    } catch (_: CvException) {
        return null
    } finally {
        (images + rotations + translations + listOf(square, camera, distortion, uncertainty, extrinsics, errors, rotation)).forEach { it.release() }
    }
}
