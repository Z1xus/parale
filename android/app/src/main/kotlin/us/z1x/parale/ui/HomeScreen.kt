package us.z1x.parale.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import us.z1x.parale.R
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.ui.theme.*

private val stamp = DateTimeFormatter.ofPattern("MMM d · HH:mm")

@Composable
fun HomeScreen(
    sessions: List<SessionSummary>,
    export: ExportProgress,
    onOpenSettings: () -> Unit,
    onPreWarmCapture: () -> Unit,
    onOpenCapture: () -> Unit,
    onSave: (SessionSummary) -> Unit,
    onShare: (SessionSummary) -> Unit,
    onDelete: (SessionSummary) -> Unit,
    onRecover: (SessionSummary) -> Unit,
) {
    val colors = LocalParaleColors.current
    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "parale",
                    color = colors.text,
                    fontFamily = ParaleSans,
                    fontSize = 22.sp,
                    lineHeight = 27.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = (-0.025).em,
                )
                GlassIconButton(R.drawable.ic_settings, "Settings", onOpenSettings)
            }
            AnimatedVisibility(export.active || export.done || export.error != null) {
                ExportBanner(export)
            }
            if (sessions.isEmpty()) {
                Column(
                    Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.size(96.dp).clip(CircleShape).lens(CircleShape).border(1.dp, colors.rim, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(painterResource(R.drawable.ic_camera), null, Modifier.size(32.dp), tint = colors.dim)
                    }
                    Text("No captures", color = colors.dim, fontFamily = ParaleSans, fontSize = 15.sp)
                }
            } else {
                LazyColumn(
                    Modifier.weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 124.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(sessions, key = { it.id }) { session ->
                        SessionCard(
                            session,
                            { onSave(session) },
                            { onShare(session) },
                            { onDelete(session) },
                            { onRecover(session) },
                            Modifier.animateItem(),
                        )
                    }
                }
            }
        }
        CaptureOrb(onPreWarmCapture, onOpenCapture, Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp))
    }
}

@Composable
private fun ExportBanner(export: ExportProgress) {
    val colors = LocalParaleColors.current
    val fraction = if (export.bytesTotal > 0) (export.bytesDone.toFloat() / export.bytesTotal).coerceIn(0f, 1f) else 0f
    GlassCard(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                export.error != null -> StatusChip("Export failed", tone = ChipTone.Deny)
                export.done -> StatusChip(export.savedLabel.ifEmpty { "Saved" }, tone = ChipTone.Ok)
                else -> {
                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp), tint = colors.accent)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(colors.track)) {
                            Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(colors.accent))
                        }
                        Text(
                            "${formatBytes(export.bytesDone)} / ${formatBytes(export.bytesTotal)}",
                            color = colors.muted,
                            fontFamily = ParaleMono,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionCard(
    session: SessionSummary,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    onRecover: () -> Unit,
    modifier: Modifier,
) {
    val colors = LocalParaleColors.current
    var deleting by remember { mutableStateOf(false) }
    val stats =
        buildList {
            add("${session.photoCount}")
            if (session.videoCount > 0) add("${session.videoCount}v")
            if (session.depthCount > 0) add("${session.depthCount}d")
            add(formatBytes(session.sizeBytes))
        }.joinToString(" · ")
    val time =
        remember(session.createdEpochMs) {
            Instant.ofEpochMilli(session.createdEpochMs).atZone(ZoneId.systemDefault()).format(stamp)
        }
    GlassCard(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (session.thumbnailPaths.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    session.thumbnailPaths.take(3).forEach { Thumbnail(it) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stats, color = colors.text, fontFamily = ParaleMono, fontSize = 15.sp)
                        if (session.exportedUri != null) {
                            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(14.dp), tint = colors.ok)
                        }
                    }
                    Text(
                        if (session.durationMs > 0) "$time · ${formatClock(session.durationMs)}" else time,
                        color = colors.dim,
                        fontFamily = ParaleMono,
                        fontSize = 12.sp,
                    )
                    if (session.incomplete) {
                        StatusChip("Incomplete", Modifier.padding(top = 6.dp), tone = ChipTone.Warn, leadingDot = true)
                    }
                }
                if (session.incomplete) {
                    GlassPillButton("Recover", onRecover, style = PillStyle.Tonal, iconRes = R.drawable.ic_recover, compact = true)
                } else {
                    GlassIconButton(R.drawable.ic_download, "Save", onSave, compact = true)
                    GlassIconButton(R.drawable.ic_share, "Share", onShare, compact = true)
                }
                GlassIconButton(R.drawable.ic_delete, "Delete", { deleting = true }, compact = true)
            }
        }
    }
    if (deleting) {
        GlassConfirmDialog(
            title = "Delete capture?",
            body = "This removes it from this phone.",
            confirmLabel = "Delete",
            cancelLabel = "Cancel",
            onConfirm = {
                deleting = false
                onDelete()
            },
            onDismiss = { deleting = false },
        )
    }
}

@Composable
private fun Thumbnail(path: String) {
    val bitmap = rememberThumbnail(path)
    Box(Modifier.size(80.dp).clip(RoundedCornerShape(14.dp)).background(LocalParaleColors.current.tile2)) {
        bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
    }
}

@Composable
private fun CaptureOrb(
    onPreWarmCapture: () -> Unit,
    onOpenCapture: () -> Unit,
    modifier: Modifier,
) {
    val colors = LocalParaleColors.current
    val haptic = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.92f else 1f, Press)
    Box(
        modifier
            .size(72.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }.drawBehind {
                drawCircle(Brush.radialGradient(listOf(colors.glow, Color.Transparent), radius = size.minDimension))
            }.clip(CircleShape)
            .pressFx(true)
            .lens(CircleShape)
            .background(colors.glass.copy(alpha = 0.24f))
            .border(1.dp, colors.rim, CircleShape)
            .semantics {
                role = Role.Button
                onClick {
                    onOpenCapture()
                    true
                }
            }.pointerInput(onPreWarmCapture, onOpenCapture) {
                awaitEachGesture {
                    awaitFirstDown()
                    pressed = true
                    onPreWarmCapture()
                    val up = waitForUpOrCancellation()
                    pressed = false
                    if (up != null) {
                        haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                        onOpenCapture()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_camera), "Capture", Modifier.size(28.dp), tint = colors.text)
    }
}
