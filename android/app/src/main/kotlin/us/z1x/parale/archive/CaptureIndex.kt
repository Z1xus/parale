package us.z1x.parale.archive

import java.io.File
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.capture.calibrate
import us.z1x.parale.capture.lensProfile
import us.z1x.parale.core.writeAtomic

internal fun Snapshot.indexShots(entries: JSONArray): Pair<JSONObject, JSONObject?> {
    val observations = mutableMapOf<String, JSONObject>()
    val references = JSONArray()
    val planes = JSONArray()
    val rulers = JSONArray()
    val pairs = JSONArray()
    val passes = depths.filter { it.cameraTimestampNs > 0 }.groupBy { it.passId }
    for (i in 0 until entries.length()) {
        val entry = entries.getJSONObject(i)
        entry.put("geometry_status", if (entry.isNull("preview_path")) "no_preview" else "not_analyzed")
        val spec = specs.firstOrNull { it.physicalId == entry.getString("physical_id") }
        entry.put("clock_realtime", spec?.timestampSource == "REALTIME")
        val id = entry.getString("id")
        val file = files.metadata(id)
        if (!file.isFile) continue
        val meta = runCatching { JSONObject(file.readText()) }.getOrNull() ?: continue
        val time = entry.getLong("timestamp_ns")
        val nearest = passes[meta.optInt("depth_pass_id", -1)]?.minByOrNull { abs(it.cameraTimestampNs - time) }
        if (nearest != null && abs(nearest.cameraTimestampNs - time) <= 200_000_000L) {
            entry.put("depth_frame_id", nearest.id)
                .put("depth_offset_ns", nearest.cameraTimestampNs - time)
                .put("depth_sample_offset_ns", nearest.timestampNs - nearest.frameTimestampNs)
        }
        entry.put("meta_path", "meta/$id.json")
            .put("orientation_deg", meta.opt("orientation_deg"))
            .put("blur_score", meta.opt("blur_score") ?: JSONObject.NULL)
        val tracking = meta.optJSONObject("tracking")
        if (tracking != null) {
            entry.put("track_group", tracking.getInt("group"))
                .put("clipped", tracking.getDouble("clipped"))
                .put("dark", tracking.getDouble("dark"))
        }
        observations[id] = meta
        val geometry = meta.optJSONObject("geometry") ?: continue
        entry.put("geometry_status", geometry.optString("status"))
        geometry.optJSONObject("ruler")?.let {
            entry.put("ruler", it)
            rulers.put(id)
        }
        val markers = geometry.optJSONArray("markers")
        if (markers != null && markers.length() > 0) {
            entry.put("markers", markers)
            references.put(id)
            if ((0 until markers.length()).any { markers.getJSONObject(it).has("marker_to_camera") }) planes.put(id)
        }
        geometry.optJSONObject("pair")?.let { pair ->
            val summary = JSONObject().put("to_id", id)
            for (key in listOf("from_id", "group_id", "method", "scale", "inliers", "rms_px", "median_parallax_deg")) {
                summary.put(key, pair.opt(key))
            }
            pairs.put(summary)
        }
    }
    if (files.imu.isFile) {
        addMotion(files.imu, entries)
        checkRotations(entries, observations)
    }
    val size = captureSettings.optDouble("marker_size_mm", 0.0).toFloat()
    val candidate = File(files.dir, "calibration_candidate.json")
    val fit = if (references.length() >= 10) runCatching { calibrate(shots, size, observations) }.getOrNull() else null
    if (fit != null) writeAtomic(candidate, fit.toString())
    val selected = rankedShots(entries)
    val analysis = JSONObject()
        .put("recommended_shots", JSONArray(selected.take(8).map { it.getString("id") }))
        .put("marker_views", references)
        .put("metric_plane_views", planes)
        .put("ruler_candidates", rulers)
        .put("marker_dictionary", "DICT_4X4_50")
        .put("pairs", pairs)
        .put("depth_frames", depths.size)
        .put("scale", when {
            planes.length() > 0 -> "marker_plane"
            depths.isNotEmpty() -> "depth_pass_only"
            else -> "unverified"
        })
        .put("profiles_file", files.calibration.takeIf { it.isFile }?.name)
        .put("calibration_candidate", fit?.let { candidate.name })
    return analysis to fit?.let(::lensProfile)
}

internal fun rankedShots(entries: JSONArray): List<JSONObject> {
    val ranked = List(entries.length()) { entries.getJSONObject(it) }.sortedByDescending(::priority)
    return (ranked.distinctBy { it.getString("physical_id") } + ranked).distinct()
}

private fun priority(shot: JSONObject): Double {
    val motion = shot.optJSONObject("motion") ?: shot
    val smear = motion.optDouble("angular_vel_rad_s", 0.0) * shot.optLong("exposure_ns") * 1e-6
    val evidence = when {
        shot.has("markers") -> 2.0
        shot.has("ruler") -> 1.0
        shot.optString("geometry_status") == "relative_pose" -> 0.3
        else -> 0.0
    }
    return evidence - shot.optDouble("blur_score", 0.25) - shot.optDouble("clipped", 0.0) -
        shot.optDouble("dark", 0.0) - smear.coerceIn(0.0, 4.0) * 0.25
}

