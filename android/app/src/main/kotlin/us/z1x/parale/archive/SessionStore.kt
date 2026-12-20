package us.z1x.parale.archive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.BuildConfig
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.bridge.ZipProgressCallback
import us.z1x.parale.core.CameraSpec
import us.z1x.parale.core.DepthRecord
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.SegmentRecord
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoRecord

private const val TILE_W = 256
private const val TILE_H = 192
private const val THUMB_PX = 320

private class Snapshot(
    val workDir: File,
    val sessionId: String,
    val createdMs: Long,
    val startNs: Long,
    val specs: List<CameraSpec>,
    val shots: List<ShotRecord>,
    val videos: List<VideoRecord>,
    val depths: List<DepthRecord>,
    val segments: List<SegmentRecord>,
    val arCoreUsed: Boolean,
)

class SessionStore(private val context: Context) {
    private val root = File(context.filesDir, "sessions").apply { mkdirs() }
    private val thumbsRoot = File(context.filesDir, "thumbs")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = ConcurrentHashMap.newKeySet<String>()
    private val sealed = ConcurrentHashMap.newKeySet<String>()
    private val stateLock = Any()
    private val refreshLock = Mutex()
    private val snapshots = Channel<Snapshot>(Channel.CONFLATED)
    private val mutableSessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    private val mutableFinish = MutableStateFlow(FinishProgress())

    val sessions: StateFlow<List<SessionSummary>> = mutableSessions.asStateFlow()
    val finishProgress: StateFlow<FinishProgress> = mutableFinish.asStateFlow()

    init {
        scope.launch { for (snapshot in snapshots) runCatching { writeSnapshot(snapshot) } }
        refreshSessions()
    }

    fun refreshSessions() {
        scope.launch { refresh() }
    }

    fun createWorkDir(): Pair<String, File> {
        val base = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
        val id =
            generateSequence(1) { it + 1 }
                .map { if (it == 1) base else "${base}_$it" }
                .first { !File(root, "work_$it").exists() && !File(root, "parale_$it.zip").exists() }
        val dir = File(root, "work_$id")
        listOf("raw", "previews", "video", "depth").forEach { File(dir, it).mkdirs() }
        active += dir.path
        return id to dir
    }

    fun persistProgressSnapshot(
        workDir: File,
        sessionId: String,
        createdMs: Long,
        startNs: Long,
        specs: List<CameraSpec>,
        shots: List<ShotRecord>,
        videos: List<VideoRecord>,
        depths: List<DepthRecord>,
        segments: List<SegmentRecord>,
        arCoreUsed: Boolean,
    ) {
        snapshots.trySend(Snapshot(workDir, sessionId, createdMs, startNs, specs.toList(), shots.toList(), videos.toList(), depths.toList(), segments.toList(), arCoreUsed))
    }

