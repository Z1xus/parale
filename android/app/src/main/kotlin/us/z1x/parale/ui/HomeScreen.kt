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
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.innerShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import us.z1x.parale.R
import us.z1x.parale.core.ExportProgress
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.ui.theme.*

private val day = DateTimeFormatter.ofPattern("MMM d")
private val hour = DateTimeFormatter.ofPattern("HH:mm")

@Composable
fun HomeScreen(
    sessions: List<SessionSummary>,
    export: ExportProgress,
    recovery: FinishProgress?,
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
                Text("parale", color = colors.text, style = MaterialTheme.typography.titleLarge)
                GlassIconButton(R.drawable.ic_settings, "Settings", onOpenSettings)
            }
            AnimatedVisibility(export != ExportProgress.Idle) {
                ExportBanner(export)
            }
            if (recovery != null) {
                GlassCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(recovery.detail, color = colors.muted, fontFamily = ParaleMono, fontSize = 12.sp)
                        Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(colors.track)) {
                            Box(Modifier.fillMaxWidth(recovery.fraction).fillMaxHeight().background(colors.accent))
                        }
                    }
                }
            }
            if (sessions.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth().padding(bottom = 112.dp), contentAlignment = Alignment.Center) {
                    Text("No captures", color = colors.dim, style = MaterialTheme.typography.bodyLarge)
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
                            recovery == null,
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
    GlassCard(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                export is ExportProgress.Failed -> StatusChip("Export failed", tone = ChipTone.Deny)

                export is ExportProgress.Saved -> StatusChip(export.label.ifEmpty { "Saved" }, tone = ChipTone.Ok)

                export is ExportProgress.Writing -> {
                    Icon(painterResource(R.drawable.ic_download), null, Modifier.size(20.dp), tint = colors.accent)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(colors.track)) {
                            Box(Modifier.fillMaxWidth(export.fraction).fillMaxHeight().background(colors.accent))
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
    canRecover: Boolean,
    modifier: Modifier,
) {
    val colors = LocalParaleColors.current
    var deleting by remember { mutableStateOf(false) }
    val at = remember(session.createdEpochMs) { Instant.ofEpochMilli(session.createdEpochMs).atZone(ZoneId.systemDefault()) }
    GlassCard(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (session.thumbnailPaths.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    session.thumbnailPaths.take(3).forEach { Thumbnail(it) }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Metric(R.drawable.ic_camera, "${session.photoCount}")
                        if (session.videoCount > 0) Metric(R.drawable.ic_video, "${session.videoCount}")
                        if (session.depthCount > 0) Metric(R.drawable.ic_depth, "${session.depthCount}")
                        Text(formatBytes(session.sizeBytes), color = colors.text, fontFamily = ParaleMono, fontSize = 14.sp, maxLines = 1)
                        if (session.exportedUri != null) {
                            Icon(painterResource(R.drawable.ic_check), "Saved", Modifier.size(14.dp), tint = colors.ok)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        listOfNotNull(at.format(day), at.format(hour), session.durationMs.takeIf { it > 0 }?.let(::formatClock)).forEach {
                            Text(it, color = colors.dim, fontFamily = ParaleMono, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                    if (session.incomplete) {
                        StatusChip("Incomplete", Modifier.padding(top = 2.dp), tone = ChipTone.Warn, leadingDot = true)
                    }
                }
                if (session.incomplete) {
                    GlassPillButton("Recover", onRecover, style = PillStyle.Tonal, iconRes = R.drawable.ic_recover, enabled = canRecover, compact = true)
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
private fun Metric(
    iconRes: Int,
    text: String,
) {
    val colors = LocalParaleColors.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(painterResource(iconRes), null, Modifier.size(15.dp), tint = colors.muted)
        Text(text, color = colors.text, fontFamily = ParaleMono, fontSize = 14.sp, maxLines = 1)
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
            .innerShadow(CircleShape, Shadow(16.dp, Color.White.copy(alpha = 0.05f)))
            .border(1.dp, GlassRim, CircleShape)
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
                    val up = try {
                        onPreWarmCapture()
                        waitForUpOrCancellation()
                    } finally {
                        pressed = false
                    }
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
