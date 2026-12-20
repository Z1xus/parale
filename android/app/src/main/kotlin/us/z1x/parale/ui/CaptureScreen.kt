package us.z1x.parale.ui

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.util.Size as AndroidSize
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.Row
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import us.z1x.parale.R
import us.z1x.parale.core.CaptureHudState
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.LensOption
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsState
import us.z1x.parale.ui.theme.ChipTone
import us.z1x.parale.ui.theme.GlassCard
import us.z1x.parale.ui.theme.GlassConfirmDialog
import us.z1x.parale.ui.theme.GlassIconButton
import us.z1x.parale.ui.theme.GlassPillButton
import us.z1x.parale.ui.theme.GlassSheet
import us.z1x.parale.ui.theme.LocalBackdropLayer
import us.z1x.parale.ui.theme.LocalParaleColors
import us.z1x.parale.ui.theme.ParaleMono
import us.z1x.parale.ui.theme.ParaleSans
import us.z1x.parale.ui.theme.Press
import us.z1x.parale.ui.theme.PillStyle
import us.z1x.parale.ui.theme.StatusChip
import us.z1x.parale.ui.theme.formatBytes
import us.z1x.parale.ui.theme.formatClock
import us.z1x.parale.ui.theme.lens
import us.z1x.parale.ui.theme.pressFx
import us.z1x.parale.ui.theme.rememberThumbnail
import kotlin.math.roundToInt

private val Rim =
    Brush.linearGradient(
        0f to Color.White.copy(alpha = 0.4f),
        0.3f to Color.White.copy(alpha = 0.08f),
        0.6f to Color.White.copy(alpha = 0.03f),
        1f to Color.White.copy(alpha = 0.24f),
    )