    suspend fun finishSession(
        workDir: File,
        sessionId: String,
        createdMs: Long,
        startNs: Long,
        endNs: Long,
        specs: List<CameraSpec>,
        shots: List<ShotRecord>,
        videos: List<VideoRecord>,
        depths: List<DepthRecord>,
        segments: List<SegmentRecord>,
        imuSamples: Long,
        envSamples: Long,
        imuDropped: Long,
        imuRawFile: File,
        envRawFile: File,
        planesFile: File?,
        settings: SettingsState,
        waitForPendingWrites: suspend (onProgress: (Int, Int) -> Unit) -> Unit,
    ): SessionSummary =
        withContext(Dispatchers.IO) {
            val part = File(root, "parale_$sessionId.zip.part")
            active += workDir.path
            try {
                val stateFile = File(workDir, "state.json")
                val arCoreUsed = depths.isNotEmpty() || runCatching { JSONObject(stateFile.readText()).optBoolean("ar_core_used") }.getOrDefault(false)
                synchronized(stateLock) {
                    writeAtomic(stateFile, stateJson(Snapshot(workDir, sessionId, createdMs, startNs, specs, shots, videos, depths, segments, arCoreUsed)).toString())
                    sealed += workDir.path
                }

                mutableFinish.value = FinishProgress(FinishStage.COMPRESSING_RAW, detail = "Compressing RAW")
                waitForPendingWrites { done, total ->
                    mutableFinish.value =
                        FinishProgress(
                            stage = FinishStage.COMPRESSING_RAW,
                            fraction = if (total > 0) done.toFloat() / total else 1f,
                            current = done,
                            total = total,
                            detail = "Compressing RAW ($done / $total)",
                        )
                }

                val previews = previewFiles(workDir, shots, videos)
                val sheetSources = spread(previews, 64)
                val thumbSources = spread(previews, 4)
                val steps = 3 + videos.size + sheetSources.size + thumbSources.size
                var step = 0
                val advance = { detail: String ->
                    step++
                    mutableFinish.value = FinishProgress(FinishStage.WRITING_INDEX, step.toFloat() / steps, step, steps, detail = detail)
                }
                mutableFinish.value = FinishProgress(FinishStage.WRITING_INDEX, total = steps, detail = "Compressing sensor data")

                val imu = gzip(imuRawFile).also { advance("Compressing sensor data") }
                val env = gzip(envRawFile).also { advance("Compressing sensor data") }
                val packedVideos =
                    videos.sortedBy { it.startNs }.map { v ->
                        val frames = gzip(resolve(workDir, v.framesMetaPath))?.let { rel(workDir, it.path) } ?: v.framesMetaPath
                        advance("Compressing frame data")
                        v.copy(framesMetaPath = frames)
                    }
                val overview = buildOverview(workDir, sheetSources) { advance("Building overview") }
                val thumbs = writeThumbs(sessionId, thumbSources) { advance("Saving thumbnails") }
                val manifest = File(workDir, "manifest.json")
                val manifestJson =
                    JSONObject()
                        .put("schema_version", "1.0")
                        .put("app", "parale")
                        .put("app_version", BuildConfig.VERSION_NAME)
                        .put("session_id", sessionId)
                        .put("created_epoch_ms", createdMs)
                        .put("duration_ms", (endNs - startNs).coerceAtLeast(0) / 1_000_000)
                        .put("start_ns", startNs)
                        .put("end_ns", endNs)
                        .put("clock_domain", "CLOCK_BOOTTIME_NS")
                        .put("device", deviceJson())
                        .put("capture_settings", settingsJson(settings))
                        .put(
                            "telemetry",
                            JSONObject()
                                .put("imu_file", imu?.name ?: JSONObject.NULL)
                                .put("env_file", env?.name ?: JSONObject.NULL)
                                .put("compression", if (imu?.name?.endsWith(".gz") != false) "gzip" else "none")
                                .put("imu_record_format", "<q6f")
                                .put("imu_record_bytes", 32)
                                .put("imu_fields", JSONArray(listOf("t_ns", "ax_mps2", "ay_mps2", "az_mps2", "gx_rads", "gy_rads", "gz_rads")))
                                .put("env_record_format", "<qB3x3f")
                                .put("env_record_bytes", 24)
                                .put("env_kinds", JSONObject().put("1", "mag_ut").put("2", "pressure_hpa"))
                                .put("imu_samples", imuSamples)
                                .put("env_samples", envSamples)
                                .put("dropped_samples", imuDropped),
                        ).put("video_frames_record_format", "<3qfi")
                        .put("video_frames_record_bytes", 32)
                        .put("video_frames_fields", JSONArray(listOf("t_ns", "exposure_ns", "rolling_shutter_ns", "focus_diopters", "iso")))
                        .put("camera_intrinsics_fields", JSONArray(listOf("fx", "fy", "cx", "cy", "s")))
                        .put("camera_distortion_fields", JSONArray(listOf("k1", "k2", "k3", "p1", "p2")))
                        .put("overview", overview?.name ?: JSONObject.NULL)
                        .put("cameras", specs.json(::cameraJson))
                        .put("segments", segments.sortedBy { it.index }.json(::segmentJson))
                        .put("shots", shots.sortedBy { it.timestampNs }.json { shotJson(it, workDir) })
                        .put("videos", packedVideos.json { videoJson(it, workDir) })
                        .put(
                            "counts",
                            JSONObject().put("photos", shots.size).put("videos", videos.size).put("depth_frames", depths.size),
                        )
                if (depths.isNotEmpty()) {
                    manifestJson.put(
                        "depth",
                        JSONObject()
                            .put("count", depths.size)
                            .put("planes_file", planesFile?.takeIf { it.isFile }?.let { rel(workDir, it.path) } ?: JSONObject.NULL)
                            .put("intrinsics_fields", JSONArray(listOf("fx", "fy", "cx", "cy")))
                            .put("pose_fields", JSONArray(listOf("tx", "ty", "tz", "qx", "qy", "qz", "qw")))
                            .put("frames", depths.sortedBy { it.timestampNs }.json { depthJson(it, workDir) }),
                    )
                }
                writeAtomic(manifest, manifestJson.toString(2))
                advance("Writing index")

                val first = listOfNotNull(manifest, overview, imu, env)
                val rest =
                    workDir
                        .walk()
                        .filter { it.isFile && it !in first && it.name != "state.json" && !it.name.endsWith(".tmp") }
                        .sortedBy { it.path }
                        .toList()
                val names = first.map { it.name } + rest.map { it.relativeTo(workDir).invariantSeparatorsPath }
                val sources = (first + rest).map { it.path }
                mutableFinish.value = FinishProgress(FinishStage.PACKING_ARCHIVE, detail = "Packing archive")
                part.delete()
                val callback =
                    object : ZipProgressCallback {
                        override fun onProgress(
                            entryIndex: Int,
                            totalEntries: Int,
                            bytesWritten: Long,
                            totalBytes: Long,
                        ) {
                            mutableFinish.value =
                                FinishProgress(
                                    stage = FinishStage.PACKING_ARCHIVE,
                                    fraction = if (totalBytes > 0) bytesWritten.toFloat() / totalBytes else 0f,
                                    current = entryIndex,
                                    total = totalEntries,
                                    bytesDone = bytesWritten,
                                    bytesTotal = totalBytes,
                                    detail = "Packing archive (${bytesWritten / 1_048_576} / ${totalBytes / 1_048_576} MB)",
                                )
                        }
                    }
                if (NativeBridge.packStoreZip(names.toTypedArray(), sources.toTypedArray(), part.path, callback) < 0) throw IOException("Couldn't pack the archive")

                val zip = File(root, "parale_$sessionId.zip")
                val summary =
                    SessionSummary(
                        id = sessionId,
                        createdEpochMs = createdMs,
                        durationMs = (endNs - startNs).coerceAtLeast(0) / 1_000_000,
                        photoCount = shots.size,
                        videoCount = videos.size,
                        depthCount = depths.size,
                        sizeBytes = part.length(),
                        zipPath = zip.path,
                        workDirPath = workDir.path,
                        thumbnailPaths = thumbs,
                        incomplete = false,
                        exportedUri = null,
                        arCoreUsed = arCoreUsed,
                    )
                writeAtomic(metaFile(sessionId), metaJson(summary).toString())
                if (!part.renameTo(zip)) throw IOException("Couldn't save the archive")
                workDir.deleteRecursively()
                active -= workDir.path
                sealed -= workDir.path
                refresh()
                mutableFinish.value = FinishProgress(FinishStage.DONE, fraction = 1f, detail = "Done", outputSession = summary)
                summary
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                part.delete()
                active -= workDir.path
                sealed -= workDir.path
                mutableFinish.value = FinishProgress(FinishStage.ERROR, detail = "Couldn't finish the scan. It is saved and you can recover it.")
                refresh()
                throw e
            }
        }

