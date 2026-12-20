package us.z1x.parale.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.CameraSpec
import us.z1x.parale.core.LensOption
import us.z1x.parale.core.PhotoFormat
import us.z1x.parale.core.PreviewSize
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoFps
import us.z1x.parale.core.VideoRecord
import us.z1x.parale.core.VideoResolution
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class CameraEngine(
    private val context: Context,
) {
    private class Lens(
        val option: LensOption,
        val spec: CameraSpec,
    )

    private data class Plan(
        val yuv: Boolean,
        val raw: Int?,
        val still: Int?,
        val hdr: Boolean,
    )

    private class RawPart(
        val buffer: ByteBuffer,
        val width: Int,
        val height: Int,
        val rowStride: Int,
        val format: Int,
    )

    private class StillPart(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val format: Int,
    )

    private class Orphan(
        val at: Long,
        val parts: MutableList<Any> = mutableListOf(),
    )

    private class Shot(
        val dir: File,
        val index: Int,
        val settings: SettingsState,
        val gravity: FloatArray,
        val angularVel: Float,
        val cct: Float,
        val onQueued: () -> Unit,
        val onSaved: (ShotRecord) -> Unit,
        val onError: (String) -> Unit,
    ) {
        var timestamp = 0L
        var fired = false
        var done = false
        var wantRaw = false
        var wantStill = false
        var keepStill = false
        var rawSurface: Surface? = null
        var stillSurface: Surface? = null
        var cameraId = ""
        var physicalId = ""
        var orientation = 0
        var result: TotalCaptureResult? = null
        var raw: RawPart? = null
        var still: StillPart? = null
    }

    private class Recording(
        val name: String,
        val file: File,
        val framesFile: File,
        val previewFile: File,
        val codec: MediaCodec,
        val muxer: MediaMuxer,
        val input: Surface,
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitDepth: Int,
        val fpsRange: Range<Int>,
        val cameraId: String,
        var physicalId: String,
        val onStarted: (Long) -> Unit,
        val onError: (String) -> Unit,
    ) {
        val frames = BufferedOutputStream(FileOutputStream(framesFile), 1 shl 16)
        val entry: ByteBuffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val written = AtomicLong()
        val ended = AtomicBoolean()
        var snapshot: ImageReader? = null
        var track = -1
        var frameCount = 0
        var startNs = 0L
        var endNs = 0L
        var stopping = false
        var closed = false
        var cancel = false
        var onFinished: ((VideoRecord?) -> Unit)? = null

        fun release() {
            runCatching { codec.release() }
            runCatching { muxer.release() }
            input.release()
            snapshot?.close()
            runCatching { frames.close() }
            file.delete()
            framesFile.delete()
        }
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val handler = Handler(HandlerThread("parale-camera").apply { start() }.looper)
    private val cameraExecutor = Executor { handler.post(it) }
    private val ioHandler = Handler(HandlerThread("parale-camera-io").apply { start() }.looper)
    private val analysisHandler = Handler(HandlerThread("parale-analysis").apply { start() }.looper)
    private val encoderHandler = Handler(HandlerThread("parale-encoder").apply { start() }.looper)
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    private val charsCache = ConcurrentHashMap<String, CameraCharacteristics>()
    private val sharpness = ArrayDeque<Pair<Long, Float>>()
    private val focusToken = Any()

    private val specsFlow = MutableStateFlow<List<CameraSpec>>(emptyList())
    private val lensesFlow = MutableStateFlow<List<LensOption>>(emptyList())
    private val openFlow = MutableStateFlow(false)
    private val recordingFlow = MutableStateFlow(false)
    private val activeFlow = MutableStateFlow(0)
    private val lockedFlow = MutableStateFlow(false)
    private val liveBytesFlow = MutableStateFlow(0L)
    private val pendingFlow = MutableStateFlow(0)
    private val previewSizeFlow = MutableStateFlow(Size(1440, 1080))

    val specs: StateFlow<List<CameraSpec>> = specsFlow.asStateFlow()
    val lenses: StateFlow<List<LensOption>> = lensesFlow.asStateFlow()
    val isOpen: StateFlow<Boolean> = openFlow.asStateFlow()
    val isRecordingVideo: StateFlow<Boolean> = recordingFlow.asStateFlow()
    val activeLensIndex: StateFlow<Int> = activeFlow.asStateFlow()
    val aeAfLocked: StateFlow<Boolean> = lockedFlow.asStateFlow()
    val liveVideoBytesEstimate: StateFlow<Long> = liveBytesFlow.asStateFlow()
    val pendingWriteCount: StateFlow<Int> = pendingFlow.asStateFlow()
    val previewSize: StateFlow<Size> = previewSizeFlow.asStateFlow()

    private var lensList: List<Lens> = emptyList()
    private var lensIndex = 0
    private var settings = SettingsState()
    private var device: CameraDevice? = null
    private var openingId: String? = null
    private var session: CameraCaptureSession? = null
    private var sessionKey = ""
    private var texture: SurfaceTexture? = null
    private var viewLong = 1080
    private var previewSurface: Surface? = null
    private var rawReader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var keepStill = false
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null
    private var aeLocked = false
    private var lastResult: CaptureResult? = null
    private var recording: Recording? = null
    private val readyActions = mutableListOf<() -> Unit>()
    private val closeWaiters = mutableListOf<() -> Unit>()
    private val shots = HashMap<Long, Shot>()
    private val inflight = mutableSetOf<Shot>()
    private val orphans = HashMap<Long, Orphan>()

    private val lens get() = lensList.getOrNull(lensIndex)

    private val deviceCallback =
        object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (camera.id != openingId) {
                    camera.close()
                    return
                }
                openingId = null
                device = camera
                openFlow.value = true
                configureIfReady()
            }

            override fun onDisconnected(camera: CameraDevice) = lost(camera)

            override fun onError(
                camera: CameraDevice,
                error: Int,
            ) {
                Log.w(TAG, "camera ${camera.id} error $error")
                lost(camera)
            }

            override fun onClosed(camera: CameraDevice) {
                if (device == null && openingId == null) {
                    closeWaiters.toList().also { closeWaiters.clear() }.forEach { it() }
                }
            }
        }

    private val previewCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                lastResult = result
            }
        }

    private val videoCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                lastResult = result
                val rec = recording ?: return
                if (rec.closed) return
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                rec.entry.clear()
                rec.entry
                    .putLong(ts)
                    .putLong(result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
                    .putLong(result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L)
                    .putFloat(result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f)
                    .putInt(result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0)
                runCatching { rec.frames.write(rec.entry.array(), 0, 32) }
                rec.frameCount++
                rec.endNs = ts
                if (rec.startNs == 0L) {
                    rec.startNs = ts
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { rec.physicalId = it }
                    rec.onStarted(ts)
                    snapshot(rec)
                }
            }
        }

    private val tick =
        object : Runnable {
            override fun run() {
                val rec = recording ?: return
                liveBytesFlow.value = rec.written.get()
                handler.postDelayed(this, 500)
            }
        }

    private val onRaw =
        ImageReader.OnImageAvailableListener { reader ->
            val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
            val ts = image.timestamp
            val part =
                image.use {
                    val plane = it.planes[0]
                    val src = plane.buffer
                    val copy = ByteBuffer.allocateDirect(src.remaining()).apply {
                        put(src)
                        flip()
                    }
                    RawPart(copy, it.width, it.height, plane.rowStride, it.format)
                }
            handler.post { deliver(ts, part) }
        }

    private val onStill =
        ImageReader.OnImageAvailableListener { reader ->
            val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
            val ts = image.timestamp
            val part =
                image.use {
                    val src = it.planes[0].buffer
                    StillPart(ByteArray(src.remaining()).also { bytes -> src.get(bytes) }, it.width, it.height, it.format)
                }
            handler.post { deliver(ts, part) }
        }

    private val onYuv =
        ImageReader.OnImageAvailableListener { reader ->
            val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@OnImageAvailableListener
            image.use {
                val y = it.planes[0]
                val score = NativeBridge.scoreSharpnessLuma(y.buffer, it.width, it.height, y.rowStride)
                synchronized(sharpness) {
                    sharpness.addLast(it.timestamp to score)
                    while (sharpness.size > 90) sharpness.removeFirst()
                }
            }
        }

    fun probeCamerasAsync() {
        handler.post { probe() }
    }

    fun preWarmOpen(
        lensIndex: Int,
        settings: SettingsState,
    ) {
        handler.post {
            this.settings = settings
            if (lensList.isEmpty()) probe()
            select(lensIndex)
            ensureOpen()
        }
    }

    fun attachPreviewTexture(
        texture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int,
        settings: SettingsState,
    ) {
        handler.post {
            this.settings = settings
            viewLong = max(viewWidth, viewHeight).coerceAtLeast(640)
            if (this.texture !== texture) {
                closeSession()
                previewSurface?.release()
                previewSurface = null
                this.texture = texture
            }
            if (lensList.isEmpty()) probe()
            ensureOpen()
        }
    }

    fun switchLens(
        index: Int,
        settings: SettingsState,
    ) {
        handler.post {
            if (recording != null || index !in lensList.indices || (index == lensIndex && device != null)) return@post
            this.settings = settings
            val sameDevice = lensList[index].option.cameraId == device?.id
            select(index)
            clearFocus()
            if (sameDevice) setRepeating() else ensureOpen()
        }
    }

    fun focusAt(
        normX: Float,
        normY: Float,
        lockAeAf: Boolean,
    ) {
        handler.post {
            val d = device ?: return@post
            val s = session ?: return@post
            val c = chars(d.id) ?: return@post
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val x = normX.coerceIn(0f, 1f)
            val y = normY.coerceIn(0f, 1f)
            val (u, v) =
                when (c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) {
                    90 -> y to 1f - x
                    180 -> 1f - x to 1f - y
                    270 -> 1f - y to x
                    else -> x to y
                }
            val side = (min(active.width(), active.height()) * 0.12f).toInt().coerceAtLeast(16)
            val left = ((u * active.width()).toInt() - side / 2).coerceIn(0, active.width() - side)
            val top = ((v * active.height()).toInt() - side / 2).coerceIn(0, active.height() - side)
            val rect = arrayOf(MeteringRectangle(left, top, side, side, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            handler.removeCallbacksAndMessages(focusToken)
            afRegions = rect.takeIf { (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 }
            aeRegions = rect.takeIf { (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0 }
            aeLocked = false
            lockedFlow.value = lockAeAf
            setRepeating()
            val trigger = request(d, c) ?: return@post
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            if (recording == null) trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            runCatching { s.capture(trigger.build(), null, handler) }
            if (lockAeAf) {
                handler.postDelayed({
                    aeLocked = true
                    setRepeating()
                }, focusToken, 800)
            } else {
                handler.postDelayed({
                    afRegions = null
                    aeRegions = null
                    setRepeating()
                }, focusToken, 5000)
            }
        }
    }

    fun unlockAeAf() {
        handler.post {
            clearFocus()
            val d = device ?: return@post
            val c = chars(d.id) ?: return@post
            request(d, c)?.let { b ->
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                runCatching { session?.capture(b.build(), null, handler) }
            }
            setRepeating()
        }
    }

    fun captureStill(
        sessionDir: File,
        shotIndex: Int,
        settings: SettingsState,
        gravity3: FloatArray,
        angularVel: Float,
        ambientCct: Float,
        onQueued: () -> Unit,
        onSaved: (ShotRecord) -> Unit,
        onError: (String) -> Unit,
    ) {
        val shot = Shot(sessionDir, shotIndex, settings, gravity3.copyOf(), angularVel, ambientCct, onQueued, onSaved, onError)
        handler.post {
            if (recording != null) return@post onError("Stop the video to take a photo")
            if (pendingFlow.value >= MAX_PENDING) return@post onError("Still saving photos. Try again.")
            this.settings = settings
            inflight += shot
            pendingFlow.update { it + 1 }
            handler.postDelayed({ if (!shot.fired) fail(shot, "Camera is not ready") }, 4000)
            handler.postDelayed({ fail(shot, "The photo timed out") }, 15000)
            readyActions += { gate(shot, SystemClock.uptimeMillis() + 300) }
            ensureOpen()
        }
    }

    fun startVideo(
        sessionDir: File,
        videoIndex: Int,
        settings: SettingsState,
        onStarted: (Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        handler.post {
            val d = device
            val l = lens
            if (d == null || texture == null || l == null || recording != null) return@post onError("The camera is not ready")
            if (inflight.isNotEmpty()) return@post onError("Wait for the photo to finish")
            val c = chars(d.id) ?: return@post onError("The camera is not ready")
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@post onError("The camera is not ready")
            val info = hevcEncoder() ?: return@post onError("This phone cannot record HEVC video")
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
            val video = caps.videoCapabilities ?: return@post onError("This phone cannot record HEVC video")
            this.settings = settings
            val uhd = Size(3840, 2160)
            val fhd = Size(1920, 1080)
            val wanted = if (settings.videoRes == VideoResolution.UHD_4K) uhd else fhd
            val fps = if (settings.videoFps == VideoFps.FPS_60) 60 else 30
            val sizes = map.getOutputSizes(MediaCodec::class.java).orEmpty().toSet()
            val (size, rate) =
                listOf(wanted to fps, wanted to 30, fhd to fps, fhd to 30).distinct().firstOrNull { (s, f) ->
                    s in sizes &&
                        map.getOutputMinFrameDuration(MediaCodec::class.java, s) <= 1_000_000_000L / f + 1000 &&
                        video.areSizeAndRateSupported(s.width, s.height, f.toDouble())
                } ?: return@post onError("This video mode is not supported")
            val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            val tenBit =
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in c.caps() &&
                    profiles?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true &&
                    caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
            val range = ranges.firstOrNull { it.lower == rate && it.upper == rate } ?: ranges.filter { rate in it }.minByOrNull { it.upper - it.lower } ?: Range(rate, rate)
            val bitrate = video.bitrateRange.clamp(((if (size == uhd) 60_000_000 else 20_000_000) * (if (rate >= 60) 1.6 else 1.0)).toInt())
            val attempts = listOf(tenBit to true, tenBit to false, false to true, false to false).distinct()
            failInflight("Switching to video")
            closeSession()
            closeReaders()
            attemptVideo(d, c, map, info.name, attempts, 0, sessionDir, videoIndex, size, rate, range, bitrate, l, onStarted, onError)
        }
    }

    fun stopVideo(
        cancel: Boolean,
        onFinished: (VideoRecord?) -> Unit,
    ) {
        handler.post {
            val rec = recording
            if (rec == null || rec.stopping) return@post onFinished(null)
            beginStop(rec, cancel, onFinished)
        }
    }

    suspend fun waitForPendingWrites(onProgress: (done: Int, total: Int) -> Unit) {
        var total = pendingFlow.value
        onProgress(0, total)
        pendingFlow.first { left ->
            total = max(total, left)
            onProgress(total - left, total)
            left == 0
        }
    }

    fun pauseForArCore(onClosed: () -> Unit = {}) {
        handler.post {
            detachTexture()
            closeDevice(onClosed)
        }
    }

    fun resumeFromArCore(
        texture: SurfaceTexture,
        viewWidth: Int,
        viewHeight: Int,
        settings: SettingsState,
    ) = attachPreviewTexture(texture, viewWidth, viewHeight, settings)

    fun closeCamera() {
        handler.post {
            detachTexture()
            closeDevice {}
        }
    }

    private fun probe() {
        val ids = runCatching { manager.cameraIdList.toList() }.getOrDefault(emptyList())
        val back = ids.filter { chars(it)?.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_BACK }
        val primaryId = back.firstOrNull()
        val primary = primaryId?.let(::chars)
        if (primaryId == null || primary == null) {
            lensList = emptyList()
            lensesFlow.value = emptyList()
            specsFlow.value = emptyList()
            return
        }
        val logical = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in primary.caps()
        val physical = if (logical) primary.physicalCameraIds.toList() else emptyList()
        val members =
            (physical.ifEmpty { listOf(primaryId) } + back.drop(1).filter { it !in physical && CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA !in (chars(it)?.caps() ?: IntArray(0)) })
                .filter { chars(it) != null }
        val primaryEquiv = equivalent(primary)
        val main = members.minByOrNull { abs(equivalent(chars(it)!!) - primaryEquiv) } ?: primaryId
        val mainEquiv = equivalent(chars(main)!!)
        val zoomRange = primary.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        val built =
            members
                .mapNotNull { m ->
                    val c = chars(m)!!
                    var ratio = equivalent(c) / mainEquiv
                    if (zoomRange != null && ratio < 1f && abs(ratio - zoomRange.lower) < 0.15f) ratio = zoomRange.lower
                    val (openId, zoom) =
                        when {
                            m == main -> primaryId to 1f
                            m in ids -> m to 1f
                            logical && zoomRange != null && ratio >= zoomRange.lower * 0.97f && ratio <= zoomRange.upper -> primaryId to ratio.coerceIn(zoomRange.lower, zoomRange.upper)
                            else -> return@mapNotNull null
                        }
                    Triple(m, ratio, openId to zoom)
                }.sortedBy { it.second }
                .distinctBy { (it.second * 10).roundToInt() }
        lensList =
            built.map { (m, ratio, target) ->
                val c = chars(m)!!
                val label = label(ratio)
                val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                Lens(LensOption(target.first, m, label, focal, target.second), spec(target.first, m, label, c))
            }
        lensesFlow.value = lensList.map { it.option }
        specsFlow.value = lensList.map { it.spec }
        select(lensList.indexOfFirst { it.option.physicalId == main }.coerceAtLeast(0))
    }

    private fun spec(
        openId: String,
        physicalId: String,
        label: String,
        c: CameraCharacteristics,
    ): CameraSpec {
        val open = chars(openId) ?: c
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val w = active?.width() ?: 0
        val h = active?.height() ?: 0
        val intrinsics =
            c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.takeIf { it.size >= 5 && it[0] > 0f }?.copyOf(5)
                ?: floatArrayOf(
                    if (sensor != null && sensor.width > 0f) focal * w / sensor.width else 0f,
                    if (sensor != null && sensor.height > 0f) focal * h / sensor.height else 0f,
                    w / 2f,
                    h / 2f,
                    0f,
                )
        val distortion = c.get(CameraCharacteristics.LENS_DISTORTION)?.copyOf(5) ?: FloatArray(5)
        return CameraSpec(
            id = openId,
            physicalId = physicalId,
            label = label,
            focalLengthMm = focal,
            aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
            sensorWidthMm = sensor?.width ?: 0f,
            sensorHeightMm = sensor?.height ?: 0f,
            activeWidth = w,
            activeHeight = h,
            intrinsics5 = intrinsics,
            distortion5 = distortion,
            distortionCalibrated = distortion.any { abs(it) > 1e-6f },
            poseTranslation3 = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION)?.copyOf(3) ?: FloatArray(3),
            poseRotation4 = c.get(CameraCharacteristics.LENS_POSE_ROTATION)?.copyOf(4) ?: floatArrayOf(0f, 0f, 0f, 1f),
            minFocusDiopters = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            supportsRaw = rawFormat(open) != null,
            supports10Bit = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in open.caps(),
            timestampSource =
                if (c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) "REALTIME" else "UNKNOWN",
        )
    }

    private fun select(index: Int) {
        if (index !in lensList.indices) return
        lensIndex = index
        activeFlow.value = index
    }

    private fun ensureOpen() {
        val target = lens?.option?.cameraId ?: return
        val d = device
        if (d != null && d.id == target) return configureIfReady()
        if (openingId == target) return
        if (d != null || openingId != null) closeDevice {}
        openingId = target
        try {
            manager.openCamera(target, cameraExecutor, deviceCallback)
        } catch (e: Exception) {
            Log.w(TAG, "open $target failed", e)
            openingId = null
            failInflight("The camera is not available")
        }
    }

    private fun lost(camera: CameraDevice) {
        if (device === camera || openingId == camera.id) closeDevice {} else camera.close()
    }

    private fun closeDevice(onClosed: () -> Unit) {
        recording?.let { if (!it.stopping) beginStop(it, false, null) }
        failInflight("The camera closed")
        clearFocus()
        closeSession()
        val d = device
        val opening = openingId
        device = null
        openingId = null
        openFlow.value = false
        lastResult = null
        if (d == null && opening == null) {
            closeReaders()
            onClosed()
            return
        }
        closeWaiters += onClosed
        d?.close()
        closeReaders()
    }

    private fun detachTexture() {
        texture = null
    }

    private fun closeSession() {
        runCatching { session?.close() }
        session = null
        sessionKey = ""
    }

    private fun closeReaders() {
        rawReader?.close()
        stillReader?.close()
        yuvReader?.close()
        rawReader = null
        stillReader = null
        yuvReader = null
        if (texture == null) {
            previewSurface?.release()
            previewSurface = null
        }
    }

    private fun clearFocus() {
        handler.removeCallbacksAndMessages(focusToken)
        afRegions = null
        aeRegions = null
        aeLocked = false
        lockedFlow.value = false
    }

    private fun configureIfReady() {
        val d = device ?: return
        val tex = texture ?: return
        val l = lens ?: return
        if (recording != null) return
        if (d.id != l.option.cameraId) return ensureOpen()
        val key = "${d.id}|${settings.photoFormat}|${settings.previewSize == PreviewSize.OFF}|${settings.maxResolution}"
        if (session != null && key == sessionKey) return runReady()
        val c = chars(d.id) ?: return
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val aspect = if (active != null && active.height() > 0) active.width().toFloat() / active.height() else 4f / 3f
        setPreview(tex, pick(map.getOutputSizes(SurfaceTexture::class.java).orEmpty(), aspect, viewLong, 1920 * 1440))
        val rawFmt = if (settings.photoFormat != PhotoFormat.HEIC_10) rawFormat(c) else null
        val keep = settings.photoFormat != PhotoFormat.RAW_DNG || rawFmt == null
        val stillFormats: List<Pair<Int, Boolean>?> =
            when {
                !keep && settings.previewSize == PreviewSize.OFF -> listOf(null)
                !keep -> listOf(ImageFormat.JPEG to false)
                else -> heicFormats(c, map)
            }
        val plans =
            buildList {
                for (still in stillFormats) for (yuv in listOf(true, false)) add(Plan(yuv, rawFmt, still?.first, still?.second == true))
                if (rawFmt != null) add(Plan(false, null, ImageFormat.JPEG, false))
                add(Plan(false, null, null, false))
            }.distinct()
        closeSession()
        attemptStill(d, map, aspect, plans, 0, key, keep)
    }

    private fun attemptStill(
        d: CameraDevice,
        map: StreamConfigurationMap,
        aspect: Float,
        plans: List<Plan>,
        index: Int,
        key: String,
        keep: Boolean,
    ) {
        if (device !== d || texture == null) return
        closeReaders()
        val plan = plans.getOrNull(index)
        if (plan == null) {
            Log.w(TAG, "no supported still session")
            return failInflight("The camera is not ready")
        }
        val preview = previewSurface ?: return
        rawReader = plan.raw?.let { f -> reader(map.getOutputSizes(f).maxBy { it.width * it.height }, f, 3, onRaw, ioHandler) }
        stillReader = plan.still?.let { f -> reader(stillSize(map.getOutputSizes(f), aspect), f, 3, onStill, ioHandler) }
        yuvReader =
            if (plan.yuv) reader(pickSmall(map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty(), aspect, 640), ImageFormat.YUV_420_888, 4, onYuv, analysisHandler) else null
        val outputs =
            listOfNotNull(
                OutputConfiguration(preview),
                yuvReader?.let { OutputConfiguration(it.surface) },
                stillReader?.let { OutputConfiguration(it.surface).apply { if (plan.hdr) dynamicRangeProfile = DynamicRangeProfiles.HLG10 } },
                rawReader?.let { OutputConfiguration(it.surface) },
            )
        val next = { attemptStill(d, map, aspect, plans, index + 1, key, keep) }
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d || recording != null) {
                        s.close()
                        return
                    }
                    session = s
                    sessionKey = key
                    keepStill = keep && stillReader != null
                    setRepeating()
                    runReady()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (device === d) next()
                }
            }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor, callback)
        if (!runCatching { d.isSessionConfigurationSupported(config) }.getOrDefault(true)) return next()
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "still session failed", e)
            next()
        }
    }

    private fun runReady() {
        val actions = readyActions.toList()
        readyActions.clear()
        actions.forEach { it() }
    }

    private fun setPreview(
        tex: SurfaceTexture,
        size: Size,
    ): Surface {
        tex.setDefaultBufferSize(size.width, size.height)
        previewSizeFlow.value = size
        return previewSurface ?: Surface(tex).also { previewSurface = it }
    }

    private fun request(
        d: CameraDevice,
        c: CameraCharacteristics,
    ): CaptureRequest.Builder? {
        val rec = recording
        val preview = previewSurface ?: return null
        return runCatching {
            d.createCaptureRequest(if (rec != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                if (rec != null) {
                    addTarget(rec.input)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rec.fpsRange)
                } else {
                    yuvReader?.let { addTarget(it.surface) }
                }
                applyCommon(this, c, rec != null)
            }
        }.getOrNull()
    }

    private fun setRepeating() {
        val s = session ?: return
        val d = device ?: return
        val c = chars(d.id) ?: return
        val b = request(d, c) ?: return
        runCatching { s.setRepeatingRequest(b.build(), if (recording != null) videoCallback else previewCallback, handler) }
    }

    private fun applyCommon(
        b: CaptureRequest.Builder,
        c: CameraCharacteristics,
        video: Boolean,
    ) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF) == true) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        }
        if (c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES)?.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_OFF) == true) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_OFF)
        }
        if (c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES)?.contains(CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO) == true) {
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)
        }
        if (c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens?.option?.zoomRatio ?: 1f)
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val continuous = if (video) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        val regions = afRegions
        if (regions != null && CameraMetadata.CONTROL_AF_MODE_AUTO in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, regions)
        } else if (continuous in afModes) {
            b.set(CaptureRequest.CONTROL_AF_MODE, continuous)
        }
        aeRegions?.let { b.set(CaptureRequest.CONTROL_AE_REGIONS, it) }
        b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
    }

    private fun gate(
        shot: Shot,
        deadline: Long,
    ) {
        if (shot.done) return
        if (shot.settings.blurGate && yuvReader != null && SystemClock.uptimeMillis() < deadline && !sharpNow()) {
            handler.postDelayed({ gate(shot, deadline) }, 15)
            return
        }
        fire(shot)
    }

    private fun fire(shot: Shot) {
        val d = device
        val s = session
        val l = lens
        val c = d?.let { chars(it.id) }
        val preview = previewSurface
        if (d == null || s == null || l == null || c == null || preview == null) return fail(shot, "The camera is not ready")
        shot.fired = true
        shot.wantRaw = rawReader != null
        shot.wantStill = stillReader != null
        shot.keepStill = keepStill
        shot.rawSurface = rawReader?.surface
        shot.stillSurface = stillReader?.surface
        shot.cameraId = d.id
        shot.physicalId = l.option.physicalId
        shot.orientation = ((c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) + deviceDegrees(shot.gravity)) % 360
        val b =
            runCatching { d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) }.getOrNull()
                ?: return fail(shot, "The camera is not ready")
        b.addTarget(preview)
        listOfNotNull(yuvReader?.surface, shot.rawSurface, shot.stillSurface).forEach(b::addTarget)
        applyCommon(b, c, false)
        b.set(CaptureRequest.JPEG_ORIENTATION, shot.orientation)
        b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        if (c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)?.contains(CameraMetadata.STATISTICS_OIS_DATA_MODE_ON) == true) {
            b.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, CameraMetadata.STATISTICS_OIS_DATA_MODE_ON)
        }
        if (shot.settings.blurGate) shorten(b, c, shot.angularVel)
        val callback =
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long,
                ) {
                    if (shot.done) return
                    shot.timestamp = timestamp
                    shots[timestamp] = shot
                    orphans.remove(timestamp)?.parts?.forEach { attach(shot, it) }
                    shot.onQueued()
                    complete(shot)
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    shot.result = result
                    complete(shot)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure,
                ) = fail(shot, "The photo failed")

                override fun onCaptureBufferLost(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    target: Surface,
                    frameNumber: Long,
                ) {
                    if (target == shot.rawSurface) shot.wantRaw = false
                    if (target == shot.stillSurface) shot.wantStill = false
                    complete(shot)
                }
            }
        try {
            s.capture(b.build(), callback, handler)
        } catch (e: Exception) {
            fail(shot, e.message ?: "The photo failed")
        }
    }

    private fun shorten(
        b: CaptureRequest.Builder,
        c: CameraCharacteristics,
        angularVel: Float,
    ) {
        val r = lastResult ?: return
        if (angularVel < 0.05f || CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in c.caps()) return
        val exposure = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val isoMax = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.upper ?: return
        val limit = (BLUR_RAD * 1e9 / angularVel).toLong().coerceAtLeast(1_000_000L)
        if (exposure <= limit || iso <= 0) return
        val newIso = (iso.toDouble() * exposure / limit).toInt().coerceAtMost(isoMax)
        val newExposure = (exposure.toDouble() * iso / newIso).toLong()
        if (newExposure >= exposure) return
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, newExposure)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, newIso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(newExposure, r.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 33_333_333L))
    }

    private fun deliver(
        ts: Long,
        part: Any,
    ) {
        val shot = shots[ts]
        if (shot == null) {
            val now = SystemClock.uptimeMillis()
            orphans.values.removeAll { now - it.at > 3000 }
            orphans.getOrPut(ts) { Orphan(now) }.parts += part
            return
        }
        attach(shot, part)
        complete(shot)
    }

    private fun attach(
        shot: Shot,
        part: Any,
    ) {
        when (part) {
            is RawPart -> shot.raw = part
            is StillPart -> shot.still = part
        }
    }

    private fun complete(shot: Shot) {
        if (shot.done || shot.result == null || shot.timestamp == 0L) return
        if ((shot.wantRaw && shot.raw == null) || (shot.wantStill && shot.still == null)) return
        shot.done = true
        shots.remove(shot.timestamp)
        inflight -= shot
        workers.execute {
            try {
                shot.onSaved(write(shot))
            } catch (e: Exception) {
                Log.w(TAG, "save failed", e)
                shot.onError(e.message ?: "Could not save the photo")
            } finally {
                pendingFlow.update { it - 1 }
            }
        }
    }

    private fun fail(
        shot: Shot,
        message: String,
    ) {
        if (shot.done) return
        shot.done = true
        shots.remove(shot.timestamp)
        inflight -= shot
        pendingFlow.update { it - 1 }
        shot.onError(message)
    }

    private fun failInflight(message: String) {
        inflight.toList().forEach { fail(it, message) }
        readyActions.clear()
        orphans.clear()
    }

    private fun write(shot: Shot): ShotRecord {
        val result = shot.result!!
        val name = "%04d".format(Locale.US, shot.index)
        val physical = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: shot.physicalId
        val c = chars(physical) ?: chars(shot.cameraId) ?: error("Camera info is missing")
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: shot.timestamp
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
        val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
        val skew = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L
        val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val aperture = result.get(CaptureResult.LENS_APERTURE) ?: c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
        val ois = result.get(CaptureResult.STATISTICS_OIS_SAMPLES).orEmpty()
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() }?.toFloatArray() ?: floatArrayOf(1f, 1f, 1f)
        val black =
            result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.map { it.roundToInt() }?.toIntArray()
                ?: c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p -> IntArray(4).also { p.copyTo(it, 0) } }
                ?: IntArray(4)
        val white = result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val blur = blurScoreAt(ts)
        var bytes = 0L
        val rawFile =
            shot.raw?.let { r ->
                val matrix =
                    c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { t ->
                        Array(9) { Rational.ZERO }.also { t.copyElements(it, 0) }.map { it.toFloat() }.toFloatArray()
                    } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                val out = File(shot.dir, "raw/$name.dng").apply { parentFile?.mkdirs() }
                val n =
                    NativeBridge.writeCompressedDng(
                        r.buffer,
                        r.width,
                        r.height,
                        r.rowStride,
                        r.format,
                        white,
                        black,
                        c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
                        matrix,
                        neutral,
                        exposure,
                        iso,
                        focal,
                        aperture,
                        exifOrientation(shot.orientation),
                        shot.settings.losslessRaw,
                        out.path,
                    )
                if (n < 0) {
                    out.delete()
                    error("Could not write the DNG")
                }
                bytes += out.length()
                out
            }
        val stillFile =
            shot.still?.takeIf { shot.keepStill }?.let { s ->
                val ext = if (s.format == ImageFormat.JPEG) "jpg" else "heic"
                File(shot.dir, "stills/$name.$ext").apply {
                    parentFile?.mkdirs()
                    writeBytes(s.bytes)
                    bytes += length()
                }
            }
        if (rawFile == null && stillFile == null) error("The photo data was lost")
        val previewFile =
            shot.still?.takeIf { shot.settings.previewSize != PreviewSize.OFF }?.let { s ->
                File(shot.dir, "previews/$name.webp").also {
                    writeWebp(s.bytes, if (shot.settings.previewSize == PreviewSize.PX_2048) 2048 else 1600, it)
                    bytes += it.length()
                }
            }
        val meta =
            JSONObject()
                .put("timestamp_ns", ts)
                .put("camera_id", shot.cameraId)
                .put("physical_id", physical)
                .put("exposure_ns", exposure)
                .put("iso", iso)
                .put("focus_diopters", focus.toDouble())
                .put("rolling_shutter_skew_ns", skew)
                .put("frame_duration_ns", result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L)
                .put("focal_length_mm", focal.toDouble())
                .put("aperture", aperture.toDouble())
                .put("zoom_ratio", (result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f).toDouble())
                .put("orientation_deg", shot.orientation)
                .put("black_level", JSONArray(black.toList()))
                .put("white_level", white)
                .put("neutral_color_point", JSONArray(neutral.map { it.toDouble() }))
                .put("blur_score", blur.toDouble())
        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
            meta.put("color_correction_transform", JSONArray(Array(9) { Rational.ZERO }.also { t.copyElements(it, 0) }.map { it.toDouble() }))
        }
        result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { g ->
            meta.put("color_correction_gains", JSONArray(listOf(g.red, g.greenEven, g.greenOdd, g.blue).map { it.toDouble() }))
        }
        meta.put("ois_samples", JSONArray(ois.map { JSONArray(listOf(it.timestamp, it.xshift.toDouble(), it.yshift.toDouble())) }))
        File(shot.dir, "meta/$name.json").apply {
            parentFile?.mkdirs()
            writeText(meta.toString())
        }
        return ShotRecord(
            id = name,
            timestampNs = ts,
            cameraId = shot.cameraId,
            physicalId = physical,
            format = shot.settings.photoFormat.name,
            rawPath = rawFile?.path,
            previewPath = previewFile?.path,
            heicPath = stillFile?.path,
            width = shot.raw?.width ?: shot.still?.width ?: 0,
            height = shot.raw?.height ?: shot.still?.height ?: 0,
            exposureNs = exposure,
            iso = iso,
            focusDistanceDiopters = focus,
            rollingShutterSkewNs = skew,
            gravity3 = shot.gravity,
            blurScore = blur,
            angularVelRadS = shot.angularVel,
            bytes = bytes,
            ambientCct = shot.cct,
            oisSamplesCount = ois.size,
        )
    }

    private fun sharpNow(): Boolean =
        synchronized(sharpness) {
            val latest = sharpness.lastOrNull()?.second ?: return true
            val best = sharpness.takeLast(45).maxOf { it.second }
            best <= 0f || latest >= best * 0.85f
        }

    private fun blurScoreAt(ts: Long): Float =
        synchronized(sharpness) {
            val nearest = sharpness.minByOrNull { abs(it.first - ts) } ?: return 0f
            val best = sharpness.maxOf { it.second }
            if (best <= 0f) 0f else (1f - nearest.second / best).coerceIn(0f, 1f)
        }

    private fun attemptVideo(
        d: CameraDevice,
        c: CameraCharacteristics,
        map: StreamConfigurationMap,
        codecName: String,
        attempts: List<Pair<Boolean, Boolean>>,
        index: Int,
        dir: File,
        videoIndex: Int,
        size: Size,
        fps: Int,
        range: Range<Int>,
        bitrate: Int,
        l: Lens,
        onStarted: (Long) -> Unit,
        onError: (String) -> Unit,
    ) {
        recording = null
        if (device !== d) return onError("The camera closed")
        val tex = texture ?: return onError("The camera closed")
        val (tenBit, snap) =
            attempts.getOrNull(index) ?: run {
                onError("Could not start the video")
                configureIfReady()
                return
            }
        val next = { attemptVideo(d, c, map, codecName, attempts, index + 1, dir, videoIndex, size, fps, range, bitrate, l, onStarted, onError) }
        val name = "v%03d".format(Locale.US, videoIndex)
        val file = File(dir, "video/$name.mp4").apply { parentFile?.mkdirs() }
        val framesFile = File(dir, "video/$name.frames.bin")
        val previewFile = File(dir, "previews/$name.webp").apply { parentFile?.mkdirs() }
        lateinit var rec: Recording
        val codec = runCatching { MediaCodec.createByCodecName(codecName) }.getOrNull() ?: return next()
        val built =
            runCatching {
                codec.setCallback(encoderCallback { rec }, encoderHandler)
                val format =
                    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, size.width, size.height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, if (settings.shortGop) 15f / fps else 1f)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(
                            MediaFormat.KEY_PROFILE,
                            if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain,
                        )
                        if (tenBit) {
                            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                        }
                    }
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val input = codec.createInputSurface()
                val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply { setOrientationHint(c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) }
                Recording(
                    name, file, framesFile, previewFile, codec, muxer, input, size.width, size.height, fps, if (tenBit) 10 else 8, range,
                    d.id, l.option.physicalId, onStarted, onError,
                )
            }.onFailure { codec.release() }.getOrNull() ?: return next()
        rec = built
        recording = rec
        val preview = setPreview(tex, pick(map.getOutputSizes(SurfaceTexture::class.java).orEmpty(), size.width.toFloat() / size.height, viewLong, 1920 * 1080))
        val standardOk =
            !tenBit ||
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10)?.contains(
                    DynamicRangeProfiles.STANDARD,
                ) == true
        if (snap && standardOk) {
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG).orEmpty().filter { it.width <= size.width && it.height <= size.height }
            val jpeg = jpegSizes.filter { abs(it.width.toFloat() / it.height - size.width.toFloat() / size.height) < 0.02f }.maxByOrNull { it.width * it.height }
            if (jpeg != null) rec.snapshot = reader(jpeg, ImageFormat.JPEG, 1, snapshotListener(rec), ioHandler)
        }
        val outputs =
            listOfNotNull(
                OutputConfiguration(preview).apply { if (tenBit && !standardOk) dynamicRangeProfile = DynamicRangeProfiles.HLG10 },
                OutputConfiguration(rec.input).apply { if (tenBit) dynamicRangeProfile = DynamicRangeProfiles.HLG10 },
                rec.snapshot?.let { OutputConfiguration(it.surface) },
            )
        val retry = {
            rec.release()
            next()
        }
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d || recording !== rec) {
                        s.close()
                        return
                    }
                    if (runCatching { rec.codec.start() }.isFailure) {
                        s.close()
                        return retry()
                    }
                    session = s
                    sessionKey = ""
                    recordingFlow.value = true
                    liveBytesFlow.value = 0L
                    setRepeating()
                    handler.postDelayed(tick, 500)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (recording === rec) retry()
                }
            }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor, callback)
        if (!runCatching { d.isSessionConfigurationSupported(config) }.getOrDefault(true)) return retry()
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "video session failed", e)
            retry()
        }
    }

    private fun encoderCallback(rec: () -> Recording) =
        object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(
                codec: MediaCodec,
                index: Int,
            ) = Unit

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo,
            ) {
                val r = rec()
                if (r.ended.get()) return
                val buffer = runCatching { codec.getOutputBuffer(index) }.getOrNull()
                if (buffer != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && r.track >= 0) {
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    runCatching {
                        r.muxer.writeSampleData(r.track, buffer, info)
                        r.written.addAndGet(info.size.toLong())
                    }
                }
                runCatching { codec.releaseOutputBuffer(index, false) }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) endEncoding(r)
            }

            override fun onOutputFormatChanged(
                codec: MediaCodec,
                format: MediaFormat,
            ) {
                val r = rec()
                if (r.track >= 0) return
                r.track = r.muxer.addTrack(format)
                r.muxer.start()
            }

            override fun onError(
                codec: MediaCodec,
                e: MediaCodec.CodecException,
            ) {
                val r = rec()
                handler.post {
                    if (recording !== r || r.stopping) return@post
                    r.onError(e.message ?: "The video encoder failed")
                    beginStop(r, false, null)
                }
            }
        }

    private fun snapshotListener(rec: Recording) =
        ImageReader.OnImageAvailableListener { reader ->
            val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
            val bytes =
                image.use {
                    val src = it.planes[0].buffer
                    ByteArray(src.remaining()).also { b -> src.get(b) }
                }
            pendingFlow.update { it + 1 }
            workers.execute {
                try {
                    writeWebp(bytes, if (settings.previewSize == PreviewSize.PX_2048) 2048 else 1600, rec.previewFile)
                    if (rec.cancel) rec.previewFile.delete()
                } catch (e: Exception) {
                    Log.w(TAG, "video preview failed", e)
                } finally {
                    pendingFlow.update { it - 1 }
                }
            }
        }

    private fun snapshot(rec: Recording) {
        val reader = rec.snapshot ?: return
        val d = device ?: return
        val s = session ?: return
        val c = chars(d.id) ?: return
        val b = runCatching { d.createCaptureRequest(CameraDevice.TEMPLATE_VIDEO_SNAPSHOT) }.getOrNull() ?: return
        previewSurface?.let(b::addTarget)
        b.addTarget(rec.input)
        b.addTarget(reader.surface)
        applyCommon(b, c, true)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rec.fpsRange)
        b.set(CaptureRequest.JPEG_ORIENTATION, c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90)
        b.set(CaptureRequest.JPEG_QUALITY, 90.toByte())
        runCatching { s.capture(b.build(), videoCallback, handler) }
    }

    private fun beginStop(
        rec: Recording,
        cancel: Boolean,
        onFinished: ((VideoRecord?) -> Unit)?,
    ) {
        rec.stopping = true
        rec.cancel = cancel
        rec.onFinished = onFinished
        handler.removeCallbacks(tick)
        runCatching { session?.stopRepeating() }
        closeSession()
        handler.postDelayed({ runCatching { rec.codec.signalEndOfInputStream() } }, 200)
        encoderHandler.postDelayed({ endEncoding(rec) }, 3000)
    }

    private fun endEncoding(rec: Recording) {
        if (!rec.ended.compareAndSet(false, true)) return
        runCatching { rec.codec.stop() }
        runCatching { rec.codec.release() }
        val ok = rec.track >= 0 && runCatching { rec.muxer.stop() }.isSuccess
        runCatching { rec.muxer.release() }
        rec.input.release()
        handler.post { completeStop(rec, ok) }
    }

    private fun completeStop(
        rec: Recording,
        ok: Boolean,
    ) {
        rec.closed = true
        runCatching { rec.frames.close() }
        rec.snapshot?.close()
        if (recording === rec) recording = null
        recordingFlow.value = false
        liveBytesFlow.value = 0L
        val record =
            if (ok && !rec.cancel && rec.frameCount > 0) {
                VideoRecord(
                    id = rec.name,
                    startNs = rec.startNs,
                    endNs = rec.endNs,
                    cameraId = rec.cameraId,
                    physicalId = rec.physicalId,
                    videoPath = rec.file.path,
                    framesMetaPath = rec.framesFile.path,
                    previewPath = rec.previewFile.takeIf { it.isFile }?.path,
                    width = rec.width,
                    height = rec.height,
                    fps = rec.fps,
                    bitDepth = rec.bitDepth,
                    bytes = rec.file.length() + rec.framesFile.length(),
                    frameCount = rec.frameCount,
                )
            } else {
                rec.file.delete()
                rec.framesFile.delete()
                rec.previewFile.delete()
                if (!rec.cancel) rec.onError("The video could not be saved")
                null
            }
        configureIfReady()
        rec.onFinished?.invoke(record)
    }

    private fun reader(
        size: Size,
        format: Int,
        maxImages: Int,
        listener: ImageReader.OnImageAvailableListener,
        on: Handler,
    ) = ImageReader.newInstance(size.width, size.height, format, maxImages).apply { setOnImageAvailableListener(listener, on) }

    private fun stillSize(
        sizes: Array<out Size>,
        aspect: Float,
    ): Size {
        val matching = sizes.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f }.ifEmpty { sizes.toList() }
        val largest = matching.maxBy { it.width * it.height }
        return when {
            settings.photoFormat == PhotoFormat.RAW_DNG && rawReader != null ->
                matching.filter { max(it.width, it.height) >= 2048 }.minByOrNull { it.width * it.height } ?: largest
            settings.maxResolution -> largest
            else -> matching.filter { it.width * it.height <= 12_600_000 }.maxByOrNull { it.width * it.height } ?: largest
        }
    }

    private fun heicFormats(
        c: CameraCharacteristics,
        map: StreamConfigurationMap,
    ): List<Pair<Int, Boolean>> {
        val formats = map.outputFormats
        val tenBit = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in c.caps()
        return buildList {
            if (Build.VERSION.SDK_INT >= 36 && tenBit && ImageFormat.HEIC_ULTRAHDR in formats) add(ImageFormat.HEIC_ULTRAHDR to true)
            if (ImageFormat.HEIC in formats) add(ImageFormat.HEIC to false)
            add(ImageFormat.JPEG to false)
        }
    }

    private fun rawFormat(c: CameraCharacteristics): Int? {
        if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in c.caps()) return null
        val formats = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.outputFormats ?: return null
        return listOf(ImageFormat.RAW10, ImageFormat.RAW_SENSOR).firstOrNull { it in formats }
    }

    private fun hevcEncoder(): MediaCodecInfo? =
        MediaCodecList(MediaCodecList.REGULAR_CODECS)
            .codecInfos
            .filter { info -> info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) } }
            .sortedByDescending { it.isHardwareAccelerated }
            .firstOrNull()

    private fun chars(id: String): CameraCharacteristics? =
        charsCache[id] ?: runCatching { manager.getCameraCharacteristics(id) }.getOrNull()?.also { charsCache[id] = it }

    private fun CameraCharacteristics.caps(): IntArray = get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

    private fun equivalent(c: CameraCharacteristics): Float {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 1f
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return focal
        val diagonal = hypot(sensor.width, sensor.height)
        return if (diagonal > 0f) focal * 43.27f / diagonal else focal
    }

    private fun label(ratio: Float): String {
        val rounded = ratio.roundToInt()
        return if (ratio >= 0.95f && abs(ratio - rounded) < 0.15f) rounded.toString() else String.format(Locale.US, "%.1f", ratio)
    }

    private fun deviceDegrees(g: FloatArray): Int {
        if (g.size < 3) return 0
        return if (abs(g[0]) > abs(g[1])) {
            if (g[0] > 0f) 270 else 90
        } else {
            if (g[1] >= 0f) 0 else 180
        }
    }

    private fun exifOrientation(degrees: Int) =
        when (degrees) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

    private fun pick(
        sizes: Array<out Size>,
        aspect: Float,
        minLong: Int,
        maxArea: Int,
    ): Size {
        val fits = sizes.filter { it.width * it.height <= maxArea }.ifEmpty { sizes.toList() }
        val matching = fits.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f }.ifEmpty { fits }
        return matching.filter { max(it.width, it.height) >= minLong }.minByOrNull { it.width * it.height }
            ?: matching.maxByOrNull { it.width * it.height }
            ?: Size(1440, 1080)
    }

    private fun pickSmall(
        sizes: Array<out Size>,
        aspect: Float,
        minWidth: Int,
    ): Size {
        val wide = sizes.filter { it.width >= minWidth }.ifEmpty { sizes.toList() }
        val matching = wide.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f }.ifEmpty { wide }
        return matching.minByOrNull { it.width * it.height } ?: Size(640, 480)
    }

    private fun writeWebp(
        bytes: ByteArray,
        target: Int,
        out: File,
    ) {
        val bitmap =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                val scale = min(1f, target.toFloat() / max(info.size.width, info.size.height))
                decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1), (info.size.height * scale).roundToInt().coerceAtLeast(1))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, it) }
        bitmap.recycle()
    }

    private companion object {
        const val TAG = "ParaleCamera"
        const val MAX_PENDING = 8
        const val BLUR_RAD = 0.001
    }
}
