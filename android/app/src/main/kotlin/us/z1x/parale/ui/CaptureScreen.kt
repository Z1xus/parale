package us.z1x.parale.ui

import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.util.Size as AndroidSize
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import us.z1x.parale.R
import us.z1x.parale.core.ActiveMode
import us.z1x.parale.core.CaptureHudState
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.LensOption
import us.z1x.parale.core.Scan
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsState
import us.z1x.parale.ui.theme.ChipTone
import us.z1x.parale.ui.theme.GlassCard
import us.z1x.parale.ui.theme.GlassConfirmDialog
import us.z1x.parale.ui.theme.GlassPillButton
import us.z1x.parale.ui.theme.GlassRim
import us.z1x.parale.ui.theme.GlassSheet
import us.z1x.parale.ui.theme.LocalBackdropLayer
import us.z1x.parale.ui.theme.LocalParaleColors
import us.z1x.parale.ui.theme.ParaleMono
import us.z1x.parale.ui.theme.ParaleSans
import us.z1x.parale.ui.theme.PillStyle
import us.z1x.parale.ui.theme.Press
import us.z1x.parale.ui.theme.StatusChip
import us.z1x.parale.ui.theme.formatBytes
import us.z1x.parale.ui.theme.formatClock
import us.z1x.parale.ui.theme.lens
import us.z1x.parale.ui.theme.pressFx
import us.z1x.parale.ui.theme.rememberThumbnail

private val Scrim = Color.Black.copy(alpha = 0.32f)

@Composable
private fun Modifier.glass(
    shape: Shape,
    fill: Color = Color.Unspecified,
): Modifier {
    val c = LocalParaleColors.current
    return clip(shape).lens(shape).background(fill.takeOrElse { c.glass.copy(alpha = 0.16f).compositeOver(Scrim) }).border(1.dp, GlassRim, shape)
}

@Composable
private fun Mono(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = LocalParaleColors.current.text,
    size: TextUnit = 13.sp,
) = Text(text, modifier, color, fontSize = size, fontFamily = ParaleMono, fontWeight = FontWeight.Medium, maxLines = 1)

@Composable
private fun PulseDot(color: Color) {
    val pulse by rememberInfiniteTransition().animateFloat(1f, 0.3f, infiniteRepeatable(tween(900), RepeatMode.Reverse))
    Box(Modifier.size(7.dp).graphicsLayer { alpha = pulse }.background(color, CircleShape))
}

@Composable
private fun Bar(
    fraction: Float,
    modifier: Modifier = Modifier,
) {
    val c = LocalParaleColors.current
    val shown by animateFloatAsState(fraction.coerceIn(0f, 1f), tween(300))
    Box(
        modifier.fillMaxWidth().height(6.dp).drawBehind {
            val round = CornerRadius(size.height / 2)
            drawRoundRect(c.track, cornerRadius = round)
            drawRoundRect(c.accent, size = Size(size.width * shown, size.height), cornerRadius = round)
        },
    )
}

@Composable
private fun CamButton(
    iconRes: Int,
    description: String,
    onClick: () -> Unit,
    spin: State<Float>,
    modifier: Modifier = Modifier,
    tint: Color = LocalParaleColors.current.text,
    fill: Color = Color.Unspecified,
) {
    val haptic = LocalHapticFeedback.current
    Box(
        modifier.size(40.dp).pressFx(false).glass(CircleShape, fill).clickable {
            haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
            onClick()
        },
        Alignment.Center,
    ) {
        Icon(painterResource(iconRes), description, Modifier.size(20.dp).graphicsLayer { rotationZ = spin.value }, tint = tint)
    }
}

@Composable
private fun HudPill(
    spacing: Dp = 8.dp,
    content: @Composable RowScope.() -> Unit,
) = Row(
    Modifier.height(40.dp).glass(CircleShape).padding(horizontal = 14.dp),
    Arrangement.spacedBy(spacing),
    Alignment.CenterVertically,
    content,
)