    suspend fun recoverIncompleteSession(
        summary: SessionSummary,
        settings: SettingsState,
    ): SessionSummary {
        val dir = File(summary.workDirPath)
        val s = withContext(Dispatchers.IO) { parseState(dir) }
        val imu = File(dir, "imu.bin")
        val env = File(dir, "env.bin")
        return finishSession(
            workDir = dir,
            sessionId = s.sessionId,
            createdMs = s.createdMs,
            startNs = s.startNs,
            endNs = lastNs(s),
            specs = s.specs,
            shots = s.shots,
            videos = s.videos,
            depths = s.depths,
            segments = s.segments,
            imuSamples = imu.length() / 32,
            envSamples = env.length() / 24,
            imuDropped = 0,
            imuRawFile = imu,
            envRawFile = env,
            planesFile = dir.walk().firstOrNull { it.isFile && it.name.startsWith("planes") },
            settings = settings,
            waitForPendingWrites = {},
        )
    }

    fun discardWorkDir(workDir: File) {
        synchronized(stateLock) { sealed += workDir.path }
        active -= workDir.path
        scope.launch {
            workDir.deleteRecursively()
            sealed -= workDir.path
            refresh()
        }
    }

    fun deleteSession(summary: SessionSummary) {
        synchronized(stateLock) { sealed += summary.workDirPath }
        scope.launch {
            summary.zipPath?.let { File(it).delete() }
            File(root, "parale_${summary.id}.zip").delete()
            metaFile(summary.id).delete()
            File(summary.workDirPath).deleteRecursively()
            File(thumbsRoot, summary.id).deleteRecursively()
            sealed -= summary.workDirPath
            refresh()
        }
    }

