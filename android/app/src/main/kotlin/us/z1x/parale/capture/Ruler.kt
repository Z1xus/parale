package us.z1x.parale.capture

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

internal fun rulerCandidate(gray: Mat): JSONObject? {
    val edges = Mat()
    val lines = Mat()
    try {
        Imgproc.resize(gray, edges, Size(), 0.5, 0.5, Imgproc.INTER_AREA)
        Imgproc.Canny(edges, edges, 40.0, 90.0)
        Imgproc.HoughLinesP(edges, lines, 1.0, PI / 180, 35, 50.0, 7.0)
        if (lines.empty()) return null
        val segments = IntArray(minOf(20, lines.total().toInt()) * 4)
        lines.get(0, 0, segments)
        val pixels = ByteArray(gray.cols() * gray.rows())
        gray.get(0, 0, pixels)
        return ticks(pixels, gray.cols(), gray.rows(), segments)
    } finally {
        lines.release()
        edges.release()
    }
}

private fun ticks(pixels: ByteArray, width: Int, height: Int, segments: IntArray): JSONObject? {
    fun pixel(x: Int, y: Int) = if (x in 0 until width && y in 0 until height) pixels[y * width + x].toInt() and 255 else 0
    val profile = IntArray(maxOf(width, height))
    val marks = IntArray(50)
    val phases = DoubleArray(5)
    var best: JSONObject? = null
    var bestCount = 0
    for (i in segments.indices step 4) {
        val x0 = 2 * segments[i] + 1
        val y0 = 2 * segments[i + 1] + 1
        val dx = 2 * (segments[i + 2] - segments[i])
        val dy = 2 * (segments[i + 3] - segments[i + 1])
        val length = maxOf(abs(dx), abs(dy))
        val sx = dx.toDouble() / length
        val sy = dy.toDouble() / length
        val nx = if (abs(dy) > abs(dx)) -dy.sign else 0
        val ny = if (nx == 0) dx.sign else 0
        val scale = hypot(sx, sy)
        for (offset in -9..9) {
            if (abs(offset) < 2) continue
            fun x(k: Int) = x0 + (k * sx).roundToInt() + offset * nx
            fun y(k: Int) = y0 + (k * sy).roundToInt() + offset * ny

            fun hasMajorTicks(count: Int, pitch: Double): Boolean {
                for (depth in 0..3) {
                    val shift = offset.sign * pitch * (1.25 + 0.5 * depth) / scale
                    phases.fill(0.0)
                    var sum = 0.0
                    var squares = 0.0
                    var gain = 0.0
                    for (j in 0 until count) {
                        val mark = marks[j]
                        val inner = pixel((x(mark) - sy * shift).roundToInt(), (y(mark) + sx * shift).roundToInt())
                        phases[j % 5] += inner.toDouble()
                        gain += inner - profile[mark]
                        sum += inner
                        squares += inner * inner
                    }
                    if (gain < 12 * count) continue
                    val mean = sum / count
                    val contrast = mean - phases.min() * 5 / count
                    if (contrast >= 24 && contrast * contrast >= 1.2 * (squares / count - mean * mean)) return true
                }
                return false
            }

            for (k in 0 until length) {
                val u = x(k)
                val v = y(k)
                profile[k] = (pixel(u, v) + pixel(u + nx, v + ny) + pixel(u - nx, v - ny)) / 3
            }
            var n = 0
            for (k in 1 until length - 1) {
                val value = profile[k]
                val a = profile[k - 1]
                val b = profile[k + 1]
                if (value >= minOf(a, b) || a + b - 2 * value <= 14 || maxOf(a, b) <= 42) continue
                if (n > 0) {
                    val gap = k - marks[n - 1]
                    if (gap > 10) {
                        n = 0
                    } else if (n > 1 && abs(gap - (marks[n - 1] - marks[0]).toDouble() / (n - 1)) > 1.2) {
                        marks[0] = marks[n - 1]
                        n = 1
                    }
                }
                if (n == marks.size) break
                marks[n++] = k
                if (n < 20 || n % 5 != 0 || n <= bestCount) continue
                val pitch = (k - marks[0]).toDouble() / (n - 1)
                if (pitch < 2.1 || (1 until n).any { abs(marks[it] - marks[0] - it * pitch) > 1.3 }) continue
                if (!hasMajorTicks(n, pitch)) continue
                bestCount = n
                best = JSONObject()
                    .put("status", "candidate")
                    .put("image_size_px", JSONArray(listOf(width, height)))
                    .put("line_px", JSONArray(listOf(x(marks[0]), y(marks[0]), x(k), y(k))))
                    .put("tick_count", n)
                    .put("tick_spacing_px", pitch * scale)
                    .put("major_every_ticks", 5)
                if (n == marks.size) return best
            }
        }
    }
    return best
}
