package us.z1x.parale.archive

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import androidx.core.graphics.createBitmap
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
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
import us.z1x.parale.core.FRAME_BYTES
import us.z1x.parale.core.FinishProgress
import us.z1x.parale.core.FinishStage
import us.z1x.parale.core.FrozenList
import us.z1x.parale.core.PreviewSize
import us.z1x.parale.core.SegmentRecord
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.SessionSummary
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoRecord
import us.z1x.parale.core.writeAtomic
import us.z1x.parale.core.writeVideoPreview
import us.z1x.parale.core.writeVideoStrip

private const val THUMB_PX = 320

private data class Preview(val id: String, val file: File)

class Snapshot(
    val files: SessionFiles,
    val createdMs: Long,
    val startNs: Long,
    val specs: List<CameraSpec>,
    val shots: List<ShotRecord>,
    val videos: List<VideoRecord>,
    val depths: List<DepthRecord>,
    val segments: List<SegmentRecord>,
    val arCoreUsed: Boolean,
    val captureSettings: JSONObject,
    val capabilities: JSONObject?,
)

class SessionStore(context: Context, private val scope: CoroutineScope) {
    private val root = File(context.filesDir, "sessions")
    private val lock = Mutex()
    private val snapshots = Channel<Snapshot>(Channel.CONFLATED)
    private var active: SessionFiles? = null
    private val mutableSessions = MutableStateFlow<List<SessionSummary>>(emptyList())
    val sessions = mutableSessions.asStateFlow()

    init {
        scope.launch(Dispatchers.IO) {
            lock.withLock { refresh() }
            for (snapshot in snapshots) {
                lock.withLock {
                    if (snapshot.files === active) runCatching { writeSnapshot(snapshot) }
                }
            }
        }
    }

    suspend fun createSession(): SessionFiles = withContext(Dispatchers.IO) {
        lock.withLock {
            check(active == null)
            root.mkdirs()
            val base = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            val files = generateSequence(1) { it + 1 }
                .map { SessionFiles(root, if (it == 1) base else "${base}_$it") }
                .first { !it.dir.exists() && !it.archive.exists() }
            if (!files.dir.mkdir()) throw IOException("Could not start the scan")
            active = files
            files
        }
    }

    fun persist(snapshot: Snapshot) {
        snapshots.trySend(snapshot)
    }

    suspend fun finishSession(
        snapshot: Snapshot,
        endNs: Long,
        imuSamples: Long,
        envSamples: Long,
        imuDropped: Long,
        progress: (FinishProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(active === snapshot.files)
            try {
                writeSnapshot(snapshot)
                pack(snapshot, endNs, imuSamples, envSamples, imuDropped, progress)
            } finally {
                active = null
                refresh()
            }
        }
    }

