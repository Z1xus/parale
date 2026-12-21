package us.z1x.parale.ui

import android.content.Intent
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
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
    val links = LocalUriHandler.current
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                runCatching {
                    DocumentsContract.getTreeDocumentId(uri)
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                }.onSuccess {
                    onChange { it.copy(exportTreeUri = uri.toString()) }
                }.onFailure {
                    Toast.makeText(context, "Cannot use this folder", Toast.LENGTH_SHORT).show()
                }
            }
        }
    val spectral = if (hasRearSpectral) 1 else 0
    val sensors = 4 + spectral + if (arCoreAvailable) 1 else 0
    val custom = settings.exportTreeUri.isNotEmpty()
    val folder =
        if (custom) {
            runCatching { DocumentsContract.getTreeDocumentId(settings.exportTreeUri.toUri()).substringAfter(':').ifEmpty { "Storage" } }
                .getOrDefault("Folder unavailable")
        } else {
            "Downloads/parale"
        }
    val resetFolder = { onChange { it.copy(exportTreeUri = "") } }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Row(
            Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassIconButton(R.drawable.ic_back, "Back", onBack)
            Text(
                "Settings",
                Modifier.weight(1f),
                color = colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleLarge,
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
            GroupedItem(0, 3, onClick = { picker.launch(null) }, onLongClick = if (custom) resetFolder else null) {
                ItemLabel("Save to", folder, supportingMono = true)
                if (custom) GlassIconButton(R.drawable.ic_close, "Reset folder", resetFolder, compact = true)
                Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(20.dp), tint = colors.dim)
            }
            Toggle(1, 3, "Auto-save after finish", settings.autoSaveOnFinish) { v -> onChange { it.copy(autoSaveOnFinish = v) } }
            Toggle(2, 3, "Keep copy on phone", settings.keepLocalAfterExport) { v -> onChange { it.copy(keepLocalAfterExport = v) } }

            SectionHeading("Appearance")
            Toggle(0, 2, "Material You", settings.dynamicTheme) { v -> onChange { it.copy(dynamicTheme = v) } }
            Toggle(1, 2, "Ambient glow", settings.ambientGlow) { v -> onChange { it.copy(ambientGlow = v) } }

            SectionHeading("About")
            Toggle(0, 3, "Automatic updates", settings.autoUpdates) { v -> onChange { it.copy(autoUpdates = v) } }
            GroupedItem(1, 3) {
                val status =
                    when (update) {
                        UpdateState.UpToDate -> "Up to date" to ChipTone.Ok
                        UpdateState.Downloading, is UpdateState.Installing -> "Updating…" to ChipTone.Warn
                        UpdateState.Failed -> "Check failed" to ChipTone.Deny
                        else -> null
                    }
                ItemLabel(
                    "Version",
                    BuildConfig.VERSION_NAME,
                    supportingMono = true,
                    chip = status?.let { (text, tone) -> { StatusChip(text, tone = tone, leadingDot = true, pulse = update.updating) } },
                )
                GlassPillButton(
                    text = if (update == UpdateState.Checking) "Checking…" else "Check now",
                    onClick = onCheckUpdates,
                    style = PillStyle.Tonal,
                    enabled = update != UpdateState.Checking && !update.updating,
                    compact = true,
                )
            }
            GroupedItem(2, 3, onClick = { links.openUri("https://z1x.us") }) {
                ItemLabel("Made by z1xus", "z1x.us", supportingMono = true)
                Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(20.dp), tint = colors.dim)
            }
            Spacer(Modifier.height(24.dp))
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
            Text(label, color = LocalParaleColors.current.text, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium))
            SegmentedControl(options, selected, onSelect, Modifier.fillMaxWidth())
        }
    }
}
