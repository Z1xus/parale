package us.z1x.parale.capture

import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import org.opencv.core.Point3
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.features2d.ORB
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.ArucoDetector
import org.opencv.objdetect.DetectorParameters
import org.opencv.objdetect.Objdetect
import us.z1x.parale.core.CameraSpec
import us.z1x.parale.core.ShotRecord

internal class Geometry(private val markerSizeMm: Float, private val profiles: List<JSONObject>) : AutoCloseable {
    init {
        check(OpenCVLoader.initLocal())
        Core.setNumThreads(1)
    }

    private val detector = ArucoDetector(
        Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50),
        DetectorParameters().apply { set_cornerRefinementMethod(Objdetect.CORNER_REFINE_SUBPIX) },
    )
    private val orb = ORB.create(1000)
    private val scratch = mutableListOf<Mat>()
    private val recent = ArrayDeque<View>()

    private class Landmark(val position: Point3, val origin: Point)

    private class View(
        val id: String,
        val descriptors: Mat,
        val pixels: Array<Point>,
        val rays: Array<Point>,
        val focal: Double,
        val marker: JSONObject?,
    ) {
        var group = id
        var origin = id
        var markerId: Int? = null
        val landmarks = mutableMapOf<Int, Landmark>()

        fun pose(method: String, rotation: DoubleArray, translation: DoubleArray, rms: Double): JSONObject {
            val points = JSONArray()
            val matches = JSONArray()
            for ((i, landmark) in landmarks.entries.take(96)) {
                val p = landmark.position
                val a = landmark.origin
                val b = pixels[i]
                points.put(JSONArray().put(p.x).put(p.y).put(p.z))
                matches.put(JSONArray().put(a.x).put(a.y).put(b.x).put(b.y))
            }
            return JSONObject()
                .put("method", method)
                .put("group_id", group)
                .put("from_id", origin)
                .put("rotation_row_major", JSONArray(rotation))
                .put("translation", JSONArray(translation))
                .put("scale", if (markerId == null) "unit_baseline" else "marker_mm")
                .put("marker_id", markerId)
                .put("rms_px", rms)
                .put("inliers", landmarks.size)
                .put("points_xyz", points)
                .put("matches_px", matches)
        }
    }

    private fun <T : Mat> T.temp(): T = apply { scratch += this }

    override fun close() {
        recent.forEach { it.descriptors.release() }
        recent.clear()
        orb.clear()
        detector.clear()
    }

    fun add(shot: ShotRecord, camera: CameraSpec?, meta: JSONObject, maxEdge: Int): JSONObject {
        val result = JSONObject()
        val path = shot.previewPath ?: return result.put("status", "no_preview")
        val orientation = meta.getInt("orientation_deg")
        try {
            val image = Imgcodecs.imread(path, Imgcodecs.IMREAD_GRAYSCALE).temp()
            if (image.empty()) return result.put("status", "no_preview")
            val width = image.cols()
            val height = image.rows()
            val resize = maxEdge.toDouble() / max(width, height)
            if (resize < 1) Imgproc.resize(image, image, Size(), resize, resize, Imgproc.INTER_AREA)
            result.put("preview_size_px", JSONArray(listOf(width, height)))
                .put("analysis_size_px", JSONArray(listOf(image.cols(), image.rows())))
                .put("preview_to_shot_estimate_2x3", JSONArray(previewToShot(shot, width, height, orientation)))
            val sx = width.toDouble() / image.cols()
            val sy = height.toDouble() / image.rows()
            fun preview(x: Double, y: Double) = Point((x + 0.5) * sx - 0.5, (y + 0.5) * sy - 0.5)

            val ids = Mat().temp()
            val corners = mutableListOf<Mat>()
            detector.detectMarkers(image, corners, ids)
            scratch.addAll(corners)
            val markers = JSONArray()
            val quads = corners.mapIndexed { i, corner ->
                val points = Array(4) { j -> corner.get(0, j).let { preview(it[0], it[1]) } }
                val marker = JSONObject().put("id", ids.get(i, 0)[0].toInt())
                    .put("corners_px", JSONArray(points.map { JSONArray(listOf(it.x, it.y)) }))
                markers.put(marker)
                points
            }
            result.put("markers", markers)
            result.put("ruler", rulerCandidate(image))

            val profile = profiles.firstOrNull {
                val range = it.optJSONArray("focus_diopters")
                val focus = shot.focusDistanceDiopters.toDouble()
                it.getString("physical_id") == shot.physicalId && it.getInt("width") == shot.width && it.getInt("height") == shot.height &&
                    (range == null || focus in (range.optDouble(0) - 0.1)..(range.optDouble(1) + 0.1))
            }
            val w = profile?.getInt("width") ?: camera?.activeWidth ?: 0
            val h = profile?.getInt("height") ?: camera?.activeHeight ?: 0
            val intrinsics = profile?.getJSONArray("intrinsics_px") ?: meta.optJSONArray("intrinsics_px")?.takeIf { k ->
                k.length() == 5 && (0..3).all { k.optDouble(it).isFinite() } && k.getDouble(0) > 0 && k.getDouble(1) > 0
            }
            val source = when {
                profile != null -> "profile_center_crop_estimate"
                intrinsics != null -> "capture_center_crop_estimate"
                else -> "camera_center_crop_estimate"
            }
            val distortion = profile?.getJSONArray("distortion_5")
            fun k(i: Int) = intrinsics?.getDouble(i) ?: camera?.intrinsics5?.getOrNull(i)?.toDouble() ?: Double.NaN
            fun d(i: Int) = distortion?.getDouble(i) ?: camera?.distortion5?.getOrNull(i)?.toDouble() ?: 0.0
            if (minOf(w, h) <= 0 || minOf(k(0), k(1)) <= 0 || (0..3).any { !k(it).isFinite() } || (0..4).any { !d(it).isFinite() }) {
                return result.put("status", "no_intrinsics")
            }

            fun rotate(x: Double, y: Double) = when (orientation) {
                90 -> Point(-y, x)
                180 -> Point(-x, -y)
                270 -> Point(y, -x)
                else -> Point(x, y)
            }
            val swap = orientation == 90 || orientation == 270
            val scale = max(width.toDouble() / (if (swap) h else w), height.toDouble() / (if (swap) w else h))
            val center = rotate(k(2) - w * 0.5, k(3) - h * 0.5)
            val fx = k(if (swap) 1 else 0) * scale
            val fy = k(if (swap) 0 else 1) * scale
            val cx = center.x * scale + (width - 1) * 0.5
            val cy = center.y * scale + (height - 1) * 0.5
            val tangential = rotate(d(4), d(3))
            val coefficients = MatOfDouble(d(0), d(1), tangential.y, tangential.x, d(2)).temp()
            val matrix = Mat(3, 3, CvType.CV_64F).temp()
            matrix.put(0, 0, fx, 0.0, cx, 0.0, fy, cy, 0.0, 0.0, 1.0)
            result.put("intrinsics_px", JSONArray(listOf(fx, fy, cx, cy)))
                .put("distortion_opencv", JSONArray(coefficients.toArray()))
                .put("profile_index", profile?.let { profiles.indexOf(it) })
                .put("intrinsics_source", source)
                .put("distortion_calibrated", profile != null || camera?.distortionCalibrated == true)

            if (markerSizeMm > 0) {
                for ((i, points) in quads.withIndex()) {
                    markers.getJSONObject(i).put("marker_to_camera", markerPose(points, matrix, coefficients))
                }
            }

            val keys = MatOfKeyPoint().temp()
            val descriptors = Mat().temp()
            orb.detectAndCompute(image, Mat().temp(), keys, descriptors)
            if (keys.total() < 16) return result.put("status", "few_features")
            val pixels = keys.toArray().map { preview(it.pt.x, it.pt.y) }.toTypedArray()
            val rays = MatOfPoint2f().temp()
            Calib3d.undistortPoints(MatOfPoint2f(*pixels).temp(), rays, matrix, coefficients)
            val marker = markers.optJSONObject(0)?.takeIf { markers.length() == 1 && it.has("marker_to_camera") }
            val view = View(shot.id, descriptors, pixels, rays.toArray(), (fx + fy) * 0.5, marker)
            val pair = solve(view)
            result.put(
                "status",
                when {
                    recent.isEmpty() -> "first_view"
                    pair == null -> "insufficient_geometry"
                    else -> "relative_pose"
                },
            ).put("pair", pair)
            if (recent.size == 3) recent.removeLast().descriptors.release()
            recent.addFirst(view)
            scratch.remove(descriptors)
            return result
        } finally {
            scratch.forEach { it.release() }
            scratch.clear()
        }
    }

    private fun markerPose(points: Array<Point>, camera: Mat, distortion: MatOfDouble): JSONObject? {
        val side = points.indices.minOf { i ->
            val next = points[(i + 1) % 4]
            hypot(next.x - points[i].x, next.y - points[i].y)
        }
        if (side < 24) return null
        val r = markerSizeMm * 0.5
        val square = MatOfPoint3f(Point3(-r, r, 0.0), Point3(r, r, 0.0), Point3(r, -r, 0.0), Point3(-r, -r, 0.0)).temp()
        val rotation = Mat().temp()
        val translation = Mat().temp()
        val corners = MatOfPoint2f(*points).temp()
        if (!Calib3d.solvePnP(square, corners, camera, distortion, rotation, translation)) return null
        val projected = MatOfPoint2f().temp()
        Calib3d.projectPoints(square, rotation, translation, camera, distortion, projected)
        val rms = sqrt(
            projected.toArray().mapIndexed { i, p ->
                val dx = p.x - points[i].x
                val dy = p.y - points[i].y
                dx * dx + dy * dy
            }.average(),
        )
        val t = DoubleArray(3).also { translation.get(0, 0, it) }
        if (rms !in 0.0..minOf(2.0, side * 0.02) || t[2] <= 0) return null
        val plane = MatOfPoint2f(*square.toArray().map { Point(it.x, it.y) }.toTypedArray()).temp()
        val rectified = MatOfPoint2f().temp()
        Calib3d.undistortPoints(corners, rectified, camera, distortion, Mat().temp(), camera)
        val transform = Imgproc.getPerspectiveTransform(rectified, plane).temp()
        return JSONObject().put("rvec_rad", JSONArray(DoubleArray(3).also { rotation.get(0, 0, it) }))
            .put("undistorted_px_to_plane_mm", JSONArray(DoubleArray(9).also { transform.get(0, 0, it) }))
            .put("t_mm", JSONArray(t)).put("rms_px", rms)
    }

    private fun baseline(a: View, b: View, r: DoubleArray, t: DoubleArray): Double {
        val left = a.marker ?: return 1.0
        val right = b.marker ?: return 1.0
        val id = left.getInt("id")
        if (id != right.getInt("id")) return 1.0
        val from = left.getJSONObject("marker_to_camera").getJSONArray("t_mm")
        val to = right.getJSONObject("marker_to_camera").getJSONArray("t_mm")
        val delta = DoubleArray(3) { row ->
            to.getDouble(row) - (0..2).sumOf { r[row * 3 + it] * from.getDouble(it) }
        }
        val scale = delta.indices.sumOf { delta[it] * t[it] }
        if (scale < markerSizeMm * 0.1) return 1.0
        val error = delta.indices.sumOf {
            val e = delta[it] - scale * t[it]
            e * e
        }
        if (sqrt(error) > 0.1 * scale) return 1.0
        b.markerId = id
        return scale
    }

    private fun localize(a: View, b: View, pairs: List<Pair<Int, Int>>, unit: Mat): JSONObject? {
        val known = pairs.filter { it.first in a.landmarks }
        if (known.size < 10) return null
        fun objects(matches: List<Pair<Int, Int>>) = MatOfPoint3f(*matches.map { a.landmarks.getValue(it.first).position }.toTypedArray()).temp()
        fun pixels(matches: List<Pair<Int, Int>>) = MatOfPoint2f(*matches.map { b.rays[it.second] }.toTypedArray()).temp()
        val rvec = Mat().temp()
        val translation = Mat().temp()
        val inliers = Mat().temp()
        val none = MatOfDouble().temp()
        val ok = Calib3d.solvePnPRansac(
            objects(known), pixels(known), unit, none, rvec, translation, false, 100,
            (3.0 / b.focal).toFloat(), 0.995, inliers, Calib3d.SOLVEPNP_EPNP,
        )
        if (!ok || inliers.rows() < 10 || inliers.rows() * 2 < known.size) return null
        val kept = IntArray(inliers.rows()).also { inliers.get(0, 0, it) }.map { known[it] }
        Calib3d.solvePnPRefineLM(objects(kept), pixels(kept), unit, none, rvec, translation)
        val rotation = Mat().temp()
        Calib3d.Rodrigues(rvec, rotation)
        val r = DoubleArray(9).also { rotation.get(0, 0, it) }
        val t = DoubleArray(3).also { translation.get(0, 0, it) }
        val error = kept.sumOf { (source, target) ->
            val p = a.landmarks.getValue(source).position
            val z = r[6] * p.x + r[7] * p.y + r[8] * p.z + t[2]
            if (z <= 0) return null
            val dx = (r[0] * p.x + r[1] * p.y + r[2] * p.z + t[0]) / z - b.rays[target].x
            val dy = (r[3] * p.x + r[4] * p.y + r[5] * p.z + t[1]) / z - b.rays[target].y
            dx * dx + dy * dy
        }
        val rms = sqrt(error / kept.size) * b.focal
        if (!rms.isFinite() || rms > 3) return null
        b.group = a.group
        b.origin = a.origin
        b.markerId = a.markerId
        for ((source, target) in kept) b.landmarks[target] = a.landmarks.getValue(source)
        return b.pose("pnp_lm", r, t, rms)
    }

    private fun matches(a: View, b: View): List<Pair<Int, Int>> {
        val distances = Mat().temp()
        val indices = Mat().temp()
        Core.batchDistance(a.descriptors, b.descriptors, distances, CvType.CV_32S, indices, Core.NORM_HAMMING, 2)
        val distance = IntArray(2 * a.rays.size).also { distances.get(0, 0, it) }
        val index = IntArray(distance.size).also { indices.get(0, 0, it) }
        return distance.indices.step(2)
            .filter { distance[it] < distance[it + 1] * 0.78 && distance[it] < 65 }
            .sortedBy { distance[it] }
            .distinctBy { index[it] }
            .map { it / 2 to index[it] }
    }

    private fun solve(view: View): JSONObject? {
        val unit = Mat.eye(3, 3, CvType.CV_64F).temp()
        val candidates = recent.map { previous ->
            val pairs = matches(previous, view)
            if (previous.landmarks.isNotEmpty()) localize(previous, view, pairs, unit)?.let { return it }
            previous to pairs
        }
        val (best, pairs) = candidates.maxByOrNull { it.second.size } ?: return null
        if (pairs.size < 16) return null
        return triangulate(best, view, pairs, unit)
    }

    private fun triangulate(a: View, b: View, pairs: List<Pair<Int, Int>>, unit: Mat): JSONObject? {
        val from = Array(pairs.size) { a.rays[pairs[it].first] }
        val to = Array(pairs.size) { b.rays[pairs[it].second] }
        val left = MatOfPoint2f(*from).temp()
        val right = MatOfPoint2f(*to).temp()
        val mask = Mat().temp()
        val tolerance = 2.5 / minOf(a.focal, b.focal)
        val essential = Calib3d.findEssentialMat(left, right, unit, Calib3d.USAC_MAGSAC, 0.999, tolerance, 400, mask).temp()
        if (essential.rows() != 3) return null
        val rotation = Mat().temp()
        val translation = Mat().temp()
        val points = Mat().temp()
        val count = Calib3d.recoverPose(essential, left, right, unit, rotation, translation, 50.0, mask, points)
        if (count < 16 || count * 3 < pairs.size) return null
        val planar = Mat().temp()
        Calib3d.findHomography(left, right, Calib3d.RANSAC, 2 * tolerance, planar, 150, 0.99).temp()
        if (Core.countNonZero(planar) >= count * 0.9) return null

        val inliers = ByteArray(pairs.size).also { mask.get(0, 0, it) }
        fun evaluate(support: Collection<Int>): Fit? {
            val r = DoubleArray(9).also { rotation.get(0, 0, it) }
            val t = DoubleArray(3).also { translation.get(0, 0, it) }
            val xyz = DoubleArray(pairs.size * 4).also { points.get(0, 0, it) }
            val angles = mutableListOf<Double>()
            val cloud = mutableMapOf<Int, Point3>()
            var squaredError = 0.0
            var robustError = 0.0
            for (i in support) {
                val w = xyz[i + 3 * pairs.size]
                val x = xyz[i] / w
                val y = xyz[i + pairs.size] / w
                val z = xyz[i + 2 * pairs.size] / w
                val u = r[0] * x + r[1] * y + r[2] * z
                val v = r[3] * x + r[4] * y + r[5] * z
                val s = r[6] * x + r[7] * y + r[8] * z
                val depth = s + t[2]
                if (z <= 0 || depth <= 0) continue
                val dx = (x / z - from[i].x) * a.focal
                val dy = (y / z - from[i].y) * a.focal
                val du = ((u + t[0]) / depth - to[i].x) * b.focal
                val dv = ((v + t[1]) / depth - to[i].y) * b.focal
                val error = dx * dx + dy * dy + du * du + dv * dv
                if (!error.isFinite() || error > 32.0) continue
                val dot = u * (u + t[0]) + v * (v + t[1]) + s * depth
                val lengthSquared = x * x + y * y + z * z
                val norm = sqrt(lengthSquared * (2 * dot - lengthSquared + 1))
                val angle = Math.toDegrees(acos((dot / norm).coerceIn(-1.0, 1.0)))
                if (!angle.isFinite() || angle < 1.0) continue
                angles += angle
                squaredError += error
                robustError += if (error <= 4.0) error else 4 * sqrt(error) - 4.0
                cloud[i] = Point3(x, y, z)
            }
            if (angles.size < 16) return null
            angles.sort()
            val median = angles[angles.size / 2]
            if (median !in 2.0..45.0) return null
            return Fit(r, t, cloud, median, sqrt(squaredError / (2 * angles.size)), robustError)
        }

        var best = evaluate(pairs.indices.filter { inliers[it].toInt() != 0 }) ?: return null
        val initialRms = best.rms
        val rvec = Mat().temp()
        Calib3d.Rodrigues(rotation, rvec)
        val observations = MatOfPoint2f(*best.cloud.keys.map { to[it] }.toTypedArray()).temp()
        val first = Mat.eye(3, 4, CvType.CV_64F).temp()
        val second = Mat().temp()
        val landmarks = MatOfPoint3f().temp()
        val none = MatOfDouble().temp()
        val xyz = Mat().temp()
        val criteria = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 5, 1e-7)
        var iterations = 0
        while (iterations < 3) {
            landmarks.fromList(best.cloud.values.toList())
            Calib3d.solvePnPRefineLM(landmarks, observations, unit, none, rvec, translation, criteria)
            Calib3d.Rodrigues(rvec, rotation)
            Core.normalize(translation, translation)
            Core.hconcat(listOf(rotation, translation), second)
            Calib3d.triangulatePoints(first, second, left, right, xyz)
            xyz.convertTo(points, CvType.CV_64F)
            val trial = evaluate(best.cloud.keys) ?: break
            if (trial.cloud.size != best.cloud.size || trial.rms >= best.rms || trial.robustError >= best.robustError) break
            best = trial
            iterations++
        }

        val scale = baseline(a, b, best.rotation, best.translation)
        b.group = "${a.id}-${b.id}"
        b.origin = a.id
        for ((i, p) in best.cloud) {
            val (source, target) = pairs[i]
            b.landmarks[target] = Landmark(Point3(p.x * scale, p.y * scale, p.z * scale), a.pixels[source])
        }
        val translationScaled = DoubleArray(3) { best.translation[it] * scale }
        return b.pose("essential", best.rotation, translationScaled, best.rms)
            .put("median_parallax_deg", best.parallax)
            .put("initial_rms_px", initialRms)
            .put("bundle_iterations", iterations)
    }

    private class Fit(
        val rotation: DoubleArray,
        val translation: DoubleArray,
        val cloud: Map<Int, Point3>,
        val parallax: Double,
        val rms: Double,
        val robustError: Double,
    )
}
