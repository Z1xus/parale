package us.z1x.parale.capture

import android.os.PowerManager
import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge

internal class FrameTracker(private val file: File) : AutoCloseable {
    private val handle = NativeBridge.createTracker()
    private val values = FloatArray(31 + 3 * 192)
    private val buffer = ByteBuffer.allocate(32 + values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    private var stream: BufferedOutputStream? = null
    private var lastTime = 0L
    private var lastKey = 0L
    private var lastLens = -1
    private var group = 0
    private var highestId = 0
    private var previousHint: String? = null
    private var hintSince = 0L
    private val recent = ArrayDeque<Frame>()

    private class Frame(val time: Long, val lens: Int, val group: Int, val count: Int, val matches: Int, val quality: FloatArray)

    @Volatile
    var hint: String? = null
        private set

    fun reset() {
        lastTime = 0
        synchronized(recent) { recent.clear() }
        hint = null
        previousHint = null
    }

    fun accept(y: ByteBuffer, width: Int, height: Int, stride: Int, time: Long, lens: Int, thermal: Int) {
        if (handle == 0L || thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
            reset()
            return
        }
        val interval = when {
            thermal >= PowerManager.THERMAL_STATUS_MODERATE -> 190_000_000L
            values[3] > 10f -> 60_000_000L
            else -> 90_000_000L
        }
        val delta = time - lastTime
        if (delta == 0L) return
        val reset = lastTime == 0L || delta !in 1..400_000_000L || lens != lastLens
        if (!reset && delta < interval) return
        val count = NativeBridge.track(handle, y, width, height, stride, reset, values)
        if (count < 0) return
        if (reset) group++
        lastTime = time
        lastLens = lens
        var matches = 0
        var maxId = highestId
        for (i in 0 until count) {
            val id = values[31 + 3 * i].toInt()
            if (!reset && id <= highestId) matches++
            maxId = maxOf(maxId, id)
        }
        highestId = maxId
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
            recent.addLast(Frame(time, lens, group, count, matches, values.copyOf(31)))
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
            .put("matches", f.matches)
            .put("sharpness", f.quality[0].toDouble())
            .put("dark", f.quality[1].toDouble())
            .put("clipped", f.quality[2].toDouble())
            .put("motion_px", f.quality[3].toDouble())
            .put("tiles", JSONArray(f.quality.drop(4)))
    }

    override fun close() {
        if (handle != 0L) NativeBridge.freeTracker(handle)
        stream?.close()
    }
}
