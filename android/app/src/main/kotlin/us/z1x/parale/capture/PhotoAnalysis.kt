package us.z1x.parale.capture

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.writeAtomic

internal class PhotoAnalysis(
    scope: CoroutineScope,
    private val camera: CameraEngine,
    files: SessionFiles,
    markerSizeMm: Float,
    profiles: List<JSONObject>,
) {
    private val queue = Channel<ShotRecord>(2, BufferOverflow.DROP_OLDEST)

    @Volatile private var suggestion: Pair<Long, String>? = null
    val hint get() = suggestion?.takeIf { SystemClock.elapsedRealtime() < it.first }?.second

    private val worker = scope.launch(Dispatchers.IO) {
        val cost = AnalysisCost(180_000_000L)
        var geometry: Geometry? = null
        var previousLens: String? = null
        var noScale = 0
        try {
            for (shot in queue) {
                val level = minOf(camera.analysisLimit.current() ?: continue, cost.level)
                val spec = camera.specs.firstOrNull { it.physicalId == shot.physicalId }
                try {
                    val file = files.metadata(shot.id)
                    val meta = JSONObject(file.readText())
                    val solver = geometry ?: Geometry(markerSizeMm, profiles).also { geometry = it }
                    val start = System.nanoTime()
                    val result = solver.add(shot, spec, meta.getInt("orientation_deg"), level.photoEdge)
                    cost.record(System.nanoTime() - start, level)
                    writeAtomic(file, meta.put("geometry", result).toString())
                    val marker = result.optJSONArray("markers")?.optJSONObject(0)
                    noScale = if (marker != null || result.has("ruler")) 0 else noScale + 1
                    val status = result.optString("status")
                    val message = when {
                        status == "no_intrinsics" -> null
                        marker != null && markerSizeMm > 0f && !marker.has("marker_to_camera") -> "Move closer to the reference"
                        marker != null -> null
                        noScale == 3 -> "Add a scale reference"
                        status == "insufficient_geometry" && previousLens != shot.physicalId -> "Overlap with earlier photos"
                        status == "insufficient_geometry" -> "Step sideways and keep overlap"
                        status == "few_features" -> "Include more detail"
                        else -> null
                    }
                    previousLens = shot.physicalId
                    suggestion = message?.let { SystemClock.elapsedRealtime() + 2200L to it }
                } catch (e: Exception) {
                    Log.w("Parale", "Photo analysis unavailable", e)
                }
            }
        } catch (e: LinkageError) {
            Log.w("Parale", "Geometry unavailable", e)
        } finally {
            geometry?.close()
        }
    }

    fun submit(shot: ShotRecord) {
        if (shot.previewPath != null) queue.trySend(shot)
    }

    suspend fun finish() {
        queue.close()
        worker.join()
    }
}