    fun markExported(
        sessionId: String,
        uri: String,
    ) {
        scope.launch {
            val meta = metaFile(sessionId)
            if (meta.isFile) runCatching { writeAtomic(meta, JSONObject(meta.readText()).put("exported_uri", uri).toString()) }
            refresh()
        }
    }

    fun resetFinishProgress() {
        mutableFinish.value = FinishProgress()
    }

    private suspend fun refresh() {
        refreshLock.withLock { mutableSessions.value = scan() }
    }

    private fun scan(): List<SessionSummary> {
        val files = root.listFiles().orEmpty()
        val done =
            files
                .filter { it.name.endsWith(".meta.json") }
                .mapNotNull { runCatching { readMeta(it) }.getOrNull() }
                .filter { File(it.zipPath!!).isFile }
        val doneIds = done.map { it.id }.toSet()
        val partial =
            files
                .filter { it.isDirectory && it.name.startsWith("work_") && it.path !in active }
                .mapNotNull { dir ->
                    if (dir.name.removePrefix("work_") in doneIds) {
                        dir.deleteRecursively()
                        null
                    } else {
                        runCatching { readIncomplete(dir) }.getOrNull()
                    }
                }
        return (done + partial).sortedByDescending { it.createdEpochMs }
    }

    private fun readIncomplete(dir: File): SessionSummary {
        val s = parseState(dir)
        return SessionSummary(
            id = s.sessionId,
            createdEpochMs = s.createdMs,
            durationMs = (lastNs(s) - s.startNs).coerceAtLeast(0) / 1_000_000,
            photoCount = s.shots.size,
            videoCount = s.videos.size,
            depthCount = s.depths.size,
            sizeBytes = dir.walk().filter { it.isFile }.sumOf { it.length() },
            zipPath = null,
            workDirPath = dir.path,
            thumbnailPaths = spread(previewFiles(dir, s.shots, s.videos), 4).map { it.path },
            incomplete = true,
            exportedUri = null,
            arCoreUsed = s.arCoreUsed,
        )
    }

    private fun metaFile(id: String) = File(root, "parale_$id.meta.json")

    private fun metaJson(s: SessionSummary) =
        JSONObject()
            .put("id", s.id)
            .put("created_epoch_ms", s.createdEpochMs)
            .put("duration_ms", s.durationMs)
            .put("photo_count", s.photoCount)
            .put("video_count", s.videoCount)
            .put("depth_count", s.depthCount)
            .put("size_bytes", s.sizeBytes)
            .put("zip", File(s.zipPath!!).name)
            .put("thumbnails", JSONArray(s.thumbnailPaths.map { File(it).name }))
            .put("exported_uri", s.exportedUri ?: JSONObject.NULL)
            .put("ar_core_used", s.arCoreUsed)

