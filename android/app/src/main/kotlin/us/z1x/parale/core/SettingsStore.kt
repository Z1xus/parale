package us.z1x.parale.core

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val mutable = MutableStateFlow(prefs.read())
    val state: StateFlow<SettingsState> = mutable.asStateFlow()

    fun update(transform: (SettingsState) -> SettingsState) {
        synchronized(this) {
            val next = transform(mutable.value)
            if (next == mutable.value) return
            mutable.value = next
            prefs.write(next)
        }
    }
}

private inline fun <reified T : Enum<T>> SharedPreferences.enum(key: String, default: T): T = getString(key, null)?.let { name -> enumValues<T>().firstOrNull { it.name == name } } ?: default

private fun SharedPreferences.read(): SettingsState {
    val d = SettingsState()
    return SettingsState(
        photoFormat = enum("photoFormat", d.photoFormat),
        maxResolution = getBoolean("maxResolution", d.maxResolution),
        losslessRaw = getBoolean("losslessRaw", d.losslessRaw),
        videoRes = enum("videoRes", d.videoRes),
        videoFps = enum("videoFps", d.videoFps),
        shortGop = getBoolean("shortGop", d.shortGop),
        previewSize = enum("previewSize", d.previewSize),
        lockExposureOnSweep = getBoolean("lockExposureOnSweep", d.lockExposureOnSweep),
        volumeShutter = getBoolean("volumeShutter", d.volumeShutter),
        imuRate = enum("imuRate", d.imuRate),
        recordMag = getBoolean("recordMag", d.recordMag),
        recordBaro = getBoolean("recordBaro", d.recordBaro),
        recordSpectral = getBoolean("recordSpectral", d.recordSpectral),
        blurGate = getBoolean("blurGate", d.blurGate),
        arCoreEnabled = getBoolean("arCoreEnabled", d.arCoreEnabled),
        markerSizeMm = getFloat("markerSizeMm", d.markerSizeMm),
        compactShare = getBoolean("compactShare", d.compactShare),
        exportTreeUri = getString("exportTreeUri", d.exportTreeUri) ?: d.exportTreeUri,
        autoSaveOnFinish = getBoolean("autoSaveOnFinish", d.autoSaveOnFinish),
        keepLocalAfterExport = getBoolean("keepLocalAfterExport", d.keepLocalAfterExport),
        dynamicTheme = getBoolean("dynamicTheme", d.dynamicTheme),
        ambientGlow = getBoolean("ambientGlow", d.ambientGlow),
        autoUpdates = getBoolean("autoUpdates", d.autoUpdates),
    )
}

private fun SharedPreferences.write(s: SettingsState) = edit {
    putString("photoFormat", s.photoFormat.name)
    putBoolean("maxResolution", s.maxResolution)
    putBoolean("losslessRaw", s.losslessRaw)
    putString("videoRes", s.videoRes.name)
    putString("videoFps", s.videoFps.name)
    putBoolean("shortGop", s.shortGop)
    putString("previewSize", s.previewSize.name)
    putBoolean("lockExposureOnSweep", s.lockExposureOnSweep)
    putBoolean("volumeShutter", s.volumeShutter)
    putString("imuRate", s.imuRate.name)
    putBoolean("recordMag", s.recordMag)
    putBoolean("recordBaro", s.recordBaro)
    putBoolean("recordSpectral", s.recordSpectral)
    putBoolean("blurGate", s.blurGate)
    putBoolean("arCoreEnabled", s.arCoreEnabled)
    putFloat("markerSizeMm", s.markerSizeMm)
    putBoolean("compactShare", s.compactShare)
    putString("exportTreeUri", s.exportTreeUri)
    putBoolean("autoSaveOnFinish", s.autoSaveOnFinish)
    putBoolean("keepLocalAfterExport", s.keepLocalAfterExport)
    putBoolean("dynamicTheme", s.dynamicTheme)
    putBoolean("ambientGlow", s.ambientGlow)
    putBoolean("autoUpdates", s.autoUpdates)
}
