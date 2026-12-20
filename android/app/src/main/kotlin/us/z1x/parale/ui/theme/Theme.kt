package us.z1x.parale.ui.theme

import android.graphics.BitmapFactory
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader.TileMode
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.z1x.parale.R
import java.util.Locale

data class ParaleColors(
    val accent: Color,
    val onAccent: Color,
    val glass: Color,
    val glow: Color,
    val track: Color,
    val text: Color,
    val muted: Color,
    val dim: Color,
    val rim: Color,
    val tile: Color,
    val tile2: Color,
    val tile3: Color,
    val line: Color,
    val live: Color,
    val notice: Color,
    val ok: Color,
    val warn: Color,
    val deny: Color,
    val hair: Color,
)

val LocalParaleColors: ProvidableCompositionLocal<ParaleColors> = staticCompositionLocalOf { error("No ParaleColors") }

val LocalBackdropLayer: ProvidableCompositionLocal<GraphicsLayer?> = staticCompositionLocalOf { null }

val ParaleSans =
    FontFamily(
        listOf(400, 500, 520, 540, 600, 700).map {
            Font(R.font.sans, FontWeight(it), variationSettings = FontVariation.Settings(FontVariation.weight(it)))
        },
    )

val ParaleMono = FontFamily(Font(R.font.mono_regular, FontWeight.Normal), Font(R.font.mono_medium, FontWeight.Medium))

private val ParaleType =
    Typography().run {
        val base = TextStyle(platformStyle = PlatformTextStyle(includeFontPadding = false), lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.Both))
        val tight = base.copy(fontFamily = ParaleSans, fontWeight = FontWeight(520), letterSpacing = (-0.025).em)
        val body = base.copy(fontFamily = ParaleSans, letterSpacing = 0.sp)
        Typography(
            displayLarge = displayLarge.merge(tight),
            displayMedium = displayMedium.merge(tight),
            displaySmall = displaySmall.merge(tight),
            headlineLarge = headlineLarge.merge(tight),
            headlineMedium = headlineMedium.merge(tight).copy(fontSize = 28.sp, lineHeight = 32.sp),
            headlineSmall = headlineSmall.merge(tight),
            titleLarge = titleLarge.merge(tight).copy(fontSize = 22.sp, lineHeight = 27.sp),
            titleMedium = titleMedium.merge(tight),
            titleSmall = titleSmall.merge(tight),
            bodyLarge = bodyLarge.merge(body).copy(fontSize = 15.sp, lineHeight = 22.5.sp),
            bodyMedium = bodyMedium.merge(body).copy(fontSize = 13.sp, lineHeight = 19.5.sp),
            bodySmall = bodySmall.merge(body),
            labelLarge = labelLarge.merge(body).copy(fontSize = 15.sp, fontWeight = FontWeight(520)),
            labelMedium = labelMedium.merge(body).copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.03.em),
            labelSmall = labelSmall.merge(body).copy(fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
        )
    }

private val Rim =
    object : ShaderBrush() {
        override fun createShader(size: Size): Shader {
            val d = (size.width + size.height) / 4
            val c = Offset(size.width / 2, size.height / 2)
            return LinearGradientShader(
                from = c - Offset(d, d),
                to = c + Offset(d, d),
                colors = listOf(0.48f, 0.10f, 0.03f, 0.28f).map { Color.White.copy(alpha = it) },
                colorStops = listOf(0f, 0.28f, 0.55f, 1f),
            )
        }
    }

private val Glow = Shadow(16.dp, Color.White.copy(alpha = 0.035f))
private val TopLight = Shadow(0.dp, Color.White.copy(alpha = 0.04f), offset = DpOffset(0.dp, 1.dp))
val Press: SpringSpec<Float> = spring(dampingRatio = 0.5f, stiffness = 550f)