@Composable
private fun Metric(
    iconRes: Int,
    value: Int,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(iconRes), null, Modifier.size(16.dp), tint = LocalParaleColors.current.muted)
        Mono("$value")
    }
}

@Composable
fun CaptureScreen(
    hud: CaptureHudState,
    pendingWriteCount: Int,
    previewSize: AndroidSize,
    scan: State<Scan?>,
    settings: SettingsState,
    finish: FinishProgress,
    export: ExportProgress,
    onSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
    onSurfaceDestroyed: (SurfaceTexture) -> Unit,
    onGlSurfaceCreated: (GLSurfaceView) -> Unit,
    onShutter: () -> Unit,
    onVideoStart: () -> Boolean,
    onVideoLock: () -> Unit,
    onVideoStop: () -> Unit,
    onVideoCancel: () -> Unit,
    onLensSelect: (Int) -> Unit,
    onToggleDepth: () -> Unit,
    onToggleOrientation: () -> Unit,
    onFocus: (Float, Float, Boolean) -> Unit,
    onUnlockAeAf: () -> Unit,
    onFinish: () -> Unit,
    onDiscard: () -> Unit,
    onSave: (SessionSummary) -> Unit,
    onShare: (SessionSummary) -> Unit,
    onSaveProfile: (() -> Unit)?,
    onDone: () -> Unit,
) {
    val c = LocalParaleColors.current
    val layer = rememberGraphicsLayer()
    val intro = remember { Animatable(0f) }
    LaunchedEffect(Unit) { intro.animateTo(1f, tween(400)) }
    val total = hud.photoCount + hud.videoCount + hud.depthCount
    var confirm by remember { mutableStateOf(false) }
    val discard: () -> Unit = {
        if (total == 0 && pendingWriteCount == 0 && !hud.isRecordingVideo && !hud.arCoreActive) {
            onDiscard()
        } else {
            confirm = true
        }
    }
    val locked = hud.aeAfLocked
    val predicted = rememberUpdatedState(hud.predictedBytes)
    var turn by remember { mutableFloatStateOf(-hud.deviceOrientationDeg.toFloat()) }
    LaunchedEffect(hud.deviceOrientationDeg) {
        turn += ((-hud.deviceOrientationDeg - turn) % 360f + 540f) % 360f - 180f
    }
    val spin = animateFloatAsState(turn, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessLow))
    val idle = !hud.isRecordingVideo
    val session = finish.outputSession
    val previewTime = remember { mutableLongStateOf(0L) }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Viewfinder(
            (hud.mode as? ActiveMode.Depth)?.generation,
            previewSize,
            previewTime,
            onSurfaceReady,
            onSurfaceDestroyed,
            onGlSurfaceCreated,
            Modifier.fillMaxSize().drawWithContent {
                layer.record { this@drawWithContent.drawContent() }
                drawLayer(layer)
            },
        )
        Box(
            Modifier.fillMaxSize().pointerInput(locked, previewSize) {
                fun focus(
                    at: Offset,
                    lock: Boolean,
                ) {
                    val fit = cover(size.width.toFloat(), size.height.toFloat(), previewSize)
                    onFocus(0.5f + (at.x / size.width - 0.5f) / fit.width, 0.5f + (at.y / size.height - 0.5f) / fit.height, lock)
                }
                detectTapGestures(
                    onTap = { if (locked) onUnlockAeAf() else focus(it, false) },
                    onLongPress = { focus(it, true) },
                )
            },
        )
        CompositionLocalProvider(LocalBackdropLayer provides if (hud.arCoreActive) null else layer) {
            Flash(hud.flashTick)
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = intro.value }) {
                if (hud.mode == ActiveMode.Camera) ScanPoints(scan, previewTime, previewSize)
                FocusReticle(hud.focusPointX, hud.focusPointY, locked, previewSize)
                Row(
                    Modifier.align(Alignment.TopStart).fillMaxWidth().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                    Arrangement.spacedBy(8.dp),
                    Alignment.Top,
                ) {
                    CamButton(R.drawable.ic_close, "Discard", discard, spin)
                    FlowRow(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HudPill {
                            PulseDot(c.accent)
                            Mono(formatClock(hud.elapsedMs))
                        }
                        AnimatedVisibility(total > 0, enter = fadeIn(tween(200)) + expandHorizontally(), exit = fadeOut(tween(150)) + shrinkHorizontally()) {
                            HudPill(12.dp) {
                                Metric(R.drawable.ic_camera, hud.photoCount)
                                if (hud.videoCount > 0) Metric(R.drawable.ic_video, hud.videoCount)
                                if (hud.depthCount > 0) Metric(R.drawable.ic_depth, hud.depthCount)
                            }
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.End) {
                        OrientationPill(hud.deviceOrientationDeg, hud.orientationLocked || hud.isRecordingVideo, spin, onToggleOrientation)
                        if (settings.arCoreEnabled && hud.arCoreAvailable) DepthButton(hud.arCoreActive, hud.depthTrackingOk, spin, onToggleDepth)
                    }
                }
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 20.dp),
                    Arrangement.spacedBy(14.dp),
                    Alignment.CenterHorizontally,
                ) {
                    Guidance(hud.guidance.takeIf { hud.mode == ActiveMode.Camera })
                    AnimatedVisibility(total > 0 && idle, enter = fadeIn(tween(200)) + expandVertically(), exit = fadeOut(tween(150)) + shrinkVertically()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FinishPill(onFinish)
                            SizePill(predicted)
                        }
                    }
                    AnimatedVisibility(
                        hud.lenses.size >= 2 && idle && !hud.arCoreActive,
                        enter = fadeIn(tween(200)) + expandVertically(),
                        exit = fadeOut(tween(150)) + shrinkVertically(),
                    ) {
                        Lenses(hud.lenses, hud.activeLensIndex, onLensSelect, spin)
                    }
                    AnimatedVisibility(!idle, enter = fadeIn(tween(200)) + expandVertically(), exit = fadeOut(tween(150)) + shrinkVertically()) {
                        HudPill {
                            PulseDot(c.accent)
                            Mono(formatClock(hud.videoElapsedMs))
                        }
                    }
                    Shutter(
                        hud.blurWarning,
                        hud.isRecordingVideo,
                        hud.isVideoLocked,
                        spin,
                        onShutter,
                        onVideoStart,
                        onVideoLock,
                        onVideoStop,
                        onVideoCancel,
                    )
                }
            }
            FinishOverlay(finish, onDone)
            if (finish.stage == FinishStage.DONE && session != null) {
                ExportSheet(session, export, onSave, onShare, onSaveProfile, onDone)
            }
        }
    }
    if (confirm) {
        GlassConfirmDialog(
            "Discard capture?",
            if (pendingWriteCount > 0 || !idle || hud.arCoreActive) "The current capture will be lost." else "${count(total, "item")} will be lost.",
            "Discard",
            "Keep",
            onConfirm = {
                confirm = false
                onDiscard()
            },
            onDismiss = { confirm = false },
        )
    }
}

