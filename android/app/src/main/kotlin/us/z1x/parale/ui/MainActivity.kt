package us.z1x.parale.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.EaseOutCubic
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import us.z1x.parale.archive.Exporter
import us.z1x.parale.archive.SessionStore
import us.z1x.parale.capture.CameraEngine
import us.z1x.parale.capture.DepthEngine
import us.z1x.parale.capture.SensorHub
import us.z1x.parale.core.CaptureHudState
import us.z1x.parale.core.DepthRecord
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.SegmentRecord
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsStore
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoRecord
import us.z1x.parale.ui.theme.LocalBackdropLayer
import us.z1x.parale.ui.theme.ParaleBackdrop
import us.z1x.parale.ui.theme.ParaleTheme
import us.z1x.parale.ui.theme.ToastBanner
import us.z1x.parale.update.Updater
import java.io.File
import kotlin.coroutines.resume

private enum class Screen { Home, Settings, Capture }

private class Live(
    val id: String,
    val dir: File,
    val createdMs: Long,
    val startNs: Long,
    var cameraId: String,
) {
    val shots = mutableListOf<ShotRecord>()
    val videos = mutableListOf<VideoRecord>()
    val depths = mutableListOf<DepthRecord>()
    val depthRun = mutableListOf<DepthRecord>()
    val segments = mutableListOf<SegmentRecord>()
    var planes: File? = null
    var mode = "camera"
    var segmentStart = startNs
    var shotIndex = 0
    var videoIndex = 0
    var videoWanted = false
    var arCoreUsed = false

    @Volatile var bytes = 0L

    @Volatile var shotBytes = 0L

    @Volatile var depthSaved = 0

    @Volatile var videoStartMs = 0L
}