private const val LENS_SHADER = """
    uniform shader backdrop;
    uniform float2 size;
    uniform float radius;
    uniform float bezel;
    uniform float dpr;

    half4 main(float2 p) {
        float2 c = p - size * 0.5;
        float2 q = abs(c) - size * 0.5 + radius;
        float edge = length(max(q, 0.0));
        float dist = radius - edge - min(max(q.x, q.y), 0.0);
        float2 n = q.x > 0.0 && q.y > 0.0 ? sign(c) * q / edge : q.x > q.y ? float2(sign(c.x), 0.0) : float2(0.0, sign(c.y));
        float k = pow(max(0.0, 1.0 - dist / bezel), 2.0);
        float2 lo = float2(0.5);
        float2 hi = max(lo, size - 0.5);
        float2 s = clamp(p - n * k * bezel * 1.1, lo, hi);
        float2 split = n * k * 1.2 * dpr;
        half4 color = backdrop.eval(s);
        color.r = backdrop.eval(clamp(s + split, lo, hi)).r;
        color.b = backdrop.eval(clamp(s - split, lo, hi)).b;
        half l = dot(color.rgb, half3(0.2126, 0.7152, 0.0722));
        return half4(clamp(mix(half3(l), color.rgb, 1.15), 0.0, color.a), color.a);
    }
"""

private const val FX_SHADER = """
    uniform float2 size;
    uniform float2 ptr;
    uniform float3 ring;
    uniform float t;
    uniform float energy;
    uniform float dpr;
    uniform float primary;
    uniform float held;

    float box(float2 p, float2 b, float r) {
        float2 q = abs(p) - b + r;
        return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
    }

    float tri(float2 p) {
        float2 n = fract(p * float2(5.3987, 5.4421));
        n += dot(n.yx, n.xy + float2(21.5351, 14.3137));
        float xy = n.x * n.y;
        return fract(xy * 95.4307) + fract(xy * 75.04961) - 1.0;
    }

    half4 main(float2 px) {
        float2 c = size * 0.5;
        float d = box(px - c, c, min(c.x, c.y));
        float3 tint = primary > 0.5 ? float3(1.0, 0.84, 0.88) : float3(0.85, 0.76, 0.88);
        float near = exp(-pow(length(px - ptr) / (220.0 * dpr), 2.0));
        float facing = 0.35 + 0.65 * max(dot(normalize(px - c + 1e-4), normalize(ptr - c + 1e-4)), 0.0);
        float edge = smoothstep(1.4 * dpr, 0.0, abs(d + 0.5 * dpr)) * near * facing * 0.7;
        float3 col = tint * edge;
        float a = edge;
        if (held > 0.5) {
            float ph = dot(ptr / max(size, float2(1.0)), float2(0.9, 0.7)) + t * 0.12;
            float n = tri(floor(px));
            float s = 0.0;
            for (int k = 0; k < 3; k++) {
                float l = float(k) * 0.12;
                float v = n + sin(3.14159 * (ph + 0.35 * float(k))) * 0.35;
                s += step(l, v) * step(v, l + 0.035);
            }
            float lit = clamp(s, 0.0, 1.0) * exp(-pow(length(px - ptr) / (70.0 * dpr), 2.0)) * (primary > 0.5 ? 0.06 : 0.035);
            float sheen = exp(-pow(length(px - ptr) / (90.0 * dpr), 2.0)) * 0.07;
            col += tint * (lit + sheen);
            a += lit + sheen;
        }
        if (ring.z < 1.0) {
            float rad = ring.z * max(size.x, size.y);
            float w = 1.5 * dpr;
            float fade = (1.0 - ring.z) * 0.5;
            float rp = smoothstep(w, 0.0, abs(length(px - ring.xy) - rad)) * fade;
            float rl = smoothstep(w, 0.0, abs(length(px - ring.xy) - rad + 2.0 * dpr)) * fade * 0.7;
            col += float3(0.93, 0.36, 0.47) * rp + float3(0.76, 0.83, 0.36) * rl;
            a += max(rp, rl);
        }
        a = clamp(a, 0.0, 1.0) * energy;
        return half4(min(col * energy, float3(a)), a);
    }
"""

