package us.z1x.parale.archive

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.json.JSONArray
import org.json.JSONObject

private const val HALF_WINDOW_NS = 50_000_000L
private const val MAX_GAP_NS = 50_000_000L

private class Window(val index: Int, val shot: JSONObject, val mid: Long) {
    val acceleration = DoubleArray(3)
    var sumSquares = 0.0
    var samples = 0
    var motion: JSONObject? = null
}

private class Rotation {
    private var x = 0.0
    private var y = 0.0
    private var z = 0.0
    private var w = 1.0

    fun integrate(dtNs: Long, sumX: Double, sumY: Double, sumZ: Double) {
        val speedSum = sqrt(sumX * sumX + sumY * sumY + sumZ * sumZ)
        if (speedSum == 0.0 || dtNs == 0L) return
        val halfAngle = speedSum * dtNs * 0.25e-9
        val s = sin(halfAngle) / speedSum
        append(s * sumX, s * sumY, s * sumZ, cos(halfAngle))
    }

    fun append(delta: Rotation) = append(delta.x, delta.y, delta.z, delta.w)

    private fun append(dx: Double, dy: Double, dz: Double, dw: Double) {
        val nx = dw * x + w * dx + y * dz - z * dy
        val ny = dw * y + w * dy + z * dx - x * dz
        val nz = dw * z + w * dz + x * dy - y * dx
        w = dw * w - x * dx - y * dy - z * dz
        x = nx
        y = ny
        z = nz
    }

    fun xyzw() = JSONArray().put(x).put(y).put(z).put(w)
}

internal fun addMotion(imu: File, shots: JSONArray) {
    if (imu.length() < 64L) return
    val windows = (0 until shots.length()).mapNotNull { i ->
        val shot = shots.getJSONObject(i)
        if (!shot.optBoolean("clock_realtime")) return@mapNotNull null
        val duration = shot.getLong("exposure_ns") + shot.optLong("rolling_shutter_skew_ns")
        Window(i, shot, shot.getLong("timestamp_ns") + duration / 2)
    }.sortedBy { it.mid }
    if (windows.isEmpty()) return

    var first = 0
    var next = 0
    var previous: Window? = null
    var rotation = Rotation()
    var orientation = Rotation()
    var origin = windows.first()
    var maxGap = 0L
    var last = -1L
    var x = 0.0
    var y = 0.0
    var z = 0.0
    val data = ByteBuffer.allocateDirect(65536).order(ByteOrder.LITTLE_ENDIAN)
    imu.inputStream().channel.use { channel ->
        while (first < windows.size && channel.read(data) > 0) {
            data.flip()
            while (data.remaining() >= 32) {
                val t = data.long
                val ax = data.float
                val ay = data.float
                val az = data.float
                val gx = data.float.toDouble()
                val gy = data.float.toDouble()
                val gz = data.float.toDouble()
                if (t <= last || !gx.isFinite() || !gy.isFinite() || !gz.isFinite()) continue
                while (first < windows.size && windows[first].mid < t - HALF_WINDOW_NS) first++
                var i = first
                while (i < windows.size && windows[i].mid <= t + HALF_WINDOW_NS) {
                    val window = windows[i++]
                    if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) continue
                    window.acceleration[0] += ax
                    window.acceleration[1] += ay
                    window.acceleration[2] += az
                    window.sumSquares += ax * ax + ay * ay + az * az
                    window.samples++
                }

                val gap = t - last
                maxGap = maxOf(maxGap, gap)
                while (next < windows.size && windows[next].mid <= t) {
                    val window = windows[next++]
                    if (window.mid != t && (last < 0L || gap > MAX_GAP_NS)) continue
                    val f = if (window.mid == t) 1.0 else (window.mid - last).toDouble() / (t - last)
                    val mx = x + (gx - x) * f
                    val my = y + (gy - y) * f
                    val mz = z + (gz - z) * f
                    val prior = previous?.takeIf { it.index + 1 == window.index }
                    val continuous = prior != null && maxGap <= MAX_GAP_NS
                    val motion = JSONObject()
                        .put("mid_ns", window.mid)
                        .put("angular_vel_rad_s", sqrt(mx * mx + my * my + mz * mz))
                        .put("continuous", continuous)
                    prior?.let {
                        motion.put("previous_shot_id", it.shot.getString("id")).put("max_gap_ns", maxGap)
                    }
                    if (continuous) {
                        rotation.integrate(window.mid - last, x + mx, y + my, z + mz)
                        motion.put("rotation_to_previous_xyzw", rotation.xyzw())
                        orientation.append(rotation)
                    } else {
                        origin = window
                        orientation = Rotation()
                    }
                    motion.put("gyro_origin_id", origin.shot.getString("id"))
                        .put("rotation_to_origin_xyzw", orientation.xyzw())
                    window.motion = motion
                    previous = window
                    rotation = Rotation()
                    maxGap = if (window.mid == t) 0L else gap
                    last = window.mid
                    x = mx
                    y = my
                    z = mz
                }
                if (previous != null && maxGap <= MAX_GAP_NS) rotation.integrate(t - last, x + gx, y + gy, z + gz)
                last = t
                x = gx
                y = gy
                z = gz
            }
            data.compact()
        }
    }
    for (window in windows) {
        val motion = window.motion ?: continue
        if (window.samples > 0) {
            val mean = DoubleArray(3) { window.acceleration[it] / window.samples }
            val norm = sqrt(mean.sumOf { it * it })
            motion.put("mean_acceleration_mps2", JSONArray(mean)).put("samples", window.samples)
            if (window.samples >= 4 &&
                motion.getDouble("angular_vel_rad_s") < 0.08 &&
                abs(norm - 9.81) < 0.25 &&
                window.sumSquares / window.samples - norm * norm < 0.09
            ) {
                motion.put("estimated_up_device_xyz", JSONArray(DoubleArray(3) { mean[it] / norm }))
            }
        }
        window.shot.put("motion", motion)
    }
}