internal fun archiveGuide(manifest: JSONObject): String {
    val analysis = manifest.optJSONObject("analysis")
    val counts = manifest.getJSONObject("counts")
    val first = analysis?.optJSONArray("recommended_shots")
    val share = manifest.optJSONObject("share")
    return buildString {
        appendLine("# Parale ${manifest.getString("session_id")}")
        appendLine()
        appendLine("Captured ${counts.getInt("photos")} photos, ${counts.getInt("videos")} videos and ${counts.optInt("depth_frames")} depth frames.")
        if (share != null) appendLine("Compact copy. See share.omitted in manifest.json. Request missing originals by session and shot ID.")
        if (manifest.has("capabilities")) {
            appendLine("Check capabilities and cameras for available hardware. Use shots[].format and videos[].mime for the formats captured. Capture settings describe requests.")
            if (!manifest.has("tracking")) appendLine("No live feature tracks were saved.")
            if (manifest.getJSONObject("telemetry").optLong("imu_samples") == 0L) appendLine("No IMU samples were recorded. Use image geometry only for camera motion.")
        }
        if (first != null && first.length() > 0) appendLine("Inspect $first first. Ranking favours markers, low motion and lens diversity.")
        if (analysis != null) {
            appendLine("Scale status is ${analysis.getString("scale")}. Marker views are ${analysis.getJSONArray("marker_views")}.")
            if (analysis.optString("scale") == "marker_plane") appendLine("Plane maps are available for ${analysis.getJSONArray("metric_plane_views")}. Verify the entered side length on the physical marker.")
        }
        val rulers = analysis?.optJSONArray("ruler_candidates")
        if (rulers != null && rulers.length() > 0) appendLine("Check tape or ruler candidates in $rulers. Each ruler.line_px runs from x0,y0 to x1,y1 at ruler.image_size_px. Confirm units on the original.")
        appendLine()
        appendLine("Read manifest.json. Use overview_tiles and the contact sheet if present. Locate details in previews, then fit edges and markings on the original files. Check orientation_deg before rotating.")
        appendLine("For dimensions and fit, give shot IDs, units, scale source and uncertainty. Separate direct readings, image estimates and assumptions. Check a span excluded from fitting. Report missing views before claiming a tolerance.")
        appendLine("A ruler must lie on the measured plane. The marker size is the outer black square in mm. Never use focus distance, a drawing or an assumed product size as measured depth.")
        appendLine()
        appendLine("Each shot's meta_path can include tracking and geometry. Markers use upright preview pixels, top left centre (0,0). Camera axes point right, down and forward. Marker pose maps its centre to camera coordinates in mm.")
        appendLine("Use distortion_opencv [k1,k2,p1,p2,k3] with the preview intrinsics. Apply undistorted_px_to_plane_mm to [u,v,1] and divide by the third coordinate. This 3×3 row-major map is valid only on the marker plane.")
        appendLine("preview_to_shot_estimate_2x3 maps upright pixels to unrotated original pixels by centre crop. Check against real edges before measuring. profile_index is zero-based in profiles_file.")
        appendLine("Pair rotation and translation map points_xyz from the group origin to the current camera. Only marker_mm is metric. Never combine unrelated groups or move scale across disconnected views. RMS measures fit, not accuracy.")
        appendLine("Each matches_px row gives the corresponding point's x,y in the from_id and current upright previews, in that order.")
        appendLine("Camera lens poses describe hardware. Zero distortion with distortion_calibrated=false means unknown. Check the physical lens and focus before applying a calibration candidate.")
        appendLine("Use hardware time only for REALTIME cameras. IMU uses Android axes, +X right, +Y up, +Z out of screen. Acceleration includes gravity. IMU rows use gyro timestamps and latest acceleration. Environment kind 3 preserves accelerometer times.")
        appendLine("Motion rotations map current device axes to the previous shot or gyro_origin_id and can drift. estimated_up_group_xyz uses the visual group origin.")
        appendLine("Check motion.gyro_visual_error_deg before using a pose. Large disagreement can indicate mismatches, changing lens axes or clock error.")
        appendLine("Tracking uses unrotated YUV pixels and zero-based camera indices. A keyframe flags a track sample without an image. Match IDs only in consecutive records of a group.")
        appendLine("Tiles are a 3×3 row-major grid of Laplacian energy, dark fraction (Y ≤ 20) and clipped fraction (Y ≥ 233). Video strips show up to four nearest keyframes in time order.")
        appendLine("ARCore depth is little-endian uint16 mm, zero invalid. Confidence is uint8. Poses map the camera to a Y-up world in metres, looking down -Z. Each pass has its own frame. Check colour and depth timestamps.")
        if (counts.optInt("depth_frames") > 0 && counts.optInt("photos") > 0) {
            appendLine("depth_frame_id links a frame from the same pass. depth_offset_ns is camera time minus photo time. depth_sample_offset_ns is raw depth time minus frame time. Older depth can be reprojected. Check motion and register the views before measuring.")
        }
    }
}