@Composable
fun Modifier.lens(shape: Shape): Modifier {
    val backdrop = LocalBackdropLayer.current ?: return this
    val shader = remember { RuntimeShader(LENS_SHADER) }
    val layer = rememberGraphicsLayer()
    var origin by remember { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin = it.positionInRoot() }.drawWithCache {
        val corner = (shape.createOutline(size, layoutDirection, this) as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x ?: 0f
        val radius = minOf(corner, size.minDimension / 2)
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("radius", radius)
        shader.setFloatUniform("bezel", radius.coerceIn(10.dp.toPx(), 32.dp.toPx()))
        shader.setFloatUniform("dpr", density)
        val blur = 1.5.dp.toPx()
        layer.renderEffect = RenderEffect.createBlurEffect(blur, blur, RenderEffect.createRuntimeShaderEffect(shader, "backdrop"), TileMode.CLAMP).asComposeRenderEffect()
        onDrawBehind {
            if (origin.isSpecified && size.minDimension > 0f) {
                layer.record { translate(-origin.x, -origin.y) { drawLayer(backdrop) } }
                drawLayer(layer)
            }
        }
    }
}

@Composable
fun Modifier.pressFx(primary: Boolean): Modifier {
    val resolver = LocalContext.current.contentResolver
    if (remember { Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f }) return this
    val shader = remember { RuntimeShader(FX_SHADER) }
    val brush = remember(shader) { ShaderBrush(shader) }
    var start by remember { mutableStateOf(Offset.Zero) }
    var at by remember { mutableStateOf(Offset.Zero) }
    var down by remember { mutableLongStateOf(0L) }
    var up by remember { mutableLongStateOf(0L) }
    var now by remember { mutableLongStateOf(0L) }
    LaunchedEffect(down) {
        if (down == 0L) return@LaunchedEffect
        do {
            now = withFrameNanos { it }
        } while (up < down || now - up < 500_000_000L || now - down < 320_000_000L)
    }
    return pointerInput(Unit) {
        awaitEachGesture {
            start = awaitFirstDown(requireUnconsumed = false).position
            at = start
            down = System.nanoTime()
            now = down
            do {
                val event = awaitPointerEvent()
                event.changes.firstOrNull()?.let { at = it.position }
            } while (event.changes.any { it.pressed })
            up = System.nanoTime()
        }
    }.drawWithContent {
        drawContent()
        val held = up < down
        val elapsed = (now - down).coerceAtLeast(0L)
        val sinceUp = (now - up).coerceAtLeast(0L)
        val energy = if (held) 1f else 1f - sinceUp / 5e8f
        val age = (elapsed / 3.2e8f).coerceIn(0f, 1f)
        if (down == 0L || (energy <= 0f && age >= 1f)) return@drawWithContent
        shader.setFloatUniform("size", size.width, size.height)
        shader.setFloatUniform("ptr", at.x, at.y)
        shader.setFloatUniform("ring", start.x, start.y, age)
        shader.setFloatUniform("t", elapsed / 1e9f)
        shader.setFloatUniform("energy", energy.coerceIn(0f, 1f))
        shader.setFloatUniform("dpr", density)
        shader.setFloatUniform("primary", if (primary) 1f else 0f)
        shader.setFloatUniform("held", if (held) 1f else 0f)
        drawRect(brush, blendMode = BlendMode.Screen)
    }
}

@Composable
fun ParaleTheme(
    dynamic: Boolean,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val (colors, scheme) =
        remember(dynamic, context) {
            fun res(id: Int) = Color(context.getColor(id))
            val palette =
                ParaleColors(
                    accent = res(R.color.palette_accent),
                    onAccent = res(R.color.palette_on_accent),
                    glass = res(R.color.palette_glass),
                    glow = res(R.color.palette_glow),
                    track = res(R.color.palette_track),
                    text = res(R.color.palette_text),
                    muted = res(R.color.palette_muted),
                    dim = res(R.color.palette_dim),
                    rim = res(R.color.palette_rim),
                    tile = res(R.color.palette_tile),
                    tile2 = res(R.color.palette_tile_2),
                    tile3 = res(R.color.palette_tile_3),
                    line = res(R.color.palette_line),
                    live = res(R.color.palette_live),
                    notice = res(R.color.palette_notice),
                    ok = res(R.color.palette_ok),
                    warn = res(R.color.palette_warn),
                    deny = res(R.color.palette_deny),
                    hair = res(R.color.palette_muted).copy(alpha = 0.12f),
                )
            val system = if (dynamic) dynamicDarkColorScheme(context) else null
            val parale =
                system?.run {
                    palette.copy(
                        accent = primary,
                        onAccent = onPrimary,
                        glass = primaryContainer,
                        glow = lerp(primaryContainer, Color.Black, 0.3f),
                        track = secondaryContainer,
                        text = onSurface,
                        muted = onSurfaceVariant,
                        dim = outline,
                        rim = tertiaryContainer,
                        tile = surfaceContainer,
                        tile2 = surfaceContainerHigh,
                        tile3 = surfaceContainerHighest,
                        line = outlineVariant,
                        live = lerp(surfaceContainer, primary, 0.12f),
                        notice = errorContainer,
                        hair = onSurfaceVariant.copy(alpha = 0.12f),
                    )
                } ?: palette
            parale to
                (system ?: darkColorScheme()).copy(
                    primary = parale.accent,
                    onPrimary = parale.onAccent,
                    primaryContainer = parale.glass,
                    onPrimaryContainer = parale.text,
                    secondaryContainer = parale.track,
                    onSecondaryContainer = parale.text,
                    tertiaryContainer = parale.live,
                    background = Color.Black,
                    onBackground = parale.text,
                    surface = Color.Black,
                    onSurface = parale.text,
                    onSurfaceVariant = parale.muted,
                    surfaceBright = parale.tile,
                    surfaceContainerLowest = Color.Black,
                    surfaceContainerLow = parale.tile,
                    surfaceContainer = parale.tile,
                    surfaceContainerHigh = parale.tile2,
                    surfaceContainerHighest = parale.tile3,
                    outline = parale.dim,
                    outlineVariant = parale.line,
                    error = parale.deny,
                    errorContainer = parale.notice,
                )
        }
    CompositionLocalProvider(LocalParaleColors provides colors) {
        MaterialTheme(colorScheme = scheme, typography = ParaleType) {
            CompositionLocalProvider(LocalContentColor provides colors.text, content = content)
        }
    }
}

@Composable
fun ParaleBackdrop(
    glowEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalParaleColors.current
    Spacer(
        modifier.fillMaxSize().drawWithCache {
            fun bloom(
                color: Color,
                a: Float,
                x: Float,
                y: Float,
                r: Float,
            ) = Brush.radialGradient(
                0f to color.copy(alpha = a),
                0.4f to color.copy(alpha = a * 0.55f),
                0.75f to color.copy(alpha = a * 0.15f),
                1f to color.copy(alpha = 0f),
                center = Offset(size.width * x, size.height * y),
                radius = size.maxDimension * r,
            )
            val blooms =
                listOf(
                    bloom(c.glow, 0.55f, 0.18f, -0.04f, 0.85f),
                    bloom(c.glass, 0.16f, 1.05f, 0.32f, 0.6f),
                    bloom(c.glow, 0.28f, 0.1f, 1.05f, 0.7f),
                )
            onDrawBehind {
                if (glowEnabled) {
                    drawRect(Color.Black)
                    blooms.forEach { drawRect(it) }
                } else {
                    drawRect(c.tile)
                }
            }
        },
    )
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(28.dp),
    live: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalParaleColors.current
    val fill by animateColorAsState(
        if (live) c.accent.copy(alpha = 0.08f).compositeOver(c.glass.copy(alpha = 0.14f)) else c.glass.copy(alpha = 0.10f),
        tween(600),
    )
    Column(
        modifier
            .clip(shape)
            .lens(shape)
            .background(fill)
            .innerShadow(shape, Glow)
            .border(1.dp, Rim, shape),
    ) {
        CompositionLocalProvider(LocalBackdropLayer provides null) { content() }
    }
}

@Composable
private fun Pressable(
    onClick: () -> Unit,
    fill: Color,
    pressedFill: Color,
    modifier: Modifier,
    enabled: Boolean = true,
    glass: Boolean = true,
    padding: Dp = 0.dp,
    content: @Composable RowScope.() -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, Press)
    val fade by animateFloatAsState(if (enabled) 1f else 0.5f, tween(200))
    val color by animateColorAsState(if (pressed) pressedFill else fill, tween(200))
    val haptic = LocalHapticFeedback.current
    Row(
        modifier
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = fade
            }.clip(CircleShape)
            .then(if (enabled) Modifier.pressFx(primary = !glass) else Modifier)
            .then(if (glass) Modifier.lens(CircleShape) else Modifier)
            .background(color)
            .then(if (glass) Modifier.innerShadow(CircleShape, Glow) else Modifier)
            .border(1.dp, Rim, CircleShape)
            .clickable(source, null, enabled, role = Role.Button) {
                haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                onClick()
            }.padding(horizontal = padding),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

enum class PillStyle { Primary, Tonal, Danger }

@Composable
fun GlassPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Primary,
    iconRes: Int? = null,
    enabled: Boolean = true,
    compact: Boolean = false,
) {
    val c = LocalParaleColors.current
    val (fill, pressed, ink) =
        when (style) {
            PillStyle.Primary -> Triple(c.accent, c.accent, c.onAccent)
            PillStyle.Tonal -> Triple(c.glass.copy(alpha = 0.14f), c.glass.copy(alpha = 0.22f), c.text)
            PillStyle.Danger -> Triple(c.glass.copy(alpha = 0.10f), c.accent.copy(alpha = 0.14f), c.deny)
        }
    Pressable(
        onClick,
        fill,
        pressed,
        modifier.height(if (compact) 38.dp else 48.dp),
        enabled,
        glass = style != PillStyle.Primary,
        padding = if (compact) 16.dp else 24.dp,
    ) {
        if (iconRes != null) Icon(painterResource(iconRes), null, Modifier.size(if (compact) 16.dp else 18.dp), tint = ink)
        Text(
            text,
            color = ink,
            maxLines = 1,
            style = MaterialTheme.typography.labelLarge.copy(fontSize = if (compact) 14.sp else 15.sp),
        )
    }
}