    private fun readMeta(file: File): SessionSummary {
        val o = JSONObject(file.readText())
        val id = o.getString("id")
        val thumbs = o.getJSONArray("thumbnails")
        return SessionSummary(
            id = id,
            createdEpochMs = o.getLong("created_epoch_ms"),
            durationMs = o.getLong("duration_ms"),
            photoCount = o.getInt("photo_count"),
            videoCount = o.getInt("video_count"),
            depthCount = o.getInt("depth_count"),
            sizeBytes = o.getLong("size_bytes"),
            zipPath = File(root, o.getString("zip")).path,
            workDirPath = File(root, "work_$id").path,
            thumbnailPaths = List(thumbs.length()) { File(thumbsRoot, "$id/${thumbs.getString(it)}") }.filter { it.isFile }.map { it.path },
            incomplete = false,
            exportedUri = o.str("exported_uri"),
            arCoreUsed = o.optBoolean("ar_core_used"),
        )
    }

    private fun writeSnapshot(s: Snapshot) {
        synchronized(stateLock) {
            if (s.workDir.path in sealed || !s.workDir.isDirectory) return
            writeAtomic(File(s.workDir, "state.json"), stateJson(s).toString())
        }
    }

    private fun stateJson(s: Snapshot) =
        JSONObject()
            .put("session_id", s.sessionId)
            .put("created_epoch_ms", s.createdMs)
            .put("start_ns", s.startNs)
            .put("ar_core_used", s.arCoreUsed)
            .put("cameras", s.specs.json(::cameraJson))
            .put("shots", s.shots.json { shotJson(it, s.workDir) })
            .put("videos", s.videos.json { videoJson(it, s.workDir) })
            .put("depth_frames", s.depths.json { depthJson(it, s.workDir) })
            .put("segments", s.segments.json(::segmentJson))

    private fun parseState(dir: File): Snapshot {
        val o = JSONObject(File(dir, "state.json").readText())
        return Snapshot(
            workDir = dir,
            sessionId = o.getString("session_id"),
            createdMs = o.getLong("created_epoch_ms"),
            startNs = o.getLong("start_ns"),
            specs = o.getJSONArray("cameras").objects(::parseCamera),
            shots = o.getJSONArray("shots").objects(::parseShot),
            videos = o.getJSONArray("videos").objects(::parseVideo),
            depths = o.getJSONArray("depth_frames").objects(::parseDepth),
            segments = o.getJSONArray("segments").objects(::parseSegment),
            arCoreUsed = o.optBoolean("ar_core_used"),
        )
    }

    private fun lastNs(s: Snapshot) =
        maxOf(
            s.startNs,
            s.shots.maxOfOrNull { it.timestampNs } ?: 0,
            s.videos.maxOfOrNull { it.endNs } ?: 0,
            s.depths.maxOfOrNull { it.timestampNs } ?: 0,
            s.segments.maxOfOrNull { it.endNs } ?: 0,
        )

    private fun previewFiles(
        dir: File,
        shots: List<ShotRecord>,
        videos: List<VideoRecord>,
    ) = (shots.map { it.timestampNs to it.previewPath } + videos.map { it.startNs to it.previewPath })
        .sortedBy { it.first }
        .mapNotNull { (_, path) -> path?.let { resolve(dir, it) }?.takeIf { it.isFile } }

    private fun gzip(src: File): File? {
        val gz = File(src.path + ".gz")
        if (src.isFile) {
            if (NativeBridge.compressFileGzip(src.path, gz.path) >= 0) src.delete() else gz.delete()
        }
        return listOf(src, gz).firstOrNull { it.isFile }
    }

