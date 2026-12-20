package us.z1x.parale.ui

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import us.z1x.parale.BuildConfig
import us.z1x.parale.R
import us.z1x.parale.core.ImuRateMode
import us.z1x.parale.core.PhotoFormat
import us.z1x.parale.core.PreviewSize
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.UpdateState
import us.z1x.parale.core.VideoFps
import us.z1x.parale.core.VideoResolution
import us.z1x.parale.ui.theme.*

@Composable
fun SettingsScreen(
    settings: SettingsState,
    onChange: ((SettingsState) -> SettingsState) -> Unit,
    hasRearSpectral: Boolean,
    arCoreAvailable: Boolean,
    update: UpdateState,
    onCheckUpdates: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val colors = LocalParaleColors.current
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                onChange { it.copy(exportTreeUri = uri.toString()) }
            }
        }
    val spectral = if (hasRearSpectral) 1 else 0
    val sensors = 4 + spectral + if (arCoreAvailable) 1 else 0
    val custom = settings.exportTreeUri.isNotEmpty()
    val folder =
        if (custom) {
            DocumentsContract.getTreeDocumentId(Uri.parse(settings.exportTreeUri)).substringAfter(':').ifEmpty { "Storage" }
        } else {
            "Downloads/parale"
        }
    val resetFolder = { onChange { it.copy(exportTreeUri = "") } }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            GlassIconButton(R.drawable.ic_back, "Back", onBack)
            Text(
                "Settings",
                Modifier.weight(1f),
                color = colors.text,
                fontFamily = ParaleSans,
                fontSize = 22.sp,
                lineHeight = 27.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = (-0.025).em,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            SectionHeading("Capture")
            Choice(0, 6, "Photo format", listOf("RAW", "HEIC", "Both"), settings.photoFormat.ordinal) { i ->
                onChange { it.copy(photoFormat = PhotoFormat.entries[i]) }
            }
            Toggle(1, 6, "Max resolution", settings.maxResolution) { v -> onChange { it.copy(maxResolution = v) } }
            Toggle(2, 6, "Lossless RAW", settings.losslessRaw) { v -> onChange { it.copy(losslessRaw = v) } }
            Choice(3, 6, "Preview", listOf("1600", "2048", "Off"), settings.previewSize.ordinal) { i ->
                onChange { it.copy(previewSize = PreviewSize.entries[i]) }
            }
            Toggle(4, 6, "Lock exposure on sweep", settings.lockExposureOnSweep) { v -> onChange { it.copy(lockExposureOnSweep = v) } }
            Toggle(5, 6, "Volume keys shutter", settings.volumeShutter) { v -> onChange { it.copy(volumeShutter = v) } }

            SectionHeading("Video")
            Choice(0, 3, "Resolution", listOf("4K", "1080p"), settings.videoRes.ordinal) { i ->
                onChange { it.copy(videoRes = VideoResolution.entries[i]) }
            }
            Choice(1, 3, "Frame rate", listOf("30", "60"), settings.videoFps.ordinal) { i ->
                onChange { it.copy(videoFps = VideoFps.entries[i]) }
            }
            Toggle(2, 3, "Short GOP", settings.shortGop, "Easier frame seeking") { v -> onChange { it.copy(shortGop = v) } }

            SectionHeading("Sensors")
            Choice(0, sensors, "IMU rate", listOf("Direct", "200 Hz"), settings.imuRate.ordinal) { i ->
                onChange { it.copy(imuRate = ImuRateMode.entries[i]) }
            }
            Toggle(1, sensors, "Magnetometer", settings.recordMag) { v -> onChange { it.copy(recordMag = v) } }
            Toggle(2, sensors, "Barometer", settings.recordBaro) { v -> onChange { it.copy(recordBaro = v) } }
            if (hasRearSpectral) {
                Toggle(3, sensors, "Spectral sensor", settings.recordSpectral) { v -> onChange { it.copy(recordSpectral = v) } }
            }
            Toggle(3 + spectral, sensors, "Blur gate", settings.blurGate) { v -> onChange { it.copy(blurGate = v) } }
            if (arCoreAvailable) {
                Toggle(4 + spectral, sensors, "ARCore depth", settings.arCoreEnabled) { v -> onChange { it.copy(arCoreEnabled = v) } }
            }

            SectionHeading("Archive")
            Box(
                Modifier.combinedClickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onLongClick = if (custom) resetFolder else null,
                    onClick = { picker.launch(null) },
                ),
            ) {
                GroupedItem(0, 3) {
                    ServiceIcon(R.drawable.ic_folder)
                    ItemLabel("Save to", folder, supportingMono = true)
                    if (custom) GlassIconButton(R.drawable.ic_close, "Reset folder", resetFolder, compact = true)
                    Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(20.dp), tint = colors.dim)
                }
            }
            Toggle(1, 3, "Auto-save after finish", settings.autoSaveOnFinish) { v -> onChange { it.copy(autoSaveOnFinish = v) } }
            Toggle(2, 3, "Keep copy on phone", settings.keepLocalAfterExport) { v -> onChange { it.copy(keepLocalAfterExport = v) } }

            SectionHeading("Appearance")
            Toggle(0, 2, "Material You", settings.dynamicTheme) { v -> onChange { it.copy(dynamicTheme = v) } }
            Toggle(1, 2, "Ambient glow", settings.ambientGlow) { v -> onChange { it.copy(ambientGlow = v) } }

            SectionHeading("Updates")
            SwitchItem(0, 2, settings.autoUpdates, { v -> onChange { it.copy(autoUpdates = v) } }) {
                ServiceIcon(R.drawable.ic_update)
                ItemLabel("Automatic updates")
            }
            GroupedItem(1, 2) {
                ServiceIcon(R.drawable.ic_download)
                val status =
                    when (update) {
                        UpdateState.UP_TO_DATE -> "Up to date" to ChipTone.Ok
                        UpdateState.DOWNLOADING -> "Updating…" to ChipTone.Warn
                        UpdateState.FAILED -> "Check failed" to ChipTone.Deny
                        else -> null
                    }
                Column(Modifier.weight(1f).animateContentSize()) {
                    Text("Version", color = colors.text, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        BuildConfig.VERSION_NAME,
                        color = colors.dim,
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = ParaleMono,
                    )
                    status?.let { (text, tone) ->
                        StatusChip(text, Modifier.padding(top = 6.dp), tone = tone, pulse = update == UpdateState.DOWNLOADING)
                    }
                }
                GlassPillButton(
                    text = if (update == UpdateState.CHECKING) "Checking…" else "Check now",
                    onClick = onCheckUpdates,
                    style = PillStyle.Tonal,
                    enabled = update != UpdateState.CHECKING && update != UpdateState.DOWNLOADING,
                    compact = true,
                )
            }

            Column(
                Modifier.fillMaxWidth().padding(top = 32.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text("Made by z1xus", color = colors.dim, fontFamily = ParaleSans, fontSize = 13.sp, textAlign = TextAlign.Center)
                Text("v${BuildConfig.VERSION_NAME}", color = colors.dim, fontFamily = ParaleMono, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun Toggle(
    index: Int,
    count: Int,
    label: String,
    checked: Boolean,
    hint: String? = null,
    onCheckedChange: (Boolean) -> Unit,
) {
    SwitchItem(index, count, checked, onCheckedChange) {
        if (hint != null) ItemLabel(label, hint) else ItemLabel(label)
    }
}

@Composable
private fun Choice(
    index: Int,
    count: Int,
    label: String,
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    GroupedItem(index, count) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, color = LocalParaleColors.current.text, style = MaterialTheme.typography.bodyLarge)
            SegmentedControl(options, selected, onSelect, Modifier.fillMaxWidth())
        }
    }
}