@Composable
fun GlassIconButton(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = LocalParaleColors.current.muted,
    compact: Boolean = false,
) {
    val c = LocalParaleColors.current
    Pressable(onClick, c.glass.copy(alpha = 0.14f), c.glass.copy(alpha = 0.22f), modifier.size(if (compact) 34.dp else 40.dp)) {
        Icon(painterResource(iconRes), contentDescription, Modifier.size(if (compact) 16.dp else 18.dp), tint = tint)
    }
}

enum class ChipTone { Neutral, Ok, Warn, Deny }

@Composable
fun StatusChip(
    text: String,
    modifier: Modifier = Modifier,
    tone: ChipTone = ChipTone.Neutral,
    leadingDot: Boolean = false,
    pulse: Boolean = false,
) {
    val c = LocalParaleColors.current
    val (fill, ink) =
        when (tone) {
            ChipTone.Neutral -> c.tile2 to c.muted
            ChipTone.Ok -> c.ok.copy(alpha = 0.1f) to c.ok
            ChipTone.Warn -> c.warn.copy(alpha = 0.1f) to c.warn
            ChipTone.Deny -> c.deny.copy(alpha = 0.1f) to c.deny
        }
    Row(
        modifier.height(24.dp).background(fill, CircleShape).padding(horizontal = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingDot) {
            val halo =
                if (pulse) {
                    rememberInfiniteTransition().animateFloat(
                        0f,
                        1f,
                        infiniteRepeatable(tween(1600, easing = LinearOutSlowInEasing)),
                    )
                } else {
                    null
                }
            Box(
                Modifier.size(6.dp).drawBehind {
                    halo?.value?.let { drawCircle(ink, size.minDimension / 2 * (1 + it * 1.4f), alpha = 0.45f * (1 - it)) }
                    drawCircle(ink)
                },
            )
        }
        Text(text, color = ink, maxLines = 1, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
fun SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    val position by animateFloatAsState(selectedIndex.toFloat(), spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow))
    Row(
        modifier.background(c.tile, CircleShape).padding(4.dp).drawBehind {
            val gap = 4.dp.toPx()
            val width = (size.width - gap * (options.size - 1)) / options.size
            drawRoundRect(c.track, Offset(position * (width + gap), 0f), Size(width, size.height), CornerRadius(size.height / 2))
        },
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEachIndexed { i, label ->
            val ink by animateColorAsState(if (i == selectedIndex) c.text else c.muted, tween(250))
            Box(
                Modifier.weight(1f).height(40.dp).clip(CircleShape).selectable(i == selectedIndex, null, null, role = Role.Tab) {
                    haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    onSelect(i)
                },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, color = ink, maxLines = 1, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
            }
        }
    }
}

@Composable
fun SectionHeading(
    text: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), LocalParaleColors.current.dim, style = MaterialTheme.typography.labelMedium)
        trailing?.invoke()
    }
}

