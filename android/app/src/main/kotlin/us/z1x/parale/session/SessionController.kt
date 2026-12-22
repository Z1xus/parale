package us.z1x.parale.session

import android.app.Application
import android.graphics.SurfaceTexture
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.archive.Exporter
import us.z1x.parale.archive.SessionStore
import us.z1x.parale.archive.Snapshot
import us.z1x.parale.archive.settingsJson
import us.z1x.parale.capture.CameraEngine
import us.z1x.parale.capture.DepthEngine
import us.z1x.parale.capture.PhotoAnalysis
import us.z1x.parale.capture.SensorHub
import us.z1x.parale.capture.readCalibration
import us.z1x.parale.core.ActiveMode
import us.z1x.parale.core.CaptureHudState
import us.z1x.parale.core.DepthRecord
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.PhotoFormat
import us.z1x.parale.core.SegmentRecord
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.SettingsStore
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoRecord
import us.z1x.parale.core.writeAtomic

private sealed interface SessionState {
    data object Inactive : SessionState
    data object Starting : SessionState
    class Active(val run: Capture) : SessionState
    class Finishing(val progress: FinishProgress) : SessionState
    class Finished(val summary: SessionSummary, val profile: JSONObject? = null) : SessionState
    class Failed(val message: String) : SessionState
    data object Discarding : SessionState
}

private class Capture(
    val files: SessionFiles,
    val settings: SettingsState,
    var cameraId: String,
    val analysis: PhotoAnalysis,
    onDepth: (Capture, DepthRecord) -> Unit,
) {
    val captureSettings = settingsJson(settings)
    var imuStarted = false
    val createdMs = System.currentTimeMillis()
    val startNs = SystemClock.elapsedRealtimeNanos()
    val shots = mutableListOf<ShotRecord>()
    val videos = mutableListOf<VideoRecord>()
    val depths = mutableListOf<DepthRecord>()
    val segments = mutableListOf<SegmentRecord>()
    var hud by mutableStateOf(CaptureHudState())
    var shotIndex = 0
    var videoAttempt = 0L
    val depth = DepthEngine.Output(files) { onDepth(this, it) }
    var shotBytes = 0L
    var otherBytes = 0L
    private var segmentStart = startNs
    private var segmentMode = "camera"

    fun split(id: String, mode: String = "camera"): Long {
        val now = SystemClock.elapsedRealtimeNanos()
        segments += SegmentRecord(segments.size, segmentMode, segmentStart, now, cameraId)
        segmentStart = now
        segmentMode = mode
        cameraId = id
        return now
    }

    fun estimate(pending: Int): Long {
        val raw = if (settings.losslessRaw) 9_500_000L else 25_000_000L
        val average = if (shots.isNotEmpty()) {
            shotBytes / shots.size
        } else {
            when (settings.photoFormat) {
                PhotoFormat.HEIC_10 -> 3_000_000L
                PhotoFormat.RAW_DNG -> raw
                PhotoFormat.RAW_AND_HEIC -> raw + 3_000_000L
            }
        }
        return shotBytes + otherBytes + pending * average
    }
}