    private suspend fun pack(
        snapshot: Snapshot,
        endNs: Long,
        imuSamples: Long,
        envSamples: Long,
        imuDropped: Long,
        progress: (FinishProgress) -> Unit,
    ): Pair<SessionSummary, JSONObject?> = with(snapshot) {
        val workDir = files.dir
        val sessionId = files.id
        val part = File(files.archive.path + ".part")
        try {
            val size = PreviewSize.valueOf(captureSettings.getString("preview_size"))
            val maxPreviews = shots.size + videos.size
            var steps = 3 + videos.size + maxPreviews + minOf(4, maxPreviews)
            var step = 0
            val advance = { detail: String ->
                step++
                progress(FinishProgress(FinishStage.WRITING_INDEX, step.toFloat() / steps, detail = detail))
            }
            progress(FinishProgress(FinishStage.WRITING_INDEX, detail = "Compressing sensor data"))

            val entries = shots.sortedBy { it.timestampNs }.json { shotJson(it, workDir) }
            val (analysis, profile) = indexShots(entries)
            val tracks = gzip(files.tracks)
            val imu = gzip(files.imu).also { advance("Compressing sensor data") }
            val env = gzip(files.env).also { advance("Compressing sensor data") }
            val videoEntries = JSONArray()
            val packedVideos =
                videos.sortedBy { it.startNs }.map { v ->
                    val src = resolve(workDir, v.framesMetaPath)
                    val frames = if (src.extension == "gz") src else gzip(src)
                    val video = resolve(workDir, v.videoPath)
                    val preview = v.previewPath?.let { resolve(workDir, it) }?.takeIf { it.length() > 0 }
                        ?: writeVideoPreview(video, size.pixels, files.preview(v.id))
                    val packed = v.copy(framesMetaPath = frames?.path ?: v.framesMetaPath, previewPath = preview?.path)
                    val entry = videoJson(packed, workDir)
                    if (frames == null || !frames.isFile) entry.put("frames_path", JSONObject.NULL)
                    val strip = File(video.parentFile, "${v.id}.strip.webp")
                    if (size.pixels > 0 && v.endNs - v.startNs >= 2_000_000_000L && writeVideoStrip(video, strip)) {
                        entry.put("strip_path", rel(workDir, strip.path))
                    }
                    videoEntries.put(entry)
                    advance("Preparing videos")
                    packed
                }
            val previews = previewFiles(workDir, shots, packedVideos)
            val thumbSources = spread(previews, 4).map { it.file }
            steps = step + previews.size + thumbSources.size + 1
            val (overview, tiles) = buildOverview(workDir, previews) { advance("Building overview") }
            val thumbs = writeThumbs(files.thumbs, thumbSources) { advance("Saving thumbnails") }
            val manifest = File(workDir, "manifest.json")
            val manifestJson =
                JSONObject()
                    .put("schema_version", "1.2")
                    .put("app", "parale")
                    .put("app_version", BuildConfig.VERSION_NAME)
                    .put("session_id", sessionId)
                    .put("created_epoch_ms", createdMs)
                    .put("duration_ms", (endNs - startNs).coerceAtLeast(0) / 1_000_000)
                    .put("start_ns", startNs)
                    .put("end_ns", endNs)
                    .put("clock_domain", if (specs.all { it.timestampSource == "REALTIME" }) "CLOCK_BOOTTIME_NS" else "MIXED")
                    .put("device", deviceJson())
                    .put("capture_settings", captureSettings)
                    .put("capabilities", capabilities)
                    .put("analysis", analysis)
                    .put(
                        "telemetry",
                        JSONObject()
                            .put("imu_file", imu?.name ?: JSONObject.NULL)
                            .put("env_file", env?.name ?: JSONObject.NULL)
                            .put("compression", "gzip")
                            .put("imu_record_format", "<q6f")
                            .put("imu_record_bytes", NativeBridge.imuRecordBytes())
                            .put("imu_fields", JSONArray(listOf("t_ns", "ax_mps2", "ay_mps2", "az_mps2", "gx_rads", "gy_rads", "gz_rads")))
                            .put("env_record_format", "<qB3x3f")
                            .put("env_record_bytes", NativeBridge.envRecordBytes())
                            .put("env_kinds", JSONObject().put("1", "mag_ut").put("2", "pressure_hpa").put("3", "acceleration_mps2"))
                            .put("imu_samples", imuSamples)
                            .put("env_samples", envSamples)
                            .put("dropped_samples", imuDropped),
                    ).put("video_frames_record_format", "<3qfi")
                    .put("video_frames_record_bytes", FRAME_BYTES)
                    .put("video_frames_fields", JSONArray(listOf("t_ns", "exposure_ns", "rolling_shutter_ns", "focus_diopters", "iso")))
                    .put("camera_intrinsics_fields", JSONArray(listOf("fx", "fy", "cx", "cy", "s")))
                    .put("camera_distortion_fields", JSONArray(listOf("k1", "k2", "k3", "p1", "p2")))
                    .put("overview", overview?.name ?: JSONObject.NULL)
                    .put("overview_tiles", JSONArray(tiles))
                    .put("cameras", specs.json(::cameraJson))
                    .put("segments", segments.sortedBy { it.index }.json(::segmentJson))
                    .put("shots", entries)
                    .put("videos", videoEntries)
                    .put(
                        "counts",
                        JSONObject().put("photos", shots.size).put("videos", videos.size).put("depth_frames", depths.size),
                    )
            if (tracks != null) {
                manifestJson.put(
                    "tracking",
                    JSONObject()
                        .put("file", tracks.name)
                        .put("header", "<q6i31f")
                        .put("fields", JSONArray(listOf("t_ns", "group", "camera_index", "width", "height", "count", "keyframe", "sharpness", "dark", "clipped", "motion_px", "tiles[27]")))
                        .put("points", "count × <3f (id, x_px, y_px)"),
                )
            }
            if (depths.isNotEmpty()) {
                manifestJson.put(
                    "depth",
                    JSONObject()
                        .put("count", depths.size)
                        .put("planes_file", files.planes.takeIf { it.isFile }?.let { rel(workDir, it.path) } ?: JSONObject.NULL)
                        .put("intrinsics_fields", JSONArray(listOf("fx", "fy", "cx", "cy")))
                        .put("pose_fields", JSONArray(listOf("tx", "ty", "tz", "qx", "qy", "qz", "qw")))
                        .put("frames", depths.sortedBy { it.timestampNs }.json { depthJson(it, workDir) }),
                )
            }
            val guide = File(workDir, "AGENTS.md")
            writeAtomic(guide, archiveGuide(manifestJson))
            writeAtomic(manifest, manifestJson.toString(2))
            advance("Writing index")

            val first = listOfNotNull(guide, manifest, overview, imu, env)
            val rest =
                workDir
                    .walk()
                    .filter { it.isFile && it !in first && it != files.state && !it.name.endsWith(".tmp") }
                    .filterNot { it.extension == "gz" && it.length() < 20 && it.parentFile == workDir }
                    .sortedBy { it.path }
                    .toList()
            val names = first.map { it.name } + rest.map { it.relativeTo(workDir).invariantSeparatorsPath }
            val sources = (first + rest).map { it.path }
            progress(FinishProgress(FinishStage.PACKING_ARCHIVE, detail = "Packing archive"))
            part.delete()
            val callback =
                object : ZipProgressCallback {
                    override fun onProgress(
                        entryIndex: Int,
                        totalEntries: Int,
                        bytesWritten: Long,
                        totalBytes: Long,
                    ) {
                        progress(
                            FinishProgress(
                                stage = FinishStage.PACKING_ARCHIVE,
                                fraction = if (totalBytes > 0) bytesWritten.toFloat() / totalBytes else 0f,
                                detail = "Packing archive (${bytesWritten / 1_048_576} / ${totalBytes / 1_048_576} MB)",
                            ),
                        )
                    }
                }
            if (NativeBridge.packStoreZip(names.toTypedArray(), sources.toTypedArray(), part.path, callback) < 0) throw IOException("Couldn't pack the archive")

            val zip = files.archive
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
                    thumbnailPaths = FrozenList(thumbs),
                    exportedUri = null,
                    arCoreUsed = arCoreUsed,
                )
            writeAtomic(files.meta, metaJson(summary).toString())
            if (!part.renameTo(zip)) throw IOException("Couldn't save the archive")
            workDir.deleteRecursively()
            summary to profile
        } finally {
            part.delete()
        }
    }

    suspend fun recover(summary: SessionSummary, settings: SettingsState, progress: (FinishProgress) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            val files = SessionFiles(root, summary.id)
            if (files.archive.exists() || files.dir == active?.dir) return@withLock
            val s = parseState(files, settings)
            pack(s, lastNs(s), samples(files.imu, NativeBridge.imuRecordBytes()), samples(files.env, NativeBridge.envRecordBytes()), 0, progress)
            refresh()
        }
    }

    private fun samples(file: File, bytes: Int): Long {
        if (file.isFile) return file.length() / bytes
        val gz = File(file.path + ".gz")
        if (!gz.isFile) return 0
        return RandomAccessFile(gz, "r").use {
            if (it.length() < 20) return 0
            it.seek(it.length() - 4)
            (Integer.reverseBytes(it.readInt()).toLong() and 0xffffffffL) / bytes
        }
    }

    suspend fun closeSession(snapshot: Snapshot, discard: Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            check(active === snapshot.files)
            try {
                if (discard) snapshot.files.dir.deleteRecursively() else writeSnapshot(snapshot)
            } finally {
                active = null
                refresh()
            }
        }
    }

    fun deleteSession(summary: SessionSummary) {
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                val files = SessionFiles(root, summary.id)
                if (files.dir != active?.dir && files.archive.exists() != summary.incomplete) {
                    remove(files)
                    refresh()
                }
            }
        }
    }

    private fun remove(files: SessionFiles) {
        files.archive.delete()
        files.meta.delete()
        files.dir.deleteRecursively()
        files.thumbs.deleteRecursively()
    }

    fun export(summary: SessionSummary, settings: SettingsState, exporter: Exporter) {
        if (!exporter.begin()) return
        scope.launch(Dispatchers.IO) {
            lock.withLock {
                val files = SessionFiles(root, summary.id)
                val uri = exporter.write(files.archive, settings.exportTreeUri) ?: return@withLock
                if (settings.keepLocalAfterExport) {
                    runCatching { writeAtomic(files.meta, metaJson(summary.copy(exportedUri = uri)).toString()) }
                } else {
                    remove(files)
                }
                refresh()
            }
        }
    }

    private fun refresh() {
        mutableSessions.value = scan()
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
                .filter { it.isDirectory && it.name.startsWith("work_") && it != active?.dir }
                .mapNotNull { dir ->
                    val session = SessionFiles(root, dir.name.removePrefix("work_"))
                    when {
                        session.id in doneIds -> null

                        session.state.isFile -> runCatching { readIncomplete(session) }.getOrNull()

                        else -> {
                            if (dir.walkBottomUp().none { it.isFile && (it.length() > 0 || it.name !in setOf("imu.bin", "env.bin")) }) {
                                dir.deleteRecursively()
                            }
                            null
                        }
                    }
                }
        return (done + partial).sortedByDescending { it.createdEpochMs }
    }

    private fun readIncomplete(files: SessionFiles): SessionSummary {
        val dir = files.dir
        val s = parseState(files)
        return SessionSummary(
            id = files.id,
            createdEpochMs = s.createdMs,
            durationMs = (lastNs(s) - s.startNs).coerceAtLeast(0) / 1_000_000,
            photoCount = s.shots.size,
            videoCount = s.videos.size,
            depthCount = s.depths.size,
            sizeBytes = dir.walk().filter { it.isFile }.sumOf { it.length() },
            zipPath = null,
            thumbnailPaths = FrozenList(spread(previewFiles(dir, s.shots, s.videos), 4).map { it.file.path }),
            exportedUri = null,
            arCoreUsed = s.arCoreUsed,
        )
    }

    private fun metaJson(s: SessionSummary) = JSONObject()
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
        val files = SessionFiles(root, id)
        return SessionSummary(
            id = id,
            createdEpochMs = o.getLong("created_epoch_ms"),
            durationMs = o.getLong("duration_ms"),
            photoCount = o.getInt("photo_count"),
            videoCount = o.getInt("video_count"),
            depthCount = o.getInt("depth_count"),
            sizeBytes = o.getLong("size_bytes"),
            zipPath = File(root, o.getString("zip")).path,
            thumbnailPaths = FrozenList(List(thumbs.length()) { File(files.thumbs, thumbs.getString(it)) }.filter { it.isFile }.map { it.path }),
            exportedUri = o.str("exported_uri"),
            arCoreUsed = o.optBoolean("ar_core_used"),
        )
    }

    private fun writeSnapshot(s: Snapshot) = writeAtomic(s.files.state, stateJson(s).toString())

    private fun stateJson(s: Snapshot) = JSONObject()
        .put("session_id", s.files.id)
        .put("created_epoch_ms", s.createdMs)
        .put("start_ns", s.startNs)
        .put("ar_core_used", s.arCoreUsed)
        .put("capture_settings", s.captureSettings)
        .put("capabilities", s.capabilities)
        .put("cameras", s.specs.json(::cameraJson))
        .put("shots", s.shots.json { shotJson(it, s.files.dir) })
        .put("videos", s.videos.json { videoJson(it, s.files.dir) })
        .put("depth_frames", s.depths.json { depthJson(it, s.files.dir) })
        .put("segments", s.segments.json(::segmentJson))

    private fun parseState(files: SessionFiles, fallback: SettingsState = SettingsState()): Snapshot {
        val o = JSONObject(files.state.readText())
        check(o.getString("session_id") == files.id)
        return Snapshot(
            files = files,
            createdMs = o.getLong("created_epoch_ms"),
            startNs = o.getLong("start_ns"),
            specs = o.getJSONArray("cameras").objects(::parseCamera),
            shots = o.getJSONArray("shots").objects(::parseShot),
            videos = o.getJSONArray("videos").objects(::parseVideo),
            depths = o.getJSONArray("depth_frames").objects(::parseDepth),
            segments = o.getJSONArray("segments").objects(::parseSegment),
            arCoreUsed = o.optBoolean("ar_core_used"),
            captureSettings = o.optJSONObject("capture_settings") ?: settingsJson(fallback),
            capabilities = o.optJSONObject("capabilities"),
        )
    }

    private fun lastNs(s: Snapshot) = maxOf(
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
    ) = (shots.map { Triple(it.timestampNs, it.id, it.previewPath) } + videos.map { Triple(it.startNs, it.id, it.previewPath) })
        .sortedBy { it.first }
        .mapNotNull { (_, id, path) -> path?.let { resolve(dir, it) }?.takeIf { it.isFile }?.let { Preview(id, it) } }

    private fun gzip(src: File): File? {
        val gz = File(src.path + ".gz")
        if (!src.isFile) return gz.takeIf { it.isFile && it.length() >= 20 }
        val tmp = File(gz.path + ".tmp")
        try {
            if (NativeBridge.compressFileGzip(src.path, tmp.path) < 0) throw IOException("Could not compress ${src.name}")
            Files.move(tmp.toPath(), gz.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (!src.delete()) throw IOException("Could not finalize ${src.name}")
        } finally {
            tmp.delete()
        }
        return gz
    }

    private suspend fun buildOverview(
        workDir: File,
        sources: List<Preview>,
        onTile: () -> Unit,
    ): Pair<File?, List<String>> {
        val file = File(workDir, "contact_sheet.webp")
        file.delete()
        if (sources.isEmpty()) return null to emptyList()
        val cols = ceil(sqrt(sources.size.toDouble())).toInt()
        val rows = (sources.size + cols - 1) / cols
        val w = when {
            cols <= 10 -> 256
            cols <= 15 -> 192
            else -> minOf(128, 2880 / cols / 4 * 4).coerceAtLeast(36)
        }
        val h = w * 3 / 4
        if (cols * w > 4096) throw IOException("Too many previews for one overview")
        val ids = mutableListOf<String>()
        val sheet = createBitmap(cols * w, rows * h, Bitmap.Config.ARGB_8888)
        sheet.useBitmap { image ->
            val canvas = Canvas(image)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            coroutineScope {
                sources.chunked(4).forEach { group ->
                    val images = group.map { preview -> async(Dispatchers.Default) { decode(preview.file, w, h) } }
                    images.forEachIndexed { index, result ->
                        result.await()?.useBitmap { bmp ->
                            val x = ids.size % cols * w
                            val y = ids.size / cols * h
                            val scale = maxOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                            val cw = (w / scale).roundToInt().coerceIn(1, bmp.width)
                            val ch = (h / scale).roundToInt().coerceIn(1, bmp.height)
                            val left = (bmp.width - cw) / 2
                            val top = (bmp.height - ch) / 2
                            canvas.drawBitmap(bmp, Rect(left, top, left + cw, top + ch), Rect(x, y, x + w, y + h), paint)
                            ids += group[index].id
                        }
                        onTile()
                    }
                }
            }
            if (ids.isEmpty()) return null to emptyList()
            val pixels = ByteBuffer.allocateDirect(image.byteCount)
            image.copyPixelsToBuffer(pixels)
            pixels.rewind()
            check(NativeBridge.buildContactSheetRgba(pixels, w, h, cols, rows, ids.toTypedArray())) { "Could not label the overview" }
            image.copyPixelsFromBuffer(pixels)
            val tmp = File(file.path + ".tmp")
            tmp.outputStream().use { check(image.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, it)) }
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        return file to ids
    }

    private fun writeThumbs(
        dir: File,
        sources: List<File>,
        onEach: () -> Unit,
    ): List<String> {
        dir.deleteRecursively()
        dir.mkdirs()
        return sources.mapIndexedNotNull { i, src ->
            val out = File(dir, "$i.webp")
            val bmp = decode(src)
            onEach()
            bmp ?: return@mapIndexedNotNull null
            bmp.useBitmap { image ->
                out.outputStream().use { check(image.compress(Bitmap.CompressFormat.WEBP_LOSSY, 80, it)) }
            }
            out.path
        }
    }
}