@Composable
fun GroupedItem(
    index: Int,
    count: Int,
    onClick: (() -> Unit)? = null,
    color: Color = LocalParaleColors.current.tile,
    content: @Composable RowScope.() -> Unit,
) {
    val top = if (index == 0) 18.dp else 6.dp
    val bottom = if (index == count - 1) 18.dp else 6.dp
    val shape = RoundedCornerShape(top, top, bottom, bottom)
    Row(
        Modifier
            .padding(horizontal = 16.dp, vertical = 1.5.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(color)
            .innerShadow(shape, TopLight)
            .then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier)
            .heightIn(min = 68.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalBackdropLayer provides null) { content() }
    }
}

@Composable
fun ServiceIcon(
    iconRes: Int,
    tint: Color = LocalParaleColors.current.muted,
    size: Dp = 40.dp,
) {
    Box(Modifier.size(size).background(LocalParaleColors.current.tile2, RoundedCornerShape(size * 0.35f)), contentAlignment = Alignment.Center) {
        Icon(painterResource(iconRes), null, Modifier.size(size * 0.475f), tint = tint)
    }
}

@Composable
fun RowScope.ItemLabel(
    headline: String,
    vararg supporting: String,
    supportingMono: Boolean = false,
    bright: Boolean = true,
    headlineColor: Color? = null,
    chip: (@Composable () -> Unit)? = null,
) {
    val c = LocalParaleColors.current
    Column(Modifier.weight(1f)) {
        Row(Modifier.heightIn(min = 24.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Text(
                headline,
                Modifier.weight(1f, fill = false),
                headlineColor ?: if (bright) c.text else c.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
            )
            chip?.invoke()
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            for (item in supporting.filter { it.isNotEmpty() }) {
                Text(
                    item,
                    color = c.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = if (supportingMono) ParaleMono else ParaleSans),
                )
            }
        }
    }
}