private fun cameraAxes(meta: JSONObject): DoubleArray? {
    val degrees = meta.optInt("device_orientation_deg", -1)
    if (degrees !in 0..270 || degrees % 90 != 0) return null
    val angle = Math.toRadians(degrees.toDouble())
    val c = cos(angle)
    val s = sin(angle)
    return doubleArrayOf(c, s, 0.0, s, -c, 0.0, 0.0, 0.0, -1.0)
}

private fun matrix(q: JSONArray): DoubleArray {
    val x = q.getDouble(0)
    val y = q.getDouble(1)
    val z = q.getDouble(2)
    val w = q.getDouble(3)
    return doubleArrayOf(
        1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
        2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
        2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)
    )
}

private fun rotate(matrix: DoubleArray, vector: JSONArray) =
    JSONArray(DoubleArray(3) { r -> (0..2).sumOf { c -> matrix[3 * r + c] * vector.getDouble(c) } })

private fun product(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
    val row = i / 3 * 3
    val col = i % 3
    a[row] * b[col] + a[row + 1] * b[col + 3] + a[row + 2] * b[col + 6]
}

internal fun checkRotations(shots: JSONArray, observations: Map<String, JSONObject>) {
    for (i in 0 until shots.length()) {
        val shot = shots.getJSONObject(i)
        val motion = shot.optJSONObject("motion") ?: continue
        val meta = observations[shot.getString("id")] ?: continue
        val axes = cameraAxes(meta) ?: continue
        motion.optJSONArray("estimated_up_device_xyz")?.let { up ->
            motion.put("estimated_up_camera_xyz", rotate(axes, up))
        }
        val pair = meta.optJSONObject("geometry")?.optJSONObject("pair") ?: continue
        val visual = pair.optJSONArray("rotation_row_major") ?: continue
        val origin = pair.optString("from_id")
        val originAxes = cameraAxes(observations[origin] ?: continue) ?: continue
        val lens = shot.getString("physical_id")
        var toDevice = axes
        var current = motion
        for (j in i - 1 downTo 0) {
            val previous = shots.getJSONObject(j)
            if (previous.getString("physical_id") != lens || !current.optBoolean("continuous")) break
            val id = previous.getString("id")
            if (current.getString("previous_shot_id") != id) break
            val q = current.getJSONArray("rotation_to_previous_xyzw")
            current = previous.getJSONObject("motion")
            if (motion.getLong("mid_ns") - current.getLong("mid_ns") > 10_000_000_000L) break
            toDevice = product(matrix(q), toDevice)
            if (id == origin) {
                val reverse = product(originAxes, toDevice)
                val trace = (0..8).sumOf { k -> visual.getDouble(k) * reverse[k % 3 * 3 + k / 3] }
                val error = Math.toDegrees(acos(((trace - 1) / 2).coerceIn(-1.0, 1.0)))
                motion.put("gyro_visual_error_deg", error)
                if (error <= 5.0) {
                    val up = current.optJSONArray("estimated_up_camera_xyz")
                        ?: motion.optJSONArray("estimated_up_camera_xyz")?.let { rotate(reverse, it) }
                    motion.put("estimated_up_group_xyz", up)
                } else {
                    shot.put("geometry_status", "gyro_disagreement")
                }
                break
            }
        }
    }
}