private inline fun Bitmap.useBitmap(block: (Bitmap) -> Unit) {
    try {
        block(this)
    } finally {
        recycle()
    }
}

private fun decode(file: File, tileWidth: Int = 0, tileHeight: Int = 0): Bitmap? = try {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val w = info.size.width
        val h = info.size.height
        val scale = if (tileWidth > 0) maxOf(tileWidth.toFloat() / w, tileHeight.toFloat() / h) else THUMB_PX.toFloat() / maxOf(w, h)
        if (scale < 1f) decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
} catch (_: IOException) {
    null
}

private fun <T> spread(
    items: List<T>,
    n: Int,
) = if (items.size <= n) items else List(n) { items[it * (items.size - 1) / (n - 1)] }

private fun resolve(
    dir: File,
    path: String,
) = File(path).let { if (it.isAbsolute) it else File(dir, path) }

private fun rel(
    dir: File,
    path: String,
) = File(path).let { if (it.isAbsolute) it.relativeToOrSelf(dir).invariantSeparatorsPath else path }

private fun deviceJson() = JSONObject()
    .put("manufacturer", Build.MANUFACTURER)
    .put("model", Build.MODEL)
    .put("device", Build.DEVICE)
    .put("soc", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
    .put("android_sdk", Build.VERSION.SDK_INT)
    .put("android_release", Build.VERSION.RELEASE)

internal fun settingsJson(s: SettingsState) = JSONObject()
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
    .put("marker_size_mm", s.markerSizeMm.toDouble())

private fun cameraJson(c: CameraSpec) = JSONObject()
    .put("id", c.id)
    .put("physical_id", c.physicalId)
    .put("label", c.label)
    .put("focal_length_mm", num(c.focalLengthMm))
    .put("aperture", num(c.aperture))
    .put("sensor_size_mm", floats(floatArrayOf(c.sensorWidthMm, c.sensorHeightMm)))
    .put("active_array_px", JSONArray().put(c.activeWidth).put(c.activeHeight))
    .put("intrinsics_px", floats(c.intrinsics5))
    .put("intrinsics_source", c.intrinsicsSource)
    .put("lens_pose_reference", c.poseReference ?: JSONObject.NULL)
    .put("distortion_5", floats(c.distortion5))
    .put("distortion_calibrated", c.distortionCalibrated)
    .put("pose_translation_m", floats(c.poseTranslation3))
    .put("pose_rotation_xyzw", floats(c.poseRotation4))
    .put("min_focus_diopters", num(c.minFocusDiopters))
    .put("supports_raw", c.supportsRaw)
    .put("supports_10bit", c.supports10Bit)
    .put("supports_heic", c.supportsHeic)
    .put("supports_yuv", c.supportsYuv)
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
        intrinsicsSource = o.optString("intrinsics_source", "unknown"),
        poseReference = if (o.isNull("lens_pose_reference")) null else o.getInt("lens_pose_reference"),
        distortion5 = o.getJSONArray("distortion_5").floats(),
        distortionCalibrated = o.getBoolean("distortion_calibrated"),
        poseTranslation3 = o.getJSONArray("pose_translation_m").floats(),
        poseRotation4 = o.getJSONArray("pose_rotation_xyzw").floats(),
        minFocusDiopters = o.float("min_focus_diopters"),
        supportsRaw = o.getBoolean("supports_raw"),
        supports10Bit = o.getBoolean("supports_10bit"),
        supportsHeic = if (o.isNull("supports_heic")) null else o.getBoolean("supports_heic"),
        supportsYuv = if (o.isNull("supports_yuv")) null else o.getBoolean("supports_yuv"),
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

private fun parseShot(o: JSONObject) = ShotRecord(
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
    .put("mime", v.mime)
    .put("orientation_deg", v.orientationDeg ?: JSONObject.NULL)
    .put("frame_count", v.frameCount)
    .put("unmatched_frames", v.unmatchedFrames ?: JSONObject.NULL)
    .put("bytes", v.bytes)

private fun parseVideo(o: JSONObject) = VideoRecord(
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
    mime = o.str("mime"),
    orientationDeg = if (o.isNull("orientation_deg")) null else o.getInt("orientation_deg"),
    bytes = o.getLong("bytes"),
    frameCount = o.getInt("frame_count"),
    unmatchedFrames = if (o.isNull("unmatched_frames")) null else o.getInt("unmatched_frames"),
)

private fun depthJson(
    d: DepthRecord,
    dir: File,
) = JSONObject()
    .put("id", d.id)
    .put("timestamp_ns", d.timestampNs)
    .put("depth_path", rel(dir, d.depthPath))
    .put("color_path", d.colorPath?.let { rel(dir, it) } ?: JSONObject.NULL)
    .put("frame_timestamp_ns", d.frameTimestampNs)
    .put("camera_timestamp_ns", d.cameraTimestampNs.takeIf { it > 0L } ?: JSONObject.NULL)
    .put("pass_id", d.passId)
    .put("confidence_path", rel(dir, d.confPath))
    .put("width", d.width)
    .put("height", d.height)
    .put("intrinsics_px", floats(d.intrinsics4))
    .put("pose", floats(d.pose7))
    .put("bytes", d.bytes)

private fun parseDepth(o: JSONObject) = DepthRecord(
    id = o.getString("id"),
    timestampNs = o.getLong("timestamp_ns"),
    depthPath = o.getString("depth_path"),
    colorPath = o.str("color_path"),
    frameTimestampNs = o.optLong("frame_timestamp_ns", o.getLong("timestamp_ns")),
    cameraTimestampNs = o.optLong("camera_timestamp_ns"),
    passId = o.optInt("pass_id"),
    confPath = o.getString("confidence_path"),
    width = o.getInt("width"),
    height = o.getInt("height"),
    intrinsics4 = o.getJSONArray("intrinsics_px").floats(),
    pose7 = o.getJSONArray("pose").floats(),
    bytes = o.getLong("bytes"),
)

private fun segmentJson(s: SegmentRecord) = JSONObject()
    .put("index", s.index)
    .put("mode", s.mode)
    .put("start_ns", s.startNs)
    .put("end_ns", s.endNs)
    .put("camera_id", s.cameraId)

private fun parseSegment(o: JSONObject) = SegmentRecord(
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