@Composable
fun FactTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    mono: Boolean = true,
    onClick: (() -> Unit)? = null,
    maxLines: Int = 1,
) {
    val c = LocalParaleColors.current
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier
            .clip(shape)
            .background(c.tile)
            .innerShadow(shape, TopLight)
            .then(onClick?.let { Modifier.clickable(onClick = it) } ?: Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, color = c.dim, maxLines = 1, style = MaterialTheme.typography.labelSmall)
        Text(
            value,
            color = c.text,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodyLarge.copy(fontFamily = if (mono) ParaleMono else ParaleSans),
        )
    }
}

@Composable
fun SwitchItem(
    index: Int,
    count: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    val flip = { on: Boolean ->
        haptic.performHapticFeedback(if (on) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
        onCheckedChange(on)
    }
    GroupedItem(index = index, count = count, onClick = { flip(!checked) }) {
        content()
        Switch(
            checked,
            flip,
            colors =
                SwitchDefaults.colors(
                    checkedThumbColor = colors.onAccent,
                    checkedTrackColor = colors.accent,
                    checkedBorderColor = colors.accent,
                    uncheckedThumbColor = colors.dim,
                    uncheckedTrackColor = colors.tile3,
                    uncheckedBorderColor = colors.line,
                ),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GlassSheet(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = LocalParaleColors.current
    val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = shape,
        containerColor = c.tile.copy(alpha = 0.96f),
        contentColor = c.text,
        tonalElevation = 0.dp,
        scrimColor = Color.Black.copy(alpha = 0.62f),
        dragHandle = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .border(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.22f), Color.Transparent)), shape),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(36.dp, 4.dp).background(c.dim.copy(alpha = 0.5f), CircleShape))
            }
        },
    ) {
        CompositionLocalProvider(LocalBackdropLayer provides null) { content() }
    }
}