    private fun buildOverview(
        workDir: File,
        sources: List<File>,
        onTile: () -> Unit,
    ): File? {
        if (sources.isEmpty()) return null
        val tiles = ByteBuffer.allocateDirect(sources.size * TILE_W * TILE_H * 4)
        val tile = Bitmap.createBitmap(TILE_W, TILE_H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(tile)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dst = Rect(0, 0, TILE_W, TILE_H)
        var count = 0
        sources.forEach { file ->
            decode(file, TILE_W, TILE_H)?.let { bmp ->
                val scale = maxOf(TILE_W / bmp.width.toFloat(), TILE_H / bmp.height.toFloat())
                val cw = (TILE_W / scale).toInt()
                val ch = (TILE_H / scale).toInt()
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(bmp, Rect((bmp.width - cw) / 2, (bmp.height - ch) / 2, (bmp.width + cw) / 2, (bmp.height + ch) / 2), dst, paint)
                bmp.recycle()
                tile.copyPixelsToBuffer(tiles)
                count++
            }
            onTile()
        }
        tile.recycle()
        if (count == 0) return null
        tiles.rewind()
        val cols = minOf(8, ceil(sqrt(count.toDouble())).toInt())
        val rows = (count + cols - 1) / cols
        val out = ByteBuffer.allocateDirect(cols * TILE_W * rows * TILE_H * 4)
        if (!NativeBridge.buildContactSheetRgba(tiles, TILE_W, TILE_H, cols, rows, count, out)) return null
        out.rewind()
        val sheet = Bitmap.createBitmap(cols * TILE_W, rows * TILE_H, Bitmap.Config.ARGB_8888)
        sheet.copyPixelsFromBuffer(out)
        val file = File(workDir, "contact_sheet.webp")
        val tmp = File(workDir, "contact_sheet.webp.tmp")
        tmp.outputStream().use { sheet.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, it) }
        sheet.recycle()
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return file
    }

    private fun writeThumbs(
        id: String,
        sources: List<File>,
        onEach: () -> Unit,
    ): List<String> {
        val dir = File(thumbsRoot, id).apply { deleteRecursively() }
        dir.mkdirs()
        return sources.mapIndexedNotNull { i, src ->
            val out = File(dir, "$i.webp")
            val bmp = decode(src, THUMB_PX, THUMB_PX)
            onEach()
            bmp ?: return@mapIndexedNotNull null
            val scale = minOf(1f, THUMB_PX / maxOf(bmp.width, bmp.height).toFloat())
            val scaled = Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * scale).roundToInt()), maxOf(1, (bmp.height * scale).roundToInt()), true)
            out.outputStream().use { scaled.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it) }
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            out.path
        }
    }
}

private fun decode(
    file: File,
    w: Int,
    h: Int,
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
    return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
}

private fun <T> spread(
    items: List<T>,
    n: Int,
) = if (items.size <= n) items else List(n) { items[it * (items.size - 1) / (n - 1)] }