@Composable
private fun Viewfinder(
    depthGeneration: Long?,
    previewSize: AndroidSize,
    previewTime: MutableLongState,
    onSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
    onSurfaceDestroyed: (SurfaceTexture) -> Unit,
    onGlSurfaceCreated: (GLSurfaceView) -> Unit,
    modifier: Modifier,
) {
    val ready by rememberUpdatedState(onSurfaceReady)
    val destroyed by rememberUpdatedState(onSurfaceDestroyed)
    val currentPreview by rememberUpdatedState(previewSize)
    Crossfade(depthGeneration, modifier, tween(300)) { generation ->
        if (generation != null) {
            AndroidView({ GLSurfaceView(it).also(onGlSurfaceCreated) }, Modifier.fillMaxSize())
        } else {
            AndroidView(
                factory = {
                    TextureView(it).apply {
                        surfaceTextureListener =
                            object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    crop(width, height, currentPreview)
                                    ready(surface, width, height)
                                }

                                override fun onSurfaceTextureSizeChanged(
                                    surface: SurfaceTexture,
                                    width: Int,
                                    height: Int,
                                ) {
                                    crop(width, height, currentPreview)
                                    ready(surface, width, height)
                                }

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    destroyed(surface)
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
                                    previewTime.longValue = surface.timestamp
                                }
                            }
                    }
                },
                update = { view ->
                    if (view.width > 0 && view.height > 0) view.crop(view.width, view.height, previewSize)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun Flash(tick: Long) {
    val first = remember { tick }
    val level = remember { Animatable(0f) }
    LaunchedEffect(tick) {
        if (tick != first) {
            level.snapTo(0.4f)
            level.animateTo(0f, tween(120))
        }
    }
    Box(Modifier.fillMaxSize().drawBehind { drawRect(Color.White, alpha = level.value) })
}

@Composable
private fun ScanPoints(
    scan: State<Scan?>,
    previewTime: LongState,
    previewSize: AndroidSize,
) {
    val frame =
        remember(scan, previewTime) {
            derivedStateOf {
                val s = scan.value ?: return@derivedStateOf null
                val shown = previewTime.longValue
                if (abs(shown - s.timestampNs) > 10_000_000_000L) return@derivedStateOf s
                var f = s
                while (f.timestampNs > shown) f = f.previous ?: return@derivedStateOf null
                f.takeIf { shown - it.timestampNs <= 2 * it.intervalNs + 50_000_000L }
            }
        }
    Box(
        Modifier.fillMaxSize().drawWithCache {
            val fit = cover(size.width, size.height, previewSize)
            val transform = Matrix()
            var xy = FloatArray(0)
            fun dots(color: Color, width: Dp) = Paint().apply {
                this.color = color.toArgb()
                strokeWidth = width.toPx()
                strokeCap = Paint.Cap.ROUND
                isAntiAlias = true
            }
            val fresh = dots(Color.White.copy(alpha = 0.2f), 1.5.dp)
            val halo = dots(Color.Black.copy(alpha = 0.22f), 4.5.dp)
            val settling = dots(Color.White.copy(alpha = 0.5f), 2.dp)
            val steady = dots(Color.White.copy(alpha = 0.85f), 2.5.dp)
            onDrawBehind {
                val s = frame.value ?: return@onDrawBehind
                val count = s.ages.size
                if (count == 0) return@onDrawBehind
                if (xy.size < 2 * count) xy = FloatArray(2 * count)
                val frame = s.width / (s.height * s.aspect)
                val preview = previewSize.width / (previewSize.height * s.aspect)
                transform.setTranslate(0.5f - s.width / 2f, 0.5f - s.height / 2f)
                transform.postScale(1f / s.width, 1f / s.height)
                transform.postScale(minOf(1f, frame) / minOf(1f, preview), minOf(1f, 1f / frame) / minOf(1f, 1f / preview))
                transform.postRotate(s.rotation.toFloat())
                transform.postScale(size.width * fit.width, size.height * fit.height)
                transform.postTranslate(size.width / 2, size.height / 2)
                transform.mapPoints(xy, 0, s.points, 0, count)
                val held = 2 * s.ages.count { it >= 4 }
                val tracked = 2 * s.ages.count { it >= 2 }
                val canvas = drawContext.canvas.nativeCanvas
                canvas.drawPoints(xy, tracked, 2 * count - tracked, fresh)
                canvas.drawPoints(xy, 0, tracked, halo)
                canvas.drawPoints(xy, held, tracked - held, settling)
                canvas.drawPoints(xy, 0, held, steady)
            }
        },
    )
}

@Composable
private fun FocusReticle(
    x: Float,
    y: Float,
    locked: Boolean,
    previewSize: AndroidSize,
) {
    val pop = remember { Animatable(0f) }
    val fade = remember { Animatable(0f) }
    LaunchedEffect(x, y, locked) {
        if (x < 0f || y < 0f) {
            fade.snapTo(0f)
            return@LaunchedEffect
        }
        fade.snapTo(1f)
        pop.snapTo(0f)
        pop.animateTo(1f, tween(220))
        if (!locked) {
            delay(1200)
            fade.animateTo(0f, tween(400))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fit = cover(maxWidth.value, maxHeight.value, previewSize)
        val focusX = maxWidth * (0.5f + (x - 0.5f) * fit.width)
        val focusY = maxHeight * (0.5f + (y - 0.5f) * fit.height)
        val lockX = focusX.coerceIn(16.dp, maxWidth - 16.dp) - focusX
        val lockY = if (focusY + 64.dp > maxHeight) (-53).dp else 53.dp
        Box(
            Modifier
                .offset(focusX - 36.dp, focusY - 36.dp)
                .size(72.dp)
                .graphicsLayer {
                    val s = 1.4f - 0.4f * pop.value
                    alpha = fade.value
                    scaleX = s
                    scaleY = s
                }.drawWithCache {
                    val arm = 16.dp.toPx()
                    val radius = 8.dp.toPx()
                    val corner =
                        Path().apply {
                            moveTo(0f, arm)
                            lineTo(0f, radius)
                            quadraticTo(0f, 0f, radius, 0f)
                            lineTo(arm, 0f)
                        }
                    val halo = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
                    val line = Stroke(2.dp.toPx(), cap = StrokeCap.Round)
                    onDrawBehind {
                        repeat(4) { i ->
                            rotate(i * 90f) {
                                drawPath(corner, Color.Black.copy(alpha = 0.4f), style = halo)
                                drawPath(corner, Color.White, style = line)
                            }
                        }
                    }
                },
        ) {
            AnimatedVisibility(locked, Modifier.align(Alignment.Center).offset(lockX, lockY), enter = fadeIn(), exit = fadeOut()) {
                Icon(
                    painterResource(R.drawable.ic_lock),
                    null,
                    Modifier.background(Color.Black.copy(alpha = 0.4f), CircleShape).padding(4.dp).size(14.dp),
                    tint = Color.White,
                )
            }
        }
    }
}

@Composable
private fun Lenses(
    lenses: List<LensOption>,
    active: Int,
    onSelect: (Int) -> Unit,
    spin: State<Float>,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    Row(Modifier.glass(CircleShape).padding(4.dp), Arrangement.spacedBy(4.dp)) {
        lenses.forEachIndexed { i, lens ->
            val on = i == active
            val fill by animateColorAsState(if (on) Color.White.copy(alpha = 0.18f) else Color.Transparent, tween(200))
            val ink by animateColorAsState(if (on) c.accent else c.text, tween(200))
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(fill)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(i)
                    },
                Alignment.Center,
            ) {
                Mono(lens.label, Modifier.graphicsLayer { rotationZ = spin.value }, ink)
            }
        }
    }
}

@Composable
private fun Guidance(text: String?) {
    var last by remember { mutableStateOf("") }
    if (text != null) last = text
    AnimatedVisibility(text != null, enter = fadeIn(tween(200)) + expandVertically(), exit = fadeOut(tween(150)) + shrinkVertically()) {
        Box(Modifier.height(32.dp).glass(CircleShape).padding(horizontal = 14.dp), Alignment.Center) {
            Text(
                last,
                color = LocalParaleColors.current.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun FinishPill(onFinish: () -> Unit) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    Row(
        Modifier
            .height(44.dp)
            .pressFx(true)
            .glass(CircleShape, c.accent.copy(alpha = 0.9f))
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                onFinish()
            }.padding(start = 16.dp, end = 20.dp),
        Arrangement.spacedBy(8.dp),
        Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp), tint = c.onAccent)
        Text("Finish", color = c.onAccent, maxLines = 1, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun SizePill(bytes: State<Long>) {
    val shown by animateFloatAsState(bytes.value.toFloat(), tween(500))
    Box(Modifier.height(36.dp).glass(CircleShape).padding(horizontal = 12.dp), Alignment.Center) {
        Mono(formatBytes(shown.toLong()), color = LocalParaleColors.current.muted)
    }
}

@Composable
private fun OrientationPill(
    deg: Int,
    locked: Boolean,
    spin: State<Float>,
    onToggle: () -> Unit,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    val ink by animateColorAsState(if (locked) c.accent else c.text, tween(200))
    Row(
        Modifier
            .height(40.dp)
            .pressFx(false)
            .glass(CircleShape, if (locked) c.accent.copy(alpha = 0.22f).compositeOver(Scrim) else Color.Unspecified)
            .clickable {
                haptic.performHapticFeedback(HapticFeedbackType.ToggleOn)
                onToggle()
            }.animateContentSize()
            .padding(horizontal = 10.dp),
        Arrangement.spacedBy(4.dp),
        Alignment.CenterVertically,
    ) {
        Crossfade(deg % 180 == 0, Modifier.graphicsLayer { rotationZ = spin.value }, tween(200)) { upright ->
            Icon(
                painterResource(if (upright) R.drawable.ic_orient_portrait else R.drawable.ic_orient_landscape),
                if (locked) "Unlock orientation" else "Lock orientation",
                Modifier.size(20.dp),
                tint = ink,
            )
        }
        AnimatedVisibility(locked, enter = fadeIn(tween(150)) + expandHorizontally(), exit = fadeOut(tween(150)) + shrinkHorizontally()) {
            Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(14.dp), tint = ink)
        }
    }
}

@Composable
private fun DepthButton(
    active: Boolean,
    tracking: Boolean,
    spin: State<Float>,
    onToggle: () -> Unit,
) {
    val c = LocalParaleColors.current
    val breathe =
        if (active && !tracking) {
            rememberInfiniteTransition().animateFloat(1f, 0.45f, infiniteRepeatable(tween(900), RepeatMode.Reverse))
        } else {
            null
        }
    CamButton(
        R.drawable.ic_depth,
        "Depth",
        onToggle,
        spin,
        Modifier.graphicsLayer { alpha = breathe?.value ?: 1f },
        if (active) c.accent else c.text,
        if (active) c.accent.copy(alpha = 0.22f).compositeOver(Scrim) else Color.Unspecified,
    )
}

@Composable
private fun TargetPill(
    iconRes: Int,
    description: String,
    spin: State<Float>,
    modifier: Modifier,
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier
            .size(44.dp)
            .glass(CircleShape)
            .then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier),
        Alignment.Center,
    ) {
        Icon(painterResource(iconRes), description, Modifier.size(20.dp).graphicsLayer { rotationZ = spin.value }, tint = LocalParaleColors.current.text)
    }
}

@Composable
private fun Shutter(
    warn: Boolean,
    recording: Boolean,
    locked: Boolean,
    spin: State<Float>,
    onShutter: () -> Unit,
    onVideoStart: () -> Boolean,
    onVideoLock: () -> Unit,
    onVideoStop: () -> Unit,
    onVideoCancel: () -> Unit,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    var down by remember { mutableStateOf(false) }
    var holding by remember { mutableStateOf(false) }
    var target by remember { mutableIntStateOf(0) }
    fun resetGesture() {
        down = false
        holding = false
        target = 0
    }
    LaunchedEffect(holding, recording) {
        if (holding && !recording) resetGesture()
    }
    val lockShown by animateFloatAsState(if (holding) 1f else 0f, Press)
    val cancelShown by animateFloatAsState(if (holding || locked) 1f else 0f, Press)
    val lockScale by animateFloatAsState(if (target == 1) 1.25f else 1f, Press)
    val cancelScale by animateFloatAsState(if (target == -1) 1.25f else 1f, Press)
    val scale by animateFloatAsState(if (down) 0.92f else 1f, Press)
    val corner by animateDpAsState(if (locked) 22.dp else 36.dp, tween(350))
    val fill by animateColorAsState(if (locked) c.accent else c.glass.copy(alpha = 0.16f).compositeOver(Scrim), tween(350))
    val core by animateColorAsState(if (recording) c.accent else Color.White, tween(250))
    val coreScale by animateFloatAsState(if (recording) 0.5f else 1f, Press)
    val stop by animateFloatAsState(if (locked) 1f else 0f, tween(250))
    val ring by animateColorAsState(if (warn) c.warn else Color.White.copy(alpha = 0.26f), tween(300))

    Box(Modifier.size(232.dp, 84.dp), Alignment.Center) {
        TargetPill(
            R.drawable.ic_close,
            "Cancel",
            spin,
            Modifier
                .offset { IntOffset(-(88.dp.toPx() * cancelShown).roundToInt(), 0) }
                .graphicsLayer {
                    alpha = cancelShown
                    scaleX = cancelScale
                    scaleY = cancelScale
                },
            if (locked) onVideoCancel else null,
        )
        TargetPill(
            R.drawable.ic_lock,
            "Lock",
            spin,
            Modifier
                .offset { IntOffset((88.dp.toPx() * lockShown).roundToInt(), 0) }
                .graphicsLayer {
                    alpha = lockShown
                    scaleX = lockScale
                    scaleY = lockScale
                },
        )
        Box(Modifier.size(84.dp).drawBehind { drawCircle(ring, size.minDimension / 2 - 1.dp.toPx(), style = Stroke(2.dp.toPx())) })
        Box(
            Modifier
                .size(72.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.glass(RoundedCornerShape(corner), fill)
                .pointerInput(locked) {
                    val reach = 56.dp.toPx()
                    awaitEachGesture {
                        val start = awaitFirstDown()
                        down = true
                        try {
                            if (locked) {
                                if (waitForUpOrCancellation() != null) {
                                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                    onVideoStop()
                                }
                                return@awaitEachGesture
                            }
                            var released = false
                            val up = withTimeoutOrNull(220) { waitForUpOrCancellation().also { released = true } }
                            if (released) {
                                if (up != null) {
                                    haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                                    onShutter()
                                }
                                return@awaitEachGesture
                            }
                            if (!onVideoStart()) return@awaitEachGesture
                            holding = true
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            while (holding) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == start.id } ?: break
                                if (!holding || change.isConsumed) break
                                val dx = change.position.x - start.position.x
                                val next = when {
                                    dx < -reach -> -1
                                    dx > reach -> 1
                                    else -> 0
                                }
                                if (next != 0 && next != target) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                                target = next
                                if (!change.pressed) {
                                    holding = false
                                    when (target) {
                                        1 -> onVideoLock()
                                        -1 -> onVideoCancel()
                                        else -> onVideoStop()
                                    }
                                }
                            }
                        } finally {
                            if (holding) onVideoStop()
                            resetGesture()
                        }
                    }
                },
            Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(56.dp)
                    .graphicsLayer {
                        alpha = 1f - stop
                        scaleX = coreScale
                        scaleY = coreScale
                    }.background(core, CircleShape),
            )
            Icon(
                painterResource(R.drawable.ic_stop),
                "Stop",
                Modifier.size(26.dp).graphicsLayer { alpha = stop },
                tint = c.onAccent,
            )
        }
    }
}