@Composable
private fun Modifier.glass(
    shape: Shape,
    fill: Color = LocalParaleColors.current.glass.copy(alpha = 0.14f),
): Modifier = clip(shape).lens(shape).background(fill).border(1.dp, Rim, shape)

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
fun CaptureScreen(
    hud: CaptureHudState,
    previewSize: AndroidSize,
    settings: SettingsState,
    finish: FinishProgress,
    export: ExportProgress,
    onSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onGlSurfaceCreated: (GLSurfaceView) -> Unit,
    onShutter: () -> Unit,
    onVideoStart: () -> Unit,
    onVideoLock: () -> Unit,
    onVideoStop: () -> Unit,
    onVideoCancel: () -> Unit,
    onLensSelect: (Int) -> Unit,
    onToggleDepth: () -> Unit,
    onFocus: (Float, Float, Boolean) -> Unit,
    onUnlockAeAf: () -> Unit,
    onFinish: () -> Unit,
    onDiscard: () -> Unit,
    onSave: (SessionSummary) -> Unit,
    onShare: (SessionSummary) -> Unit,
    onDone: () -> Unit,
) {
    val c = LocalParaleColors.current
    val layer = rememberGraphicsLayer()
    val intro = remember { Animatable(0f) }
    LaunchedEffect(Unit) { intro.animateTo(1f, tween(400)) }
    val total = hud.photoCount + hud.videoCount + hud.depthCount
    var confirm by remember { mutableStateOf(false) }
    val discard: () -> Unit = {
        if (total == 0) {
            onDiscard()
        } else {
            confirm = true
        }
    }
    val locked = hud.aeAfLocked
    val stability = rememberUpdatedState(hud.gyroStability)
    val predicted = rememberUpdatedState(hud.predictedBytes)
    val depthDot by animateColorAsState(if (hud.depthTrackingOk) c.ok else c.warn, tween(300))
    val session = finish.outputSession

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Viewfinder(
            hud.arCoreActive,
            previewSize,
            onSurfaceReady,
            onSurfaceDestroyed,
            onGlSurfaceCreated,
            Modifier.fillMaxSize().drawWithContent {
                layer.record { this@drawWithContent.drawContent() }
                drawLayer(layer)
            },
        )
        Box(
            Modifier.fillMaxSize().pointerInput(locked) {
                detectTapGestures(
                    onTap = { if (locked) onUnlockAeAf() else onFocus(it.x / size.width, it.y / size.height, false) },
                    onLongPress = { onFocus(it.x / size.width, it.y / size.height, true) },
                )
            },
        )
        CompositionLocalProvider(LocalBackdropLayer provides if (hud.arCoreActive) null else layer) {
            Flash(hud.flashTick)
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = intro.value }) {
                FocusReticle(hud.focusPointX, hud.focusPointY, locked)
                Row(
                    Modifier.align(Alignment.TopStart).safeDrawingPadding().padding(12.dp),
                    Arrangement.spacedBy(10.dp),
                    Alignment.CenterVertically,
                ) {
                    GlassIconButton(R.drawable.ic_close, "Discard", discard)
                    Row(
                        Modifier.height(36.dp).glass(CircleShape).padding(horizontal = 12.dp),
                        Arrangement.spacedBy(8.dp),
                        Alignment.CenterVertically,
                    ) {
                        PulseDot(c.accent)
                        Mono("${formatClock(hud.elapsedMs)} · $total", size = 12.sp)
                    }
                }
                if (settings.arCoreEnabled && hud.arCoreAvailable) {
                    Box(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(12.dp)) {
                        GlassIconButton(
                            R.drawable.ic_depth,
                            "Depth",
                            onToggleDepth,
                            tint = if (hud.arCoreActive) c.accent else c.muted,
                        )
                        if (hud.arCoreActive) Box(Modifier.align(Alignment.TopEnd).size(8.dp).background(depthDot, CircleShape))
                    }
                }
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().safeDrawingPadding().padding(horizontal = 20.dp, vertical = 20.dp),
                ) {
                    AnimatedVisibility(
                        !hud.isRecordingVideo,
                        Modifier.align(Alignment.BottomStart).padding(bottom = 14.dp),
                        enter = fadeIn(tween(200)),
                        exit = fadeOut(tween(200)),
                    ) {
                        FinishPill(total, predicted, onFinish, onDiscard)
                    }
                    Column(Modifier.align(Alignment.BottomCenter), horizontalAlignment = Alignment.CenterHorizontally) {
                        AnimatedVisibility(
                            hud.lenses.size >= 2 && !hud.isRecordingVideo && !hud.arCoreActive,
                            enter = fadeIn(tween(200)) + expandVertically(),
                            exit = fadeOut(tween(150)) + shrinkVertically(),
                        ) {
                            Lenses(hud.lenses, hud.activeLensIndex, onLensSelect, Modifier.padding(bottom = 16.dp))
                        }
                        Shutter(
                            stability,
                            hud.blurWarning,
                            hud.isRecordingVideo,
                            hud.isVideoLocked,
                            hud.videoElapsedMs,
                            onShutter,
                            onVideoStart,
                            onVideoLock,
                            onVideoStop,
                            onVideoCancel,
                        )
                    }
                }
            }
            FinishOverlay(finish, onDone)
            if (finish.stage == FinishStage.DONE && session != null) {
                ExportSheet(session, export, onSave, onShare, onDone)
            }
        }
    }
    if (confirm) {
        GlassConfirmDialog(
            "Discard capture?",
            "${count(total, "item")} will be lost.",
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
    arCore: Boolean,
    previewSize: AndroidSize,
    onSurfaceReady: (SurfaceTexture, Int, Int) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onGlSurfaceCreated: (GLSurfaceView) -> Unit,
    modifier: Modifier,
) {
    val ready by rememberUpdatedState(onSurfaceReady)
    val destroyed by rememberUpdatedState(onSurfaceDestroyed)
    val currentPreview by rememberUpdatedState(previewSize)
    Crossfade(arCore, modifier, tween(300)) { gl ->
        if (gl) {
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
                                    destroyed()
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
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
private fun FocusReticle(
    x: Float,
    y: Float,
    locked: Boolean,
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
        Box(
            Modifier
                .offset {
                    IntOffset(
                        (x * constraints.maxWidth).roundToInt() - 36.dp.roundToPx(),
                        (y * constraints.maxHeight).roundToInt() - 36.dp.roundToPx(),
                    )
                }.size(72.dp)
                .graphicsLayer {
                    val s = 1.4f - 0.4f * pop.value
                    alpha = fade.value
                    scaleX = s
                    scaleY = s
                }.glass(RoundedCornerShape(20.dp), Color.Transparent),
        ) {
            AnimatedVisibility(locked, Modifier.align(Alignment.BottomEnd), enter = fadeIn(), exit = fadeOut()) {
                Icon(painterResource(R.drawable.ic_lock), null, Modifier.padding(6.dp).size(14.dp), tint = Color.White)
            }
        }
    }
}

@Composable
private fun Lenses(
    lenses: List<LensOption>,
    active: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    Row(modifier.glass(CircleShape).padding(4.dp), Arrangement.spacedBy(2.dp)) {
        lenses.forEachIndexed { i, lens ->
            val on = i == active
            val fill by animateColorAsState(if (on) Color.White.copy(alpha = 0.18f) else Color.Transparent, tween(200))
            val ink by animateColorAsState(if (on) c.accent else c.muted, tween(200))
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(fill)
                    .clickable {
                        haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        onSelect(i)
                    },
                Alignment.Center,
            ) {
                Mono(lens.label, color = ink)
            }
        }
    }
}

@Composable
private fun FinishPill(
    total: Int,
    bytes: State<Long>,
    onFinish: () -> Unit,
    onDiscard: () -> Unit,
) {
    val c = LocalParaleColors.current
    val has = total > 0
    Row(
        Modifier
            .height(48.dp)
            .pressFx(false)
            .glass(CircleShape)
            .clickable(onClick = if (has) onFinish else onDiscard)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(has) {
            Icon(
                painterResource(if (it) R.drawable.ic_check else R.drawable.ic_close),
                if (it) "Finish" else "Discard",
                Modifier.size(20.dp),
                tint = c.text,
            )
        }
        AnimatedVisibility(has) { Predicted(bytes) }
    }
}

@Composable
private fun Predicted(bytes: State<Long>) {
    val shown by animateFloatAsState(bytes.value.toFloat(), tween(500))
    Mono(formatBytes(shown.toLong()), Modifier.padding(start = 8.dp))
}

@Composable
private fun TargetPill(
    iconRes: Int,
    modifier: Modifier,
    onClick: (() -> Unit)? = null,
) {
    Box(modifier.size(44.dp).glass(CircleShape).then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier), Alignment.Center) {
        Icon(painterResource(iconRes), null, Modifier.size(20.dp), tint = LocalParaleColors.current.text)
    }
}

@Composable
private fun Shutter(
    stability: State<Float>,
    warn: Boolean,
    recording: Boolean,
    locked: Boolean,
    elapsedMs: Long,
    onShutter: () -> Unit,
    onVideoStart: () -> Unit,
    onVideoLock: () -> Unit,
    onVideoStop: () -> Unit,
    onVideoCancel: () -> Unit,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    var down by remember { mutableStateOf(false) }
    var holding by remember { mutableStateOf(false) }
    var target by remember { mutableIntStateOf(0) }
    val lift by animateFloatAsState(if (holding) 1f else 0f, Press)
    val reveal by animateFloatAsState(if (holding || locked) 1f else 0f, Press)
    val lockScale by animateFloatAsState(if (target == 1) 1.3f else 1f, Press)
    val cancelScale by animateFloatAsState(if (target == 2) 1.3f else 1f, Press)
    val scale by animateFloatAsState(if (down) 0.92f else if (locked) 0.88f else 1f, Press)
    val corner by animateDpAsState(if (locked) 18.dp else 31.dp, tween(350))
    val fill by animateColorAsState(if (locked) c.accent else c.glass.copy(alpha = 0.16f), tween(350))
    val core by animateColorAsState(if (recording) c.accent else Color.White.copy(alpha = 0.9f), tween(250))
    val coreScale by animateFloatAsState(if (recording) 0.6f else 1f, Press)
    val stop by animateFloatAsState(if (locked) 1f else 0f, tween(250))
    val ring by animateColorAsState(if (warn) c.warn else c.ok, tween(300))
    val shape = RoundedCornerShape(corner)

    Box(Modifier.size(200.dp, 76.dp), Alignment.Center) {
        TargetPill(
            R.drawable.ic_lock,
            Modifier
                .offset { IntOffset(0, -(76.dp.toPx() * lift).roundToInt()) }
                .graphicsLayer {
                    alpha = lift
                    scaleX = lockScale
                    scaleY = lockScale
                },
        )
        TargetPill(
            R.drawable.ic_close,
            Modifier
                .offset { IntOffset(-(76.dp.toPx() * reveal).roundToInt(), 0) }
                .graphicsLayer {
                    alpha = reveal
                    scaleX = cancelScale
                    scaleY = cancelScale
                },
            if (locked) onVideoCancel else null,
        )
        Box(
            Modifier.size(76.dp).drawBehind {
                val w = 2.5.dp.toPx()
                val at = Offset(w / 2, w / 2)
                val arc = Size(size.width - w, size.height - w)
                drawArc(Color.White.copy(alpha = 0.12f), 0f, 360f, false, at, arc, style = Stroke(w))
                drawArc(ring, -90f, 360f * stability.value.coerceIn(0f, 1f), false, at, arc, style = Stroke(w, cap = StrokeCap.Round))
            },
        )
        Box(
            Modifier
                .size(62.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }.glass(shape, fill)
                .pointerInput(locked) {
                    val reach = 76.dp.toPx()
                    val snap = 40.dp.toPx()
                    awaitEachGesture {
                        awaitFirstDown()
                        down = true
                        if (locked) {
                            if (waitForUpOrCancellation() != null) {
                                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                                onVideoStop()
                            }
                            down = false
                            return@awaitEachGesture
                        }
                        var released = false
                        val up = withTimeoutOrNull(220) { waitForUpOrCancellation().also { released = true } }
                        if (released) {
                            if (up != null) {
                                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                                onShutter()
                            }
                            down = false
                            return@awaitEachGesture
                        }
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onVideoStart()
                        holding = true
                        val center = Offset(size.width / 2f, size.height / 2f)
                        do {
                            val event = awaitPointerEvent()
                            val p = event.changes.first().position - center
                            val next =
                                when {
                                    (p - Offset(0f, -reach)).getDistance() < snap -> 1
                                    (p - Offset(-reach, 0f)).getDistance() < snap -> 2
                                    else -> 0
                                }
                            if (next != 0 && next != target) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                            target = next
                        } while (event.changes.any { it.pressed })
                        holding = false
                        when (target) {
                            1 -> onVideoLock()
                            2 -> onVideoCancel()
                            else -> onVideoStop()
                        }
                        target = 0
                        down = false
                    }
                },
            Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(46.dp)
                    .graphicsLayer {
                        alpha = 1f - stop
                        scaleX = coreScale
                        scaleY = coreScale
                    }.background(core, CircleShape),
            )
            Icon(
                painterResource(R.drawable.ic_stop),
                "Stop",
                Modifier.size(24.dp).graphicsLayer { alpha = stop },
                tint = c.onAccent,
            )
        }
        AnimatedVisibility(recording, enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
            Row(
                Modifier
                    .offset { IntOffset(0, -lerp(68.dp.toPx(), 144.dp.toPx(), lift).roundToInt()) }
                    .height(32.dp)
                    .glass(CircleShape)
                    .padding(horizontal = 14.dp),
                Arrangement.spacedBy(8.dp),
                Alignment.CenterVertically,
            ) {
                PulseDot(c.accent)
                Mono(formatClock(elapsedMs))
            }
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
    onDone: () -> Unit,
) {
    GlassSheet(onDone) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), Arrangement.spacedBy(16.dp)) {
            if (session.thumbnailPaths.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(session.thumbnailPaths) { Thumb(it) }
                }
            }
            Mono(stats(session), color = LocalParaleColors.current.muted)
            when {
                export.active -> Bar(export.bytesDone.toFloat() / export.bytesTotal.coerceAtLeast(1L))
                export.done -> StatusChip(export.savedLabel, tone = ChipTone.Ok)
                else -> {
                    export.error?.let { StatusChip(it, tone = ChipTone.Deny) }
                    GlassPillButton(
                        "Save to Files",
                        { onSave(session) },
                        Modifier.fillMaxWidth(),
                        iconRes = R.drawable.ic_download,
                    )
                }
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

private fun TextureView.crop(
    width: Int,
    height: Int,
    buffer: AndroidSize,
) {
    val bw = if (buffer.height > 0 && buffer.width > 0) buffer.height.toFloat() else 3f
    val bh = if (buffer.height > 0 && buffer.width > 0) buffer.width.toFloat() else 4f
    val sx = maxOf(1f, height * bw / bh / width)
    val sy = maxOf(1f, width * bh / bw / height)
    setTransform(Matrix().apply { setScale(sx, sy, width / 2f, height / 2f) })
}

private fun FinishStage.label() =
    when (this) {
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

private fun stats(s: SessionSummary) =
    listOfNotNull(
        s.photoCount.takeIf { it > 0 }?.let { count(it, "photo") },
        s.videoCount.takeIf { it > 0 }?.let { count(it, "video") },
        s.depthCount.takeIf { it > 0 }?.let { "$it depth" },
        formatBytes(s.sizeBytes),
    ).joinToString(" · ")
