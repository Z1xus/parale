package us.z1x.parale.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
import kotlinx.coroutines.delay
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.session.SessionController
import us.z1x.parale.ui.theme.LocalBackdropLayer
import us.z1x.parale.ui.theme.ParaleBackdrop
import us.z1x.parale.ui.theme.ParaleTheme
import us.z1x.parale.ui.theme.ToastBanner
import us.z1x.parale.update.Updater

private enum class Screen { Home, Settings, Capture }

class MainActivity : ComponentActivity() {
    private val controller by viewModels<SessionController>()
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) controller.open() else controller.message = "Camera access is off"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { App() }
    }

    override fun onStart() {
        super.onStart()
        controller.resume()
        Updater.opened(this, controller.prefs.state.value.autoUpdates)
    }

    override fun onStop() {
        controller.pause()
        Updater.closed(this)
        super.onStop()
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (!volume(keyCode)) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) controller.shoot()
        return true
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean = volume(keyCode) || super.onKeyUp(keyCode, event)

    private fun volume(code: Int) = (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP) &&
        controller.volumeShutter

    private fun granted() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestCapture() {
        if (granted()) controller.open() else permission.launch(Manifest.permission.CAMERA)
    }

    @Composable
    private fun App() = with(controller) {
        var page by androidx.compose.runtime.remember { mutableStateOf(Screen.Home) }
        val screen = if (capturing) Screen.Capture else page
        val state by prefs.state.collectAsState()
        val sessions by store.sessions.collectAsState()
        val export by exporter.progress.collectAsState()
        val update by Updater.state.collectAsState()
        val view = LocalView.current
        SideEffect { view.keepScreenOn = capturing }
        LaunchedEffect(message) {
            if (message != null) {
                delay(2500)
                message = null
            }
        }
        LaunchedEffect(screen, export) {
            if (screen == Screen.Home && (export is ExportProgress.Saved || export is ExportProgress.Failed)) {
                delay(2500)
                exporter.resetProgress()
            }
        }
        BackHandler(capturing, onBack = ::back)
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
                                    recovery,
                                    onOpenSettings = { page = Screen.Settings },
                                    onPreWarmCapture = { if (granted()) preWarm() },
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
                                    hasRearSpectral,
                                    arCoreAvailable,
                                    update,
                                    calibrationLabels,
                                    onImportCalibration = ::importCalibration,
                                    onClearCalibration = ::clearCalibration,
                                    onCheckUpdates = { Updater.now(this@MainActivity) },
                                    onBack = { page = Screen.Home },
                                )

                            Screen.Capture ->
                                CaptureScreen(
                                    hud,
                                    pendingWriteCount.collectAsState().value,
                                    previewSize.collectAsState().value,
                                    scan.collectAsState(),
                                    state,
                                    progress,
                                    export,
                                    onSurfaceReady = ::surfaceReady,
                                    onSurfaceDestroyed = ::surfaceDestroyed,
                                    onGlSurfaceCreated = ::startDepth,
                                    onShutter = ::shoot,
                                    onVideoStart = ::startVideo,
                                    onVideoLock = ::lockVideo,
                                    onVideoStop = { stopVideo(false) },
                                    onVideoCancel = { stopVideo(true) },
                                    onLensSelect = ::selectLens,
                                    onToggleDepth = ::toggleDepth,
                                    onToggleOrientation = ::toggleOrientation,
                                    onFocus = ::focus,
                                    onUnlockAeAf = ::unlock,
                                    onFinish = controller::finish,
                                    onDiscard = ::discard,
                                    onSave = ::save,
                                    onShare = { exporter.shareSession(this@MainActivity, it) },
                                    onSaveProfile = onSaveProfile,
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