private fun writeAtomic(
    file: File,
    text: String,
) {
    val tmp = File(file.path + ".tmp")
    tmp.outputStream().use {
        it.write(text.toByteArray())
        it.fd.sync()
    }
    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

private fun resolve(
    dir: File,
    path: String,
) = File(path).let { if (it.isAbsolute) it else File(dir, path) }

private fun rel(
    dir: File,
    path: String,
) = File(path).let { if (it.isAbsolute) it.relativeToOrSelf(dir).invariantSeparatorsPath else path }

private fun deviceJson() =
    JSONObject()
        .put("manufacturer", Build.MANUFACTURER)
        .put("model", Build.MODEL)
        .put("device", Build.DEVICE)
        .put("soc", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        .put("android_sdk", Build.VERSION.SDK_INT)
        .put("android_release", Build.VERSION.RELEASE)

private fun settingsJson(s: SettingsState) =
    JSONObject()
        .put("photo_format", s.photoFormat.name)
        .put("max_resolution", s.maxResolution)
        .put("lossless_raw", s.losslessRaw)
        .put("video_resolution", s.videoRes.name)
        .put("video_fps", s.videoFps.name)
        .put("short_gop", s.shortGop)
        .put("preview_size", s.previewSize.name)
        .put("lock_exposure_on_sweep", s.lockExposureOnSweep)
        .put("imu_rate", s.imuRate.name)
        .put("record_mag", s.recordMag)
        .put("record_baro", s.recordBaro)
        .put("record_spectral", s.recordSpectral)
        .put("blur_gate", s.blurGate)
        .put("ar_core_enabled", s.arCoreEnabled)

private fun cameraJson(c: CameraSpec) =
    JSONObject()
        .put("id", c.id)
        .put("physical_id", c.physicalId)
        .put("label", c.label)
        .put("focal_length_mm", num(c.focalLengthMm))
        .put("aperture", num(c.aperture))
        .put("sensor_size_mm", floats(floatArrayOf(c.sensorWidthMm, c.sensorHeightMm)))
        .put("active_array_px", JSONArray().put(c.activeWidth).put(c.activeHeight))
        .put("intrinsics_px", floats(c.intrinsics5))
        .put("distortion_5", floats(c.distortion5))
        .put("distortion_calibrated", c.distortionCalibrated)
        .put("pose_translation_m", floats(c.poseTranslation3))
        .put("pose_rotation_xyzw", floats(c.poseRotation4))
        .put("min_focus_diopters", num(c.minFocusDiopters))
        .put("supports_raw", c.supportsRaw)
        .put("supports_10bit", c.supports10Bit)
        .put("timestamp_source", c.timestampSource)

private fun parseCamera(o: JSONObject): CameraSpec {
    val sensor = o.getJSONArray("sensor_size_mm").floats()
    val active = o.getJSONArray("active_array_px")
    return CameraSpec(
        id = o.getString("id"),
        physicalId = o.getString("physical_id"),
        label = o.getString("label"),
        focalLengthMm = o.float("focal_length_mm"),
        aperture = o.float("aperture"),
        sensorWidthMm = sensor[0],
        sensorHeightMm = sensor[1],
        activeWidth = active.getInt(0),
        activeHeight = active.getInt(1),
        intrinsics5 = o.getJSONArray("intrinsics_px").floats(),
        distortion5 = o.getJSONArray("distortion_5").floats(),
        distortionCalibrated = o.getBoolean("distortion_calibrated"),
        poseTranslation3 = o.getJSONArray("pose_translation_m").floats(),
        poseRotation4 = o.getJSONArray("pose_rotation_xyzw").floats(),
        minFocusDiopters = o.float("min_focus_diopters"),
        supportsRaw = o.getBoolean("supports_raw"),
        supports10Bit = o.getBoolean("supports_10bit"),
        timestampSource = o.getString("timestamp_source"),
    )
}

private fun shotJson(
    s: ShotRecord,
    dir: File,
) = JSONObject()
    .put("id", s.id)
    .put("format", s.format)
    .put("timestamp_ns", s.timestampNs)
    .put("camera_id", s.cameraId)
    .put("physical_id", s.physicalId)
    .put("raw_path", s.rawPath?.let { rel(dir, it) } ?: JSONObject.NULL)
    .put("preview_path", s.previewPath?.let { rel(dir, it) } ?: JSONObject.NULL)
    .put("heic_path", s.heicPath?.let { rel(dir, it) } ?: JSONObject.NULL)
    .put("width", s.width)
    .put("height", s.height)
    .put("bytes", s.bytes)
    .put("exposure_ns", s.exposureNs)
    .put("iso", s.iso)
    .put("focus_distance_diopters", num(s.focusDistanceDiopters))
    .put("focus_distance_m", if (s.focusDistanceDiopters > 0) num(1f / s.focusDistanceDiopters) else JSONObject.NULL)
    .put("rolling_shutter_skew_ns", s.rollingShutterSkewNs)
    .put("gravity_mps2", floats(s.gravity3))
    .put("blur_score", num(s.blurScore))
    .put("angular_vel_rad_s", num(s.angularVelRadS))
    .put("ambient_cct", num(s.ambientCct))
    .put("ois_samples_count", s.oisSamplesCount)

private fun parseShot(o: JSONObject) =
    ShotRecord(
        id = o.getString("id"),
        timestampNs = o.getLong("timestamp_ns"),
        cameraId = o.getString("camera_id"),
        physicalId = o.getString("physical_id"),
        format = o.getString("format"),
        rawPath = o.str("raw_path"),
        previewPath = o.str("preview_path"),
        heicPath = o.str("heic_path"),
        width = o.getInt("width"),
        height = o.getInt("height"),
        exposureNs = o.getLong("exposure_ns"),
        iso = o.getInt("iso"),
        focusDistanceDiopters = o.float("focus_distance_diopters"),
        rollingShutterSkewNs = o.getLong("rolling_shutter_skew_ns"),
        gravity3 = o.getJSONArray("gravity_mps2").floats(),
        blurScore = o.float("blur_score"),
        angularVelRadS = o.float("angular_vel_rad_s"),
        bytes = o.getLong("bytes"),
        ambientCct = o.float("ambient_cct"),
        oisSamplesCount = o.getInt("ois_samples_count"),
    )

private fun videoJson(
    v: VideoRecord,
    dir: File,
) = JSONObject()
    .put("id", v.id)
    .put("camera_id", v.cameraId)
    .put("physical_id", v.physicalId)
    .put("start_ns", v.startNs)
    .put("end_ns", v.endNs)
    .put("video_path", rel(dir, v.videoPath))
    .put("frames_path", rel(dir, v.framesMetaPath))
    .put("preview_path", v.previewPath?.let { rel(dir, it) } ?: JSONObject.NULL)
    .put("width", v.width)
    .put("height", v.height)
    .put("fps", v.fps)
    .put("bit_depth", v.bitDepth)
    .put("frame_count", v.frameCount)
    .put("bytes", v.bytes)

private fun parseVideo(o: JSONObject) =
    VideoRecord(
        id = o.getString("id"),
        startNs = o.getLong("start_ns"),
        endNs = o.getLong("end_ns"),
        cameraId = o.getString("camera_id"),
        physicalId = o.getString("physical_id"),
        videoPath = o.getString("video_path"),
        framesMetaPath = o.getString("frames_path"),
        previewPath = o.str("preview_path"),
        width = o.getInt("width"),
        height = o.getInt("height"),
        fps = o.getInt("fps"),
        bitDepth = o.getInt("bit_depth"),
        bytes = o.getLong("bytes"),
        frameCount = o.getInt("frame_count"),
    )

private fun depthJson(
    d: DepthRecord,
    dir: File,
) = JSONObject()
    .put("id", d.id)
    .put("timestamp_ns", d.timestampNs)
    .put("depth_path", rel(dir, d.depthPath))
    .put("confidence_path", rel(dir, d.confPath))
    .put("width", d.width)
    .put("height", d.height)
    .put("intrinsics_px", floats(d.intrinsics4))
    .put("pose", floats(d.pose7))
    .put("bytes", d.bytes)

private fun parseDepth(o: JSONObject) =
    DepthRecord(
        id = o.getString("id"),
        timestampNs = o.getLong("timestamp_ns"),
        depthPath = o.getString("depth_path"),
        confPath = o.getString("confidence_path"),
        width = o.getInt("width"),
        height = o.getInt("height"),
        intrinsics4 = o.getJSONArray("intrinsics_px").floats(),
        pose7 = o.getJSONArray("pose").floats(),
        bytes = o.getLong("bytes"),
    )

private fun segmentJson(s: SegmentRecord) =
    JSONObject()
        .put("index", s.index)
        .put("mode", s.mode)
        .put("start_ns", s.startNs)
        .put("end_ns", s.endNs)
        .put("camera_id", s.cameraId)

private fun parseSegment(o: JSONObject) =
    SegmentRecord(
        index = o.getInt("index"),
        mode = o.getString("mode"),
        startNs = o.getLong("start_ns"),
        endNs = o.getLong("end_ns"),
        cameraId = o.getString("camera_id"),
    )

private fun num(v: Float): Any = if (v.isFinite()) v.toString().toDouble() else JSONObject.NULL

private fun floats(values: FloatArray) = JSONArray().apply { values.forEach { put(num(it)) } }

private fun JSONArray.floats() = FloatArray(length()) { optDouble(it, Double.NaN).toFloat() }

private fun <T> JSONArray.objects(transform: (JSONObject) -> T) = List(length()) { transform(getJSONObject(it)) }

private fun <T> List<T>.json(transform: (T) -> JSONObject) = JSONArray().apply { forEach { put(transform(it)) } }

private fun JSONObject.str(key: String): String? = if (isNull(key)) null else getString(key)

private fun JSONObject.float(key: String) = optDouble(key, Double.NaN).toFloat()