@Composable
private fun FinishOverlay(
    finish: FinishProgress,
    onDone: () -> Unit,
) {
    val c = LocalParaleColors.current
    val backdrop = LocalBackdropLayer.current
    val frost = rememberGraphicsLayer().apply { renderEffect = BlurEffect(60f, 60f, TileMode.Clamp) }
    val busy = finish.stage != FinishStage.IDLE && finish.stage != FinishStage.DONE
    var shown by remember { mutableStateOf(finish) }
    if (busy) shown = finish
    AnimatedVisibility(busy, enter = fadeIn(tween(300)), exit = fadeOut(tween(300))) {
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    if (backdrop != null) {
                        frost.record { drawLayer(backdrop) }
                        drawLayer(frost)
                    }
                    drawRect(Color.Black.copy(alpha = 0.35f))
                }.clickable(remember { MutableInteractionSource() }, null) {},
            Alignment.Center,
        ) {
            GlassCard(Modifier.padding(32.dp).widthIn(max = 320.dp).fillMaxWidth()) {
                Column(
                    Modifier.padding(24.dp).fillMaxWidth(),
                    Arrangement.spacedBy(14.dp),
                    Alignment.CenterHorizontally,
                ) {
                    if (shown.stage == FinishStage.ERROR) {
                        Icon(painterResource(R.drawable.ic_warn), null, Modifier.size(28.dp), tint = c.warn)
                        Mono(shown.detail, color = c.muted)
                        GlassPillButton("Done", onDone, style = PillStyle.Tonal)
                    } else {
                        Text(
                            shown.stage.label(),
                            color = c.text,
                            fontSize = 17.sp,
                            fontFamily = ParaleSans,
                            fontWeight = FontWeight.Medium,
                        )
                        Mono(shown.detail, color = c.muted)
                        Bar(shown.fraction)
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportSheet(
    session: SessionSummary,
    export: ExportProgress,
    onSave: (SessionSummary) -> Unit,
    onShare: (SessionSummary) -> Unit,
    onSaveProfile: (() -> Unit)?,
    onDone: () -> Unit,
) {
    GlassSheet(onDone) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), Arrangement.spacedBy(16.dp)) {
            if (session.thumbnailPaths.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(session.thumbnailPaths) { Thumb(it) }
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                stats(session).forEach { StatusChip(it) }
            }
            when {
                export is ExportProgress.Writing -> Bar(export.fraction)

                export is ExportProgress.Saved -> StatusChip(export.label, tone = ChipTone.Ok)

                else -> {
                    if (export is ExportProgress.Failed) StatusChip(export.message, tone = ChipTone.Deny)
                    GlassPillButton(
                        "Save to Files",
                        { onSave(session) },
                        Modifier.fillMaxWidth(),
                        iconRes = R.drawable.ic_download,
                    )
                }
            }
            if (onSaveProfile != null) {
                GlassPillButton("Save lens profile", onSaveProfile, Modifier.fillMaxWidth(), PillStyle.Tonal, R.drawable.ic_camera)
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                GlassPillButton("Share", { onShare(session) }, Modifier.weight(1f), PillStyle.Tonal, R.drawable.ic_share)
                GlassPillButton("Done", onDone, Modifier.weight(1f), PillStyle.Tonal)
            }
        }
    }
}

@Composable
private fun Thumb(path: String) {
    val bitmap = rememberThumbnail(path)
    Crossfade(bitmap, Modifier.size(72.dp).clip(RoundedCornerShape(16.dp)).background(LocalParaleColors.current.tile2)) {
        if (it != null) Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

private fun cover(
    width: Float,
    height: Float,
    buffer: AndroidSize,
): Size {
    val bw = if (buffer.height > 0 && buffer.width > 0) buffer.height.toFloat() else 3f
    val bh = if (buffer.height > 0 && buffer.width > 0) buffer.width.toFloat() else 4f
    return Size(maxOf(1f, height * bw / bh / width), maxOf(1f, width * bh / bw / height))
}

private fun TextureView.crop(
    width: Int,
    height: Int,
    buffer: AndroidSize,
) {
    val scale = cover(width.toFloat(), height.toFloat(), buffer)
    setTransform(Matrix().apply { setScale(scale.width, scale.height, width / 2f, height / 2f) })
}

private fun FinishStage.label() = when (this) {
    FinishStage.STOPPING_VIDEO -> "Stopping video"
    FinishStage.COMPRESSING_RAW -> "Compressing RAW"
    FinishStage.WRITING_INDEX -> "Writing index"
    FinishStage.PACKING_ARCHIVE -> "Packing archive"
    else -> ""
}

private fun count(
    n: Int,
    word: String,
) = if (n == 1) "1 $word" else "$n ${word}s"

private fun stats(s: SessionSummary) = listOfNotNull(
    s.photoCount.takeIf { it > 0 }?.let { count(it, "photo") },
    s.videoCount.takeIf { it > 0 }?.let { count(it, "video") },
    s.depthCount.takeIf { it > 0 }?.let { "$it depth" },
    formatBytes(s.sizeBytes),
)