class MainActivity : ComponentActivity() {
    private lateinit var prefs: SettingsStore
    private lateinit var sensors: SensorHub
    private lateinit var camera: CameraEngine
    private lateinit var depth: DepthEngine
    private lateinit var store: SessionStore
    private lateinit var exporter: Exporter
    private val hud = MutableStateFlow(CaptureHudState())
    private val toast = MutableStateFlow<String?>(null)
    private val finishing = MutableStateFlow(false)
    private var screen by mutableStateOf(Screen.Home)
    private var arCoreAvailable by mutableStateOf(false)
    private var live: Live? = null
    private var poll: Job? = null
    private var starting: Job? = null
    private var depthStopping = false
    private var surface: Triple<SurfaceTexture, Int, Int>? = null
    private val settings get() = prefs.state.value
    private val permission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) openCapture() else toast.value = "Camera access is off"
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = SettingsStore(this)
        sensors = SensorHub(this)
        camera = CameraEngine(this)
        depth = DepthEngine(this)
        store = SessionStore(this)
        exporter = Exporter(this)
        camera.probeCamerasAsync()
        depth.checkAvailability { ok ->
            runOnUiThread {
                arCoreAvailable = ok
                hud.update { it.copy(arCoreAvailable = ok) }
            }
        }
        setContent { App() }
    }

    override fun onStart() {
        super.onStart()
        Updater.visible.value = true
        Updater.check(this)
        val s = surface
        if (screen == Screen.Capture && s != null && !hud.value.arCoreActive) camera.attachPreviewTexture(s.first, s.second, s.third, settings)
    }

    override fun onStop() {
        live?.let { l ->
            if (l.videoWanted) stopVideo(false)
            if (hud.value.arCoreActive) ui { endDepth(l) }
        }
        if (!finishing.value) camera.closeCamera()
        Updater.visible.value = false
        Updater.closed(this)
        super.onStop()
    }

    override fun onDestroy() {
        poll?.cancel()
        sensors.stopSession()
        camera.closeCamera()
        super.onDestroy()
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (!volume(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) shoot()
        return true
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean = volume(keyCode) || super.onKeyUp(keyCode, event)

    private fun volume(code: Int) =
        (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) &&
            screen == Screen.Capture &&
            settings.volumeShutter &&
            !finishing.value

    private fun granted() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun lensId() = camera.lenses.value.getOrNull(camera.activeLensIndex.value)?.cameraId.orEmpty()

    private fun ui(block: suspend () -> Unit) {
        lifecycleScope.launch { block() }
    }

    private fun requestCapture() {
        if (granted()) openCapture() else permission.launch(Manifest.permission.CAMERA)
    }

    private fun openCapture() {
        screen = Screen.Capture
        if (live != null || starting?.isActive == true) return
        hud.value = CaptureHudState(arCoreAvailable = arCoreAvailable)
        starting =
            lifecycleScope.launch {
                val l =
                    withContext(Dispatchers.IO) {
                        val (id, dir) = store.createWorkDir()
                        if (!sensors.startSession(File(dir, "imu.bin").path, File(dir, "env.bin").path, settings)) toast.value = "Motion sensors are off"
                        Live(id, dir, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos(), lensId())
                    }
                if (screen != Screen.Capture) {
                    withContext(Dispatchers.IO) { sensors.stopSession() }
                    return@launch store.discardWorkDir(l.dir)
                }
                live = l
                snapshot(l)
                hud.update { it.copy(sessionActive = true) }
                poll =
                    launch(Dispatchers.Default) {
                        val motion = FloatArray(9)
                        while (isActive) {
                            tick(l, motion)
                            delay(66)
                        }
                    }
            }
    }

    private fun tick(
        l: Live,
        motion: FloatArray,
    ) {
        val speed = if (sensors.pollMotion(motion)) motion[6] else 0f
        val pending = camera.pendingWriteCount.value
        val photos = hud.value.photoCount
        val fallback =
            when (settings.photoFormat) {
                us.z1x.parale.core.PhotoFormat.HEIC_10 -> 3_000_000L
                us.z1x.parale.core.PhotoFormat.RAW_DNG -> if (settings.losslessRaw) 9_500_000L else 25_000_000L
                us.z1x.parale.core.PhotoFormat.RAW_AND_HEIC -> if (settings.losslessRaw) 12_500_000L else 28_000_000L
            }
        val average = if (photos > 0) l.shotBytes / photos else fallback
        val ar = hud.value.arCoreActive
        val recording = camera.isRecordingVideo.value
        val predicted = l.bytes + camera.liveVideoBytesEstimate.value + sensors.currentBytes() + (if (ar) depth.depthBytes.value else 0L) + pending * average
        hud.update {
            it.copy(
                elapsedMs = (SystemClock.elapsedRealtimeNanos() - l.startNs) / 1_000_000,
                predictedBytes = predicted,
                gyroStability = (1f - speed / 0.7f).coerceIn(0f, 1f),
                blurWarning = speed > 0.35f,
                lenses = camera.lenses.value,
                activeLensIndex = camera.activeLensIndex.value,
                aeAfLocked = camera.aeAfLocked.value,
                isRecordingVideo = recording,
                videoElapsedMs = if (recording) SystemClock.elapsedRealtime() - l.videoStartMs else 0L,
                depthTrackingOk = depth.isTrackingOk.value,
                depthCount = l.depthSaved + if (ar) depth.depthCount.value else 0,
                pendingWrites = pending,
            )
        }
    }

    private fun snapshot(l: Live) = store.persistProgressSnapshot(l.dir, l.id, l.createdMs, l.startNs, camera.specs.value, l.shots, l.videos, l.depths + l.depthRun, l.segments, l.arCoreUsed)

    private fun split(
        l: Live,
        mode: String,
        cameraId: String,
    ) {
        val now = SystemClock.elapsedRealtimeNanos()
        l.segments += SegmentRecord(l.segments.size, l.mode, l.segmentStart, now, l.cameraId)
        l.mode = mode
        l.cameraId = cameraId
        l.segmentStart = now
    }

    private fun shoot() {
        val l = live ?: return
        if (l.videoWanted || hud.value.arCoreActive || finishing.value) return
        val motion = FloatArray(9).also { sensors.pollMotion(it) }
        camera.captureStill(
            l.dir,
            l.shotIndex++,
            settings,
            motion.copyOf(3),
            motion[6],
            sensors.latestAmbientCct.value,
            onQueued = { ui { hud.update { it.copy(flashTick = it.flashTick + 1) } } },
            onSaved = { r ->
                ui {
                    if (live !== l) return@ui
                    l.shots += r
                    l.shotBytes += r.bytes
                    l.bytes += r.bytes
                    hud.update { it.copy(photoCount = l.shots.size) }
                    snapshot(l)
                }
            },
            onError = { e -> ui { toast.value = e } },
        )
    }

    private fun startVideo() {
        val l = live ?: return
        if (l.videoWanted || hud.value.arCoreActive || finishing.value) return
        l.videoWanted = true
        camera.startVideo(
            l.dir,
            l.videoIndex++,
            settings,
            onStarted = {
                ui {
                    if (!l.videoWanted || live !== l) {
                        camera.stopVideo(true) {}
                    } else {
                        l.videoStartMs = SystemClock.elapsedRealtime()
                    }
                }
            },
            onError = { e ->
                ui {
                    l.videoWanted = false
                    toast.value = e
                }
            },
        )
    }

    private fun stopVideo(cancel: Boolean) {
        val l = live ?: return
        l.videoWanted = false
        hud.update { it.copy(isVideoLocked = false) }
        camera.stopVideo(cancel) { r -> ui { if (r != null && live === l) addVideo(l, r) } }
    }

    private fun addVideo(
        l: Live,
        r: VideoRecord,
    ) {
        l.videos += r
        l.bytes += r.bytes
        hud.update { it.copy(videoCount = l.videos.size) }
        snapshot(l)
    }

    private fun toggleDepth() {
        val l = live ?: return
        if (l.videoWanted || finishing.value) return
        if (hud.value.arCoreActive) return ui { endDepth(l) }
        if (!arCoreAvailable) return
        camera.pauseForArCore {
            ui {
                if (live !== l) return@ui
                split(l, "arcore", "arcore")
                l.arCoreUsed = true
                hud.update { it.copy(arCoreActive = true) }
            }
        }
    }

    private fun startDepth(view: GLSurfaceView) {
        val l = live ?: return
        depth.start(
            l.dir,
            view,
            onDepthSaved = { r ->
                ui {
                    if (live !== l) return@ui
                    l.depthRun += r
                    snapshot(l)
                }
            },
            onError = { e ->
                ui {
                    toast.value = e
                    endDepth(l)
                }
            },
        )
    }

    private suspend fun endDepth(l: Live) {
        if (!hud.value.arCoreActive || depthStopping) return
        depthStopping = true
        val (records, planes) = withContext(Dispatchers.IO) { depth.stopAndExportPlanes(l.dir) }
        depthStopping = false
        l.depthRun.clear()
        l.depths += records
        l.depthSaved = l.depths.size
        l.bytes += records.sumOf { it.bytes }
        if (planes != null) l.planes = planes
        split(l, "camera", lensId())
        hud.update { it.copy(arCoreActive = false, depthCount = l.depthSaved) }
        snapshot(l)
    }

    private fun selectLens(index: Int) {
        if (index == camera.activeLensIndex.value) return
        camera.switchLens(index, settings)
        live?.let { split(it, "camera", camera.lenses.value.getOrNull(index)?.cameraId.orEmpty()) }
    }

    private fun finishSession() {
        val l = live ?: return
        if (finishing.value) return
        finishing.value = true
        lifecycleScope.launch {
            if (l.videoWanted || camera.isRecordingVideo.value) {
                l.videoWanted = false
                hud.update { it.copy(isVideoLocked = false) }
                suspendCancellableCoroutine<VideoRecord?> { c -> camera.stopVideo(false) { c.resume(it) } }?.let { addVideo(l, it) }
            }
            endDepth(l)
            poll?.cancel()
            val stats = withContext(Dispatchers.IO) { sensors.stopSession() }
            split(l, l.mode, l.cameraId)
            val end = l.segmentStart
            val s = settings
            runCatching {
                store.finishSession(
                    l.dir,
                    l.id,
                    l.createdMs,
                    l.startNs,
                    end,
                    camera.specs.value,
                    l.shots,
                    l.videos,
                    l.depths,
                    l.segments,
                    stats.imuSamples,
                    stats.envSamples,
                    stats.dropped,
                    File(l.dir, "imu.bin"),
                    File(l.dir, "env.bin"),
                    l.planes,
                    s,
                ) { camera.waitForPendingWrites(it) }
            }.onSuccess { summary ->
                live = null
                camera.closeCamera()
                if (s.autoSaveOnFinish) save(summary)
            }.onFailure { e ->
                live = null
                camera.closeCamera()
                toast.value = e.message ?: "Could not finish"
                if (store.finishProgress.value.stage != FinishStage.ERROR) done()
            }
        }
    }

    private fun discard() {
        val l = live ?: return goHome()
        live = null
        poll?.cancel()
        l.videoWanted = false
        val ar = hud.value.arCoreActive
        camera.stopVideo(true) {}
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                if (ar) depth.stopAndExportPlanes(l.dir)
                sensors.stopSession()
            }
            camera.closeCamera()
            store.discardWorkDir(l.dir)
        }
        goHome()
    }

    private fun done() {
        store.resetFinishProgress()
        exporter.resetProgress()
        finishing.value = false
        goHome()
    }

    private fun goHome() {
        hud.value = CaptureHudState(arCoreAvailable = arCoreAvailable)
        screen = Screen.Home
        store.refreshSessions()
    }

    private fun save(s: SessionSummary) = exporter.exportToFiles(s, settings.exportTreeUri, settings.keepLocalAfterExport) { store.markExported(s.id, it) }

    private fun recover(s: SessionSummary) {
        lifecycleScope.launch {
            runCatching { store.recoverIncompleteSession(s, settings) }.onFailure { toast.value = it.message ?: "Could not recover" }
            store.resetFinishProgress()
        }
    }

    @Composable
    private fun App() {
        val state by prefs.state.collectAsState()
        val sessions by store.sessions.collectAsState()
        val stored by store.finishProgress.collectAsState()
        val export by exporter.progress.collectAsState()
        val update by Updater.state.collectAsState()
        val capture by hud.collectAsState()
        val previewSize by camera.previewSize.collectAsState()
        val busy by finishing.collectAsState()
        val message by toast.collectAsState()
        val finish = if (busy && stored.stage == FinishStage.IDLE) FinishProgress(FinishStage.STOPPING_VIDEO, detail = "Stopping") else stored
        val view = LocalView.current
        SideEffect { view.keepScreenOn = screen == Screen.Capture }
        LaunchedEffect(message) {
            if (message != null) {
                delay(2500)
                toast.value = null
            }
        }
        LaunchedEffect(screen, export.done, export.error) {
            if (screen == Screen.Home && (export.done || export.error != null)) {
                delay(2500)
                exporter.resetProgress()
            }
        }
        BackHandler(screen == Screen.Capture) {
            when {
                finish.stage == FinishStage.DONE || finish.stage == FinishStage.ERROR -> done()
                !busy && capture.photoCount + capture.videoCount + capture.depthCount == 0 -> discard()
            }
        }
        ParaleTheme(state.dynamicTheme) {
            val layer = rememberGraphicsLayer()
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                ParaleBackdrop(
                    state.ambientGlow,
                    Modifier.drawWithContent {
                        layer.record { this@drawWithContent.drawContent() }
                        drawLayer(layer)
                    },
                )
                CompositionLocalProvider(LocalBackdropLayer provides layer) {
                    AnimatedContent(
                        screen,
                        transitionSpec = {
                            if (initialState == Screen.Capture || targetState == Screen.Capture) {
                                fadeIn(tween(240)) togetherWith fadeOut(tween(240))
                            } else {
                                val dir = if (targetState == Screen.Settings) 1 else -1
                                val slide = tween<IntOffset>(260, easing = EaseOutCubic)
                                (slideInHorizontally(slide) { it * dir / 5 } + fadeIn(tween(260))) togetherWith
                                    (slideOutHorizontally(slide) { -it * dir / 5 } + fadeOut(tween(200)))
                            }
                        },
                        label = "screen",
                    ) { target ->
                        when (target) {
                            Screen.Home ->
                                HomeScreen(
                                    sessions,
                                    export,
                                    onOpenSettings = { screen = Screen.Settings },
                                    onPreWarmCapture = { if (granted()) camera.preWarmOpen(camera.activeLensIndex.value, settings) },
                                    onOpenCapture = ::requestCapture,
                                    onSave = ::save,
                                    onShare = { exporter.shareSession(this@MainActivity, it) },
                                    onDelete = store::deleteSession,
                                    onRecover = ::recover,
                                )
                            Screen.Settings ->
                                SettingsScreen(
                                    state,
                                    prefs::update,
                                    sensors.hasRearSpectral,
                                    arCoreAvailable,
                                    update,
                                    onCheckUpdates = { Updater.now(this@MainActivity) },
                                    onBack = { screen = Screen.Home },
                                )
                            Screen.Capture ->
                                CaptureScreen(
                                    capture,
                                    previewSize,
                                    state,
                                    finish,
                                    export,
                                    onSurfaceReady = { texture, w, h ->
                                        surface = Triple(texture, w, h)
                                        if (!hud.value.arCoreActive) camera.attachPreviewTexture(texture, w, h, settings)
                                    },
                                    onSurfaceDestroyed = {
                                        surface = null
                                        if (!hud.value.arCoreActive && !finishing.value) camera.closeCamera()
                                    },
                                    onGlSurfaceCreated = ::startDepth,
                                    onShutter = ::shoot,
                                    onVideoStart = ::startVideo,
                                    onVideoLock = { hud.update { it.copy(isVideoLocked = true) } },
                                    onVideoStop = { stopVideo(false) },
                                    onVideoCancel = { stopVideo(true) },
                                    onLensSelect = ::selectLens,
                                    onToggleDepth = ::toggleDepth,
                                    onFocus = { x, y, lock ->
                                        camera.focusAt(x, y, lock)
                                        hud.update { it.copy(focusPointX = x, focusPointY = y) }
                                    },
                                    onUnlockAeAf = {
                                        camera.unlockAeAf()
                                        hud.update { it.copy(focusPointX = -1f, focusPointY = -1f) }
                                    },
                                    onFinish = ::finishSession,
                                    onDiscard = ::discard,
                                    onSave = ::save,
                                    onShare = { exporter.shareSession(this@MainActivity, it) },
                                    onDone = ::done,
                                )
                        }
                    }
                }
                ToastBanner(message, Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = 8.dp))
            }
        }
    }
}
