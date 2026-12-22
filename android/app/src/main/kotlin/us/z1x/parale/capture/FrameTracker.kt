package us.z1x.parale.capture

import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.Scan

internal class FrameTracker(private val file: File, private val scan: MutableStateFlow<Scan?>) : AutoCloseable {
    private val handle = NativeBridge.createTracker()
    private val cost = AnalysisCost(5_000_000L)
    private val values = FloatArray(31 + 3 * AnalysisLevel.HIGH.points)
    private val buffer = ByteBuffer.allocate(32 + values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    private var stream: BufferedOutputStream? = null
    private var lastTime = 0L
    private var lastKey = 0L
    private var lastLens = -1
    private var lastLevel: AnalysisLevel? = null
    private var group = 0
    private var highestId = 0
    private var previousHint: String? = null
    private var hintSince = 0L
    private val recent = ArrayDeque<Frame>()

    private class Frame(val time: Long, val lens: Int, val group: Int, val count: Int, val matches: Int, val level: AnalysisLevel, val quality: FloatArray)

    @Volatile
    var hint: String? = null
        private set

    fun reset() {
        lastTime = 0
        synchronized(recent) { recent.clear() }
        hint = null
        previousHint = null
        scan.value = null
    }

    fun accept(y: ByteBuffer, width: Int, height: Int, stride: Int, time: Long, lens: Int, rotation: Int, aspect: Float, limit: AnalysisLevel?) {
        if (handle == 0L || limit == null) {
            if (lastTime != 0L) reset()
            return
        }
        val level = minOf(limit, cost.level)
        val delta = time - lastTime
        if (delta == 0L) return
        val reset = lastTime == 0L || delta !in 1..400_000_000L || lens != lastLens || level != lastLevel
        if (!reset && delta < level.intervalNs) return
        val start = System.nanoTime()
        val count = NativeBridge.track(handle, y, width, height, stride, reset, level.trackingEdge, level.points, values)
        if (count < 0) {
            scan.value = null
            return
        }
        cost.record(System.nanoTime() - start, level)
        if (reset) group++
        lastLevel = level
        lastTime = time
        lastLens = lens
        var matches = 0
        var maxId = highestId
        val points = FloatArray(2 * count)
        var fresh = count
        for (i in 0 until count) {
            val id = values[31 + 3 * i].toInt()
            val slot = if (!reset && id <= highestId) matches++ else --fresh
            points[2 * slot] = values[32 + 3 * i]
            points[2 * slot + 1] = values[33 + 3 * i]
            maxId = maxOf(maxId, id)
        }
        highestId = maxId
        scan.value = Scan(width, height, rotation, aspect, points, matches)
        val key = reset || time - lastKey >= 2_000_000_000L ||
            (time - lastKey >= 350_000_000L && matches >= 12 && values[3] > 2f)
        if (key) lastKey = time
        val suggestion = when {
            values[17] > 0.6f -> "Add light"
            values[18] > 0.25f -> "Reduce glare"
            count < 12 -> "Include more detail"
            !reset && matches < 8 -> "Move slower"
            else -> null
        }
        if (reset || suggestion != previousHint) {
            previousHint = suggestion
            hintSince = time
            hint = null
        } else if (time - hintSince >= 450_000_000L) {
            hint = suggestion
        }
        synchronized(recent) {
            if (reset) recent.clear()
            if (recent.size == 12) recent.removeFirst()
            recent.addLast(Frame(time, lens, group, count, matches, level, values.copyOf(31)))
        }
        buffer.clear()
        buffer.putLong(time).putInt(group).putInt(lens).putInt(width).putInt(height).putInt(count).putInt(if (key) 1 else 0)
        for (i in 0 until 31 + 3 * count) buffer.putFloat(values[i])
        val output = stream ?: file.outputStream().buffered(65536).also { stream = it }
        output.write(buffer.array(), 0, buffer.position())
    }

    fun nearest(time: Long, lens: Int): JSONObject? {
        val f = synchronized(recent) { recent.minByOrNull { abs(it.time - time) } } ?: return null
        if (f.lens != lens || abs(f.time - time) > 200_000_000L) return null
        return JSONObject()
            .put("timestamp_ns", f.time)
            .put("camera_index", f.lens)
            .put("group", f.group)
            .put("features", f.count)
            .put("max_features", f.level.points)
            .put("max_edge_px", f.level.trackingEdge)
            .put("matches", f.matches)
            .put("sharpness", f.quality[0].toDouble())
            .put("dark", f.quality[1].toDouble())
            .put("clipped", f.quality[2].toDouble())
            .put("motion_px", f.quality[3].toDouble())
            .put("tiles", JSONArray(f.quality.drop(4)))
    }

    override fun close() {
        scan.value = null
        if (handle != 0L) NativeBridge.freeTracker(handle)
        stream?.close()
    }
}