class SessionController(app: Application) : AndroidViewModel(app) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val transitions = Mutex()
    private val sensors = SensorHub(app)
    private val camera = CameraEngine(app)
    private val depth = DepthEngine(app)
    val prefs = SettingsStore(app)
    val store = SessionStore(app, scope)
    val exporter = Exporter(app, scope, prefs)
    private val calibration = app.getSharedPreferences("calibration", 0)
    private var profiles by mutableStateOf(
        JSONArray(calibration.getString("profiles", "[]")).let { list -> List(list.length(), list::getJSONObject) },
    )
    val calibrationLabels get() = profiles.map { profile ->
        val id = profile.getString("physical_id")
        val lens = camera.lenses.firstOrNull { it.physicalId == id }?.let { "${it.label}× lens" } ?: "Lens $id"
        "$lens (${profile.getInt("width")} × ${profile.getInt("height")})"
    }
    val previewSize = camera.previewSize
    val scan = camera.scan
    val pendingWriteCount = camera.pendingWriteCount
    var recovery by mutableStateOf<FinishProgress?>(null)
        private set
    val hasRearSpectral = sensors.hasRearSpectral
    private var state by mutableStateOf<SessionState>(SessionState.Inactive)
    private val active get() = (state as? SessionState.Active)?.run
    private var surface: SurfaceTexture? = null
    private var viewLong = 0
    private var visible = false
    private var arCoreInstalled by mutableStateOf<Boolean?>(null)
    val arCoreAvailable get() = arCoreInstalled == true
    var message by mutableStateOf<String?>(null)
    val capturing get() = state != SessionState.Inactive && state != SessionState.Discarding
    val volumeShutter get() = active?.settings?.volumeShutter == true
    val hud get() = active?.hud ?: CaptureHudState()
    val progress get() = when (val current = state) {
        is SessionState.Finishing -> current.progress
        is SessionState.Finished -> FinishProgress(FinishStage.DONE, 1f, outputSession = current.summary)
        is SessionState.Failed -> FinishProgress(FinishStage.ERROR, detail = current.message)
        else -> FinishProgress()
    }

    init {
        camera.probeCamerasAsync()
        depth.checkAvailability { arCoreInstalled = it }
    }

    private fun serial(block: suspend () -> Unit) {
        scope.launch { transitions.withLock { block() } }
    }

    private fun lensId() = camera.lenses[camera.activeLensIndex.value].cameraId

    fun preWarm() {
        if (visible && state == SessionState.Inactive && !(arCoreAvailable && prefs.state.value.arCoreEnabled)) camera.preWarmOpen()
    }

    val onSaveProfile: (() -> Unit)?
        get() {
            val finished = state as? SessionState.Finished ?: return null
            val profile = finished.profile ?: return null
            return {
                saveProfile(profile)
                state = SessionState.Finished(finished.summary)
                message = "Lens profile saved"
            }
        }

    private fun saveProfile(value: JSONObject) {
        val fields = listOf("physical_id", "width", "height", "focus_diopters")
        profiles = listOf(value) + profiles.filterNot { saved -> fields.all { saved.optString(it) == value.optString(it) } }
        calibration.edit { putString("profiles", JSONArray(profiles).toString()) }
    }

    fun importCalibration(uri: Uri) = serial {
        try {
            val value = withContext(Dispatchers.IO) {
                val stream = requireNotNull(getApplication<Application>().contentResolver.openInputStream(uri))
                stream.use(::readCalibration)
            }
            saveProfile(value)
        } catch (_: Exception) {
            message = "Select a Parale calibration for this device"
        }
    }

    fun clearCalibration() {
        calibration.edit { remove("profiles") }
        profiles = emptyList()
    }

    fun open() {
        if (state != SessionState.Inactive) return
        state = SessionState.Starting
        serial {
            val cameraId = camera.initialCameraId()
            if (cameraId == null) {
                state = SessionState.Inactive
                message = "No rear camera is available"
                return@serial
            }
            val files = try {
                store.createSession()
            } catch (e: Exception) {
                state = SessionState.Inactive
                camera.closeCamera()
                message = e.message ?: "Could not start the scan"
                return@serial
            }
            val settings = prefs.state.value
            val selected = profiles.takeIf { it.isNotEmpty() }?.let {
                try {
                    withContext(Dispatchers.IO) { writeAtomic(files.calibration, JSONArray(it).toString()) }
                    it
                } catch (_: java.io.IOException) {
                    message = "Could not save lens profile. Using device calibration."
                    null
                }
            }.orEmpty()
            val analysis = PhotoAnalysis(scope, camera, files, settings.markerSizeMm, selected)
            val run = Capture(files, settings, cameraId, analysis) { capture, frame ->
                scope.launch {
                    capture.depths += frame
                    capture.otherBytes += frame.bytes
                    capture.hud = capture.hud.copy(depthCount = capture.depths.size)
                    store.persist(snapshot(capture))
                }
            }
            camera.startTracking(files, if (arCoreAvailable && settings.arCoreEnabled) { id -> depth.share(id, run.depth) } else null)
            run.imuStarted = withContext(Dispatchers.IO) { sensors.startSession(files.imu.path, files.env.path, run.settings) }
            if (!run.imuStarted) message = "Motion sensors are off"
            state = SessionState.Active(run)
            attach()
            store.persist(snapshot(run))
            scope.launch {
                val motion = FloatArray(8)
                while (isActive && active === run) {
                    tick(run, motion)
                    delay(66)
                }
            }
        }
    }

    fun resume() {
        visible = true
        attach()
    }

    fun pause() {
        visible = false
        val run = active
        serial {
            if (run != null && active === run) stopMode(run, false)
            if (!visible) camera.closeCamera()
        }
    }

    fun surfaceReady(texture: SurfaceTexture, width: Int, height: Int) {
        surface = texture
        viewLong = maxOf(width, height)
        attach()
    }

    fun surfaceDestroyed(texture: SurfaceTexture) {
        if (surface !== texture) return
        surface = null
        val run = active ?: return
        if (run.hud.mode is ActiveMode.Depth || run.hud.mode == ActiveMode.ReleasingCamera) return
        serial {
            if (active === run && surface == null) {
                stopMode(run, false)
                camera.closeCamera()
            }
        }
    }

    private fun attach() {
        val run = active ?: return
        if (!visible || run.hud.mode != ActiveMode.Camera) return
        surface?.takeUnless { it.isReleased }?.let { camera.attachPreviewTexture(it, viewLong, run.settings) }
    }

    private fun tick(run: Capture, motion: FloatArray) {
        val ready = sensors.pollMotion(motion)
        val current = run.hud
        val now = SystemClock.elapsedRealtime()
        val clip = current.mode as? ActiveMode.Video
        val angle = if (ready && !current.orientationLocked && !current.isRecordingVideo) orientation(motion[0], motion[1], current.deviceOrientationDeg) else current.deviceOrientationDeg
        run.hud = current.copy(
            elapsedMs = (now - run.startNs / 1_000_000) / 1000 * 1000,
            predictedBytes = run.estimate(camera.pendingWriteCount.value) + camera.liveVideoBytesEstimate.value + sensors.currentBytes(),
            deviceOrientationDeg = angle,
            blurWarning = ready && motion[6] > 0.35f,
            guidance = camera.guidance ?: run.analysis.hint,
            lenses = camera.lenses,
            activeLensIndex = camera.activeLensIndex.value,
            aeAfLocked = camera.aeAfLocked.value,
            videoElapsedMs = clip?.startedMs?.let { (now - it) / 1000 * 1000 } ?: 0L,
            arCoreAvailable = arCoreAvailable,
            depthTrackingOk = depth.isTrackingOk.value,
        )
    }

    private fun orientation(gx: Float, gy: Float, current: Int): Int {
        if (hypot(gx, gy) < 3f) return current
        val angle = (Math.toDegrees(atan2(-gx, gy).toDouble()).toFloat() + 360f) % 360f
        val off = abs((angle - current + 540f) % 360f - 180f)
        return if (off > 54f) (angle / 90f).roundToInt() % 4 * 90 else current
    }

    fun toggleOrientation() {
        val run = active ?: return
        if (!run.hud.isRecordingVideo) run.hud = run.hud.copy(orientationLocked = !run.hud.orientationLocked)
    }

    private fun snapshot(run: Capture) = with(run) {
        Snapshot(
            files, createdMs, startNs, camera.specs, shots.toList(), videos.toList(), depths.toList(), segments.toList(),
            arCoreUsed = depths.isNotEmpty() || segments.any { it.mode == "arcore" },
            captureSettings = captureSettings,
            capabilities = JSONObject()
                .put("sensors", JSONArray(sensors.availableSensors))
                .put("imu_started", imuStarted)
                .put("arcore_installed", arCoreInstalled),
        )
    }

    fun shoot() {
        val run = active ?: return
        if (!visible || run.hud.mode != ActiveMode.Camera) return
        val motion = FloatArray(8)
        if (!sensors.pollMotion(motion)) motion.fill(Float.NaN)
        camera.captureStill(
            run.files, { run.shotIndex++ }, run.settings, run.hud.deviceOrientationDeg, motion.copyOf(3), motion[6], sensors.latestAmbientCct.value,
            onQueued = { scope.launch { run.hud = run.hud.copy(flashTick = run.hud.flashTick + 1) } },
            onSaved = { shot ->
                run.shots += shot
                run.analysis.submit(shot)
                run.shotBytes += shot.bytes
                run.hud = run.hud.copy(photoCount = run.shots.size)
                store.persist(snapshot(run))
            },
            onError = { error -> scope.launch { if (active === run) message = error } },
        )
    }

    fun startVideo(): Boolean {
        val run = active ?: return false
        if (!visible || run.hud.mode != ActiveMode.Camera) return false
        run.hud = run.hud.copy(mode = ActiveMode.Video(), videoElapsedMs = 0)
        val attempt = ++run.videoAttempt
        camera.startVideo(
            run.files,
            run.videos.size,
            run.settings,
            run.hud.deviceOrientationDeg,
            onStarted = {
                scope.launch {
                    val clip = run.hud.mode as? ActiveMode.Video ?: return@launch
                    if (run.videoAttempt == attempt) run.hud = run.hud.copy(mode = clip.copy(startedMs = SystemClock.elapsedRealtime()))
                }
            },
            onError = { error ->
                serial {
                    if (active === run && run.videoAttempt == attempt) {
                        message = error
                        if (run.hud.mode is ActiveMode.Video) stopMode(run, false)
                    }
                }
            },
        )
        return true
    }

    fun lockVideo() {
        val run = active ?: return
        val clip = run.hud.mode as? ActiveMode.Video ?: return
        run.hud = run.hud.copy(mode = clip.copy(locked = true))
    }

    fun stopVideo(cancel: Boolean) {
        val run = active ?: return
        if (run.hud.mode is ActiveMode.Video) serial { if (active === run && run.hud.mode is ActiveMode.Video) stopMode(run, cancel) }
    }

    fun toggleDepth() {
        val run = active ?: return
        if (!visible || !run.settings.arCoreEnabled || !arCoreAvailable || run.hud.isRecordingVideo || run.hud.mode == ActiveMode.ReleasingCamera || (run.hud.mode as? ActiveMode.Depth)?.stopping == true) return
        serial {
            if (active !== run || run.hud.isRecordingVideo || !visible) return@serial
            if (run.hud.mode is ActiveMode.Depth) return@serial stopMode(run, false)
            run.hud = run.hud.copy(mode = ActiveMode.ReleasingCamera)
            camera.waitForPendingWrites()
            camera.closeCamera()
            if (!visible) {
                run.hud = run.hud.copy(mode = ActiveMode.Camera)
                return@serial
            }
            val generation = SystemClock.elapsedRealtimeNanos()
            try {
                withContext(Dispatchers.IO) {
                    depth.prepare(run.depth) { error ->
                        serial {
                            if (active === run && (run.hud.mode as? ActiveMode.Depth)?.generation == generation) {
                                message = error
                                stopMode(run, false)
                            }
                        }
                    }
                }
                run.split("arcore", "arcore")
                run.hud = run.hud.copy(mode = ActiveMode.Depth(generation))
            } catch (e: Exception) {
                message = e.message ?: "ARCore is not available"
                run.hud = run.hud.copy(mode = ActiveMode.Camera)
                attach()
            }
        }
    }

    fun startDepth(view: GLSurfaceView) {
        if ((active?.hud?.mode as? ActiveMode.Depth)?.stopping == false) depth.attach(view)
    }

    private suspend fun stopMode(run: Capture, cancel: Boolean) {
        when (val mode = run.hud.mode) {
            is ActiveMode.Video -> {
                run.hud = run.hud.copy(mode = ActiveMode.StoppingVideo)
                camera.stopVideo(cancel)?.let {
                    run.videos += it
                    run.otherBytes += it.bytes
                }
            }

            is ActiveMode.Depth -> {
                run.hud = run.hud.copy(mode = mode.copy(stopping = true))
                depth.stopAndExportPlanes()
                run.split(lensId())
            }

            else -> return
        }
        run.hud = run.hud.copy(mode = ActiveMode.Camera, videoCount = run.videos.size)
        if (active === run) {
            store.persist(snapshot(run))
            attach()
        }
    }

    fun selectLens(index: Int) {
        val run = active ?: return
        serial {
            if (active !== run || !visible || run.hud.mode != ActiveMode.Camera) return@serial
            val id = camera.switchLens(index) ?: return@serial
            run.hud = run.hud.copy(activeLensIndex = index, focusPointX = -1f, focusPointY = -1f)
            run.split(id)
            store.persist(snapshot(run))
        }
    }

    fun focus(x: Float, y: Float, lock: Boolean) {
        val run = active ?: return
        if (run.hud.mode != ActiveMode.Camera && run.hud.mode !is ActiveMode.Video) return
        camera.focusAt(x, y, lock)
        run.hud = run.hud.copy(focusPointX = x, focusPointY = y)
    }

    fun unlock() {
        val run = active ?: return
        camera.unlockAeAf()
        run.hud = run.hud.copy(focusPointX = -1f, focusPointY = -1f)
    }

    fun finish() = serial { active?.let { end(it, End.Finish) } }

    fun discard() = serial { active?.let { end(it, End.Discard) } }

    private enum class End { Finish, Discard, Preserve }

    private suspend fun end(run: Capture, action: End) {
        state = if (action == End.Finish) SessionState.Finishing(FinishProgress(FinishStage.STOPPING_VIDEO, detail = "Stopping")) else SessionState.Discarding
        try {
            stopMode(run, action == End.Discard)
            camera.waitForPendingWrites { done, total ->
                if (action == End.Finish && total > 0) state = SessionState.Finishing(FinishProgress(FinishStage.COMPRESSING_RAW, done.toFloat() / total, detail = "Compressing RAW ($done / $total)"))
            }
            val end = run.split(lensId())
            camera.closeCamera()
            camera.stopTracking()
            val stats = withContext(Dispatchers.IO) { sensors.stopSession() }
            run.analysis.finish()
            val final = snapshot(run)
            if (action != End.Finish) {
                store.closeSession(final, action == End.Discard)
                state = SessionState.Inactive
                return
            }
            val (summary, profile) = store.finishSession(final, end, stats.imuSamples, stats.envSamples, stats.dropped) { update ->
                scope.launch { if (state is SessionState.Finishing) state = SessionState.Finishing(update) }
            }
            state = SessionState.Finished(summary, profile)
            if (run.settings.autoSaveOnFinish) save(summary)
        } catch (e: Exception) {
            camera.closeCamera()
            camera.stopTracking()
            run.analysis.finish()
            withContext(Dispatchers.IO) { sensors.stopSession() }
            runCatching { store.closeSession(snapshot(run), false) }
            state = SessionState.Failed(e.message ?: "Could not finish")
        }
    }

    fun back() {
        when (state) {
            is SessionState.Finished, is SessionState.Failed -> done()
            SessionState.Starting -> discard()
            is SessionState.Active -> if (hud.photoCount + hud.videoCount + hud.depthCount == 0 && !hud.isRecordingVideo && camera.pendingWriteCount.value == 0) discard()
            else -> Unit
        }
    }

    fun done() {
        if (state !is SessionState.Finished && state !is SessionState.Failed) return
        exporter.resetProgress()
        state = SessionState.Inactive
    }

    fun save(summary: SessionSummary) {
        store.export(summary, prefs.state.value, exporter)
    }

    fun recover(summary: SessionSummary) {
        if (recovery != null || !summary.incomplete) return
        recovery = FinishProgress(FinishStage.WRITING_INDEX, detail = "Recovering scan")
        scope.launch {
            try {
                store.recover(summary, prefs.state.value) { update ->
                    scope.launch { if (recovery != null) recovery = update }
                }
            } catch (e: Exception) {
                message = e.message ?: "Could not recover"
            } finally {
                recovery = null
            }
        }
    }

    override fun onCleared() {
        visible = false
        surface = null
        serial {
            active?.let { end(it, End.Preserve) }
            camera.shutdown()
            depth.shutdown()
            scope.cancel()
        }
    }
}
