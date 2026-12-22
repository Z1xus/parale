package us.z1x.parale.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.ImuRateMode
import us.z1x.parale.core.SettingsState

data class ImuSessionStats(
    val imuSamples: Long,
    val envSamples: Long,
    val dropped: Long,
)

class SensorHub(
    context: Context,
) {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val rearLight: Sensor? = findRearLight()
    private val ambient = MutableStateFlow(0f)
    private val lock = Any()
    private var handle = 0L
    private var spectralThread: HandlerThread? = null

    val hasRearSpectral: Boolean = rearLight != null
    internal val availableSensors = buildList {
        val types = manager.getSensorList(Sensor.TYPE_ALL).map { it.type }
        if (Sensor.TYPE_ACCELEROMETER in types || Sensor.TYPE_ACCELEROMETER_UNCALIBRATED in types) add("accelerometer")
        if (Sensor.TYPE_GYROSCOPE in types || Sensor.TYPE_GYROSCOPE_UNCALIBRATED in types) add("gyroscope")
        if (Sensor.TYPE_MAGNETIC_FIELD in types || Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED in types) add("magnetometer")
        if (Sensor.TYPE_PRESSURE in types) add("barometer")
        if (hasRearSpectral) add("rear_light")
    }
    val latestAmbientCct: StateFlow<Float> = ambient.asStateFlow()

    private val spectralListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val v = event.values
                ambient.value = if (v.size >= 3) mccamy(v[0], v[1], v[2]) ?: ambient.value else v.firstOrNull() ?: 0f
            }

            override fun onAccuracyChanged(
                sensor: Sensor,
                accuracy: Int,
            ) = Unit
        }

    fun startSession(
        imuRawPath: String,
        envRawPath: String,
        settings: SettingsState,
    ): Boolean {
        stopSession()
        ambient.value = 0f
        val direct = settings.imuRate == ImuRateMode.DIRECT_MAX
        val started =
            runCatching {
                NativeBridge.startImuSession(imuRawPath, envRawPath, if (direct) 400 else 200, direct, settings.recordMag, settings.recordBaro)
            }.getOrDefault(0L)
        synchronized(lock) { handle = started }
        val sensor = rearLight
        if (settings.recordSpectral && sensor != null) {
            val thread = HandlerThread("parale-spectral").apply { start() }
            spectralThread = thread
            if (!runCatching { manager.registerListener(spectralListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, Handler(thread.looper)) }.getOrDefault(false)) {
                spectralThread = null
                thread.quitSafely()
            }
        }
        return started != 0L
    }

    fun pollMotion(out: FloatArray): Boolean = synchronized(lock) { handle != 0L && NativeBridge.pollMotionState(handle, out) }

    fun currentBytes(): Long = synchronized(lock) { if (handle != 0L) NativeBridge.getImuBytesWritten(handle) else 0L }

    fun stopSession(): ImuSessionStats {
        spectralThread?.let {
            runCatching { manager.unregisterListener(spectralListener) }
            it.quitSafely()
        }
        spectralThread = null
        val counts =
            synchronized(lock) {
                val h = handle
                handle = 0L
                if (h != 0L) runCatching { NativeBridge.stopImuSession(h) }.getOrNull() else null
            } ?: LongArray(0)
        val at = { i: Int -> counts.getOrElse(i) { 0L } }
        return ImuSessionStats(at(0), at(1), at(4))
    }

    private fun findRearLight(): Sensor? {
        val sensors = manager.getSensorList(Sensor.TYPE_ALL)
        val rear = { s: Sensor -> "${s.name} ${s.stringType}".lowercase().let { it.contains("rear") || it.contains("back") } }
        return listOf("spectral", "rgb", "light", "flicker").firstNotNullOfOrNull { key ->
            sensors.firstOrNull { s -> rear(s) && "${s.name} ${s.stringType}".lowercase().contains(key) }
        }
    }

    private fun mccamy(
        r: Float,
        g: Float,
        b: Float,
    ): Float? {
        val x = 0.4124f * r + 0.3576f * g + 0.1805f * b
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        val z = 0.0193f * r + 0.1192f * g + 0.9505f * b
        val sum = x + y + z
        if (sum <= 0f) return null
        val n = (x / sum - 0.3320f) / (0.1858f - y / sum)
        return (449f * n.pow(3) + 3525f * n.pow(2) + 6823.3f * n + 5520.33f).coerceIn(1000f, 20000f)
    }
}