@Composable
fun GlassConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    cancelLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = true,
) {
    val c = LocalParaleColors.current
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val blur = with(LocalDensity.current) { 6.dp.roundToPx() }
        val rise = remember { Animatable(0f) }
        LaunchedEffect(window) {
            window?.apply {
                setDimAmount(0.62f)
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                attributes = attributes.apply { blurBehindRadius = blur }
            }
            rise.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = 500f))
        }
        CompositionLocalProvider(LocalBackdropLayer provides null) {
            GlassCard(
                Modifier
                    .padding(16.dp)
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        val t = rise.value
                        alpha = t.coerceIn(0f, 1f)
                        translationY = (1 - t) * 12.dp.toPx()
                        scaleX = 0.98f + 0.02f * t
                        scaleY = scaleX
                    }.background(c.tile.copy(alpha = 0.94f), RoundedCornerShape(28.dp)),
            ) {
                Column(Modifier.padding(26.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(title, color = c.text, style = MaterialTheme.typography.titleLarge)
                    Text(body, color = c.dim, style = MaterialTheme.typography.bodyLarge)
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp), Arrangement.spacedBy(8.dp, Alignment.End)) {
                        GlassPillButton(cancelLabel, onDismiss, style = PillStyle.Tonal)
                        GlassPillButton(confirmLabel, onConfirm, style = if (danger) PillStyle.Danger else PillStyle.Primary)
                    }
                }
            }
        }
    }
}

@Composable
fun ToastBanner(
    message: String?,
    modifier: Modifier = Modifier,
) {
    val c = LocalParaleColors.current
    var last by remember { mutableStateOf("") }
    if (message != null) last = message
    AnimatedVisibility(
        message != null,
        modifier,
        enter = fadeIn(tween(200)) + slideInVertically(spring(dampingRatio = 0.7f, stiffness = 500f)) { it / 2 },
        exit = fadeOut(tween(160)) + slideOutVertically(tween(200)) { it / 2 },
    ) {
        Row(
            Modifier
                .dropShadow(CircleShape, Shadow(24.dp, Color.Black.copy(alpha = 0.5f), offset = DpOffset(0.dp, 8.dp)))
                .clip(CircleShape)
                .lens(CircleShape)
                .background(c.glass.copy(alpha = 0.18f).compositeOver(c.tile.copy(alpha = 0.94f)))
                .border(1.dp, Rim, CircleShape)
                .padding(start = 16.dp, end = 20.dp, top = 12.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp), tint = c.ok)
            Text(last, color = c.text, style = MaterialTheme.typography.bodyLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium))
        }
    }
}

@Composable
fun rememberThumbnail(
    path: String,
    maxPx: Int = 320,
): ImageBitmap? =
    produceState<ImageBitmap?>(null, path, maxPx) {
        value =
            withContext(Dispatchers.IO) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxPx) sample *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
            }
    }.value

fun formatBytes(bytes: Long): String =
    when {
        bytes < 1_000L -> "$bytes B"
        bytes < 1_000_000L -> "${bytes / 1_000} KB"
        bytes < 1_000_000_000L -> "${bytes / 1_000_000} MB"
        bytes < 10_000_000_000L -> "${bytes / 1_000_000_000}.${bytes / 100_000_000 % 10} GB"
        else -> "${bytes / 1_000_000_000} GB"
    }

fun formatClock(ms: Long): String {
    val seconds = ms / 1000
    val hours = seconds / 3600
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
    } else {
        String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    }
}
