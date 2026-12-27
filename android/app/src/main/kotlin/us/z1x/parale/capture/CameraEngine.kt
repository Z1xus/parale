package us.z1x.parale.capture

import android.content.Context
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
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.PhotoFormat
import us.z1x.parale.core.PreviewSize
import us.z1x.parale.core.Scan
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.ShotRecord
import us.z1x.parale.core.VideoRecord
import us.z1x.parale.core.writeVideoPreview

class CameraEngine(
    context: Context,
) {
    private data class Plan(
        val preview: Size,
        val yuv: Size?,
        val raw: Int?,
        val still: Int?,
        val hdr: Boolean,
    )

    private class Recording(
        val name: String,
        val file: File,
        val framesFile: File,
        val previewFile: File,
        val encoder: VideoEncoder,
        val mode: VideoMode,
        val cameraId: String,
        var physicalId: String,
        val orientation: Int,
        val previewPixels: Int,
        var retry: (() -> Unit)?,
        val onStarted: () -> Unit,
        val onError: (String) -> Unit,
    ) {
        fun release() {
            encoder.release()
            file.delete()
            framesFile.delete()
        }
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val handler = Handler(HandlerThread("parale-camera").apply { start() }.looper)
    private val main = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executor { handler.post(it) }
    private val ioHandler = Handler(HandlerThread("parale-camera-io").apply { start() }.looper)
    private val analysisHandler = Handler(HandlerThread("parale-analysis").apply { start() }.looper)
    internal val analysisLimit = AnalysisLimit(context)

    @Volatile private var tracker: FrameTracker? = null

    @Volatile private var firstPreview: CaptureResult? = null

    @Volatile private var sensorRotation = 90

    @Volatile private var sensorAspect = 4f / 3f

    internal val guidance get() = tracker?.hint
    private val encoderHandler = Handler(HandlerThread("parale-encoder").apply { start() }.looper)
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    private val catalog = CameraCatalog(manager)
    private val sharpness = FloatArray(90)
    private val sharpTimes = LongArray(sharpness.size)
    private var nextScore = 0
    private val focusToken = Any()

    private val activeFlow = MutableStateFlow(0)
    private var mainLens = 0
    private val lockedFlow = MutableStateFlow(false)
    private val liveBytesFlow = MutableStateFlow(0L)
    private val pendingFlow = MutableStateFlow(0)
    private val previewSizeFlow = MutableStateFlow(Size(1440, 1080))
    private val scanFlow = MutableStateFlow<Scan?>(null)

    val lenses get() = catalog.lenses
    val specs get() = catalog.specs
    val activeLensIndex: StateFlow<Int> = activeFlow.asStateFlow()
    val aeAfLocked: StateFlow<Boolean> = lockedFlow.asStateFlow()
    val liveVideoBytesEstimate: StateFlow<Long> = liveBytesFlow.asStateFlow()
    val pendingWriteCount: StateFlow<Int> = pendingFlow.asStateFlow()
    val previewSize: StateFlow<Size> = previewSizeFlow.asStateFlow()
    val scan: StateFlow<Scan?> = scanFlow.asStateFlow()

    private var settings = SettingsState()
    private var openDepth: ((String) -> DepthEngine.Shared?)? = null
    private var shared: DepthEngine.Shared? = null
    private sealed interface Device {
        data object Closed : Device
        class Opening(val callback: DeviceCallback) : Device
        class Open(val callback: DeviceCallback, val camera: CameraDevice) : Device
        class Closing(val callback: DeviceCallback, var next: Next) : Device
    }

    private enum class Next { StayClosed, Reopen }

    private sealed interface Stream {
        data object Idle : Stream
        class Configuring : Stream
        class Still(val session: CameraCaptureSession, val keepStill: Boolean) : Stream
        class Starting(val rec: Recording) : Stream
        class Video(val session: CameraCaptureSession, val rec: Recording) : Stream
        class Draining(val rec: Recording, val cancel: Boolean, var closing: CameraCaptureSession?) : Stream {
            val waiters = mutableListOf<(VideoRecord?) -> Unit>()
        }
    }

    private var hardware: Device = Device.Closed
    private var stream: Stream = Stream.Idle
    private val device get() = (hardware as? Device.Open)?.camera
    private val session get() = when (val current = stream) {
        is Stream.Still -> current.session
        is Stream.Video -> current.session
        else -> null
    }
    private val recording get() = when (val current = stream) {
        is Stream.Starting -> current.rec
        is Stream.Video -> current.rec
        is Stream.Draining -> current.rec
        else -> null
    }

    private var texture: SurfaceTexture? = null
    private var viewLong = 1080
    private var previewSurface: Surface? = null
    private var rawReader: ImageReader? = null
    private var stillReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    private var afRegions: Array<MeteringRectangle>? = null
    private var aeRegions: Array<MeteringRectangle>? = null
    private var aeLocked = false
    private var lastResult: CaptureResult? = null
    private val closeWaiters = mutableListOf<() -> Unit>()
    private val shots = HashMap<Long, Shot>()
    private val inflight = mutableSetOf<Shot>()
    private val orphans = HashMap<Long, MutableList<ImagePart>>()
    private val rawPool = RawPool(MAX_PENDING)

    private val lens get() = lenses.getOrNull(activeFlow.value)
    private val wantsDepth get() = openDepth != null && activeFlow.value == mainLens && analysisLimit.current() == AnalysisLevel.HIGH

    private inner class DeviceCallback(val id: String) : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if ((hardware as? Device.Opening)?.callback !== this) return camera.close()
            hardware = Device.Open(this, camera)
            configureIfReady()
        }

        override fun onDisconnected(camera: CameraDevice) {
            if (device === camera || (hardware as? Device.Opening)?.callback === this) {
                if (shared != null && texture != null && recording == null) fallback() else closeDevice()
            }
            camera.close()
        }

        override fun onError(camera: CameraDevice, error: Int) = onDisconnected(camera)

        override fun onClosed(camera: CameraDevice) {
            val closing = hardware as? Device.Closing ?: return
            if (closing.callback !== this) return
            releaseCamera()
            closeWaiters.toList().also { closeWaiters.clear() }.forEach { it() }
            if (closing.next == Next.Reopen) ensureOpen()
        }
    }

    private val previewCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                if (session !== this@CameraEngine.session) return
                val physical = CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID
                val first = firstPreview
                if (first?.request?.tag != request.tag || first?.get(physical) != result.get(physical)) firstPreview = result
                lastResult = result
                updateDepth(result)
            }
        }

    private fun updateDepth(result: CaptureResult) {
        val depth = shared
        val idle = inflight.isEmpty() && recording == null
        if (depth == null) {
            if (idle && !lockedFlow.value && wantsDepth) closeDevice(Next.Reopen)
            return
        }
        if (!depth.running) return
        if (idle && (depth.lost || (analysisLimit.current() ?: AnalysisLevel.LOW) == AnalysisLevel.LOW)) return closeDevice(Next.Reopen)
        try {
            val image = depth.update(yuvReader == null) ?: return
            val time = depth.cameraTime
            if (!analysisHandler.post { image.use { analyze(it, result, time) } }) image.close()
        } catch (e: Exception) {
            Log.w(TAG, "Depth update failed", e)
            if (inflight.isEmpty()) fallback()
        }
    }

    private val videoCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult,
            ) {
                val rec = when (val current = stream) {
                    is Stream.Video -> current.rec.takeIf { current.session === session }
                    is Stream.Draining -> current.rec.takeIf { current.closing === session }
                    else -> null
                } ?: return
                lastResult = result
                val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                rec.encoder.frame(
                    ts,
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L,
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                    result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                )
                if (rec.retry != null) {
                    rec.retry = null
                    result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { rec.physicalId = it }
                    rec.onStarted()
                }
            }
        }

    private val tick =
        object : Runnable {
            override fun run() {
                val rec = recording ?: return
                liveBytesFlow.value = rec.encoder.written.get()
                handler.postDelayed(this, 500)
            }
        }

    private val onRaw = ImageReader.OnImageAvailableListener { reader ->
        val image = runCatching { reader.acquireNextImage() }.getOrNull() ?: return@OnImageAvailableListener
        image.use {
            val ts = it.timestamp
            val plane = it.planes[0]
            val copy = rawPool.copy(plane.buffer)
            if (copy == null) {
                handler.post { if (reader === rawReader) shots[ts]?.let { shot -> fail(shot, "Still saving photos. Try again.") } }
                return@OnImageAvailableListener
            }
            val part = RawPart(copy, it.width, it.height, plane.rowStride, it.format)
            if (!handler.post { if (reader === rawReader) deliver(ts, part) else rawPool.release(copy) }) rawPool.release(copy)
        }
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
            handler.post { if (reader === stillReader) deliver(ts, part) }
        }

    private val onYuv =
        ImageReader.OnImageAvailableListener { reader ->
            val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return@OnImageAvailableListener
            image.use {
                val preview = firstPreview ?: return@use
                val index = activeFlow.value
                if (preview.request.tag is Int && preview.request.tag != index) return@use
                if (it.timestamp < (preview.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L)) return@use
                analyze(it, preview, it.timestamp)
            }
        }

    private fun analyze(image: Image, preview: CaptureResult, time: Long) {
        val y = image.planes[0]
        val score = NativeBridge.scoreSharpnessLuma(y.buffer, image.width, image.height, y.rowStride)
        synchronized(sharpness) {
            sharpTimes[nextScore] = time
            sharpness[nextScore] = score
            nextScore = (nextScore + 1) % sharpness.size
        }
        val current = tracker ?: return
        val physical = preview.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
        val camera = if (physical == null) activeFlow.value else specs.indexOfFirst { it.physicalId == physical }
        if (camera < 0) return
        try {
            current.accept(y.buffer, image.width, image.height, y.rowStride, time, camera, sensorRotation, sensorAspect, analysisLimit.current())
        } catch (_: java.io.IOException) {
            tracker = null
            runCatching { current.close() }
        }
    }

    internal fun startTracking(files: SessionFiles, depth: ((String) -> DepthEngine.Shared?)?) {
        handler.post { openDepth = depth }
        analysisHandler.post {
            runCatching { tracker?.close() }
            tracker = FrameTracker(files.tracks, scanFlow)
        }
    }

    internal suspend fun stopTracking() = suspendCoroutine<Unit> { done ->
        handler.post { openDepth = null }
        analysisHandler.post {
            runCatching { tracker?.close() }
            tracker = null
            done.resume(Unit)
        }
    }

    fun probeCamerasAsync() {
        handler.post { probe() }
    }

    suspend fun initialCameraId(): String? = suspendCoroutine { continuation ->
        handler.post {
            if (lenses.isEmpty()) probe()
            continuation.resume(lens?.cameraId)
        }
    }

    fun preWarmOpen() {
        handler.post {
            if (lenses.isEmpty()) probe()
            ensureOpen()
            handler.postDelayed({ if (texture == null) closeDevice() }, 3000)
        }
    }

    fun attachPreviewTexture(texture: SurfaceTexture, viewLong: Int, settings: SettingsState) {
        handler.post {
            if (texture.isReleased || recording != null) return@post
            this.settings = settings
            this.viewLong = viewLong.coerceAtLeast(640)
            if (this.texture !== texture) {
                closeSession()
                previewSurface?.release()
                previewSurface = null
                this.texture = texture
            }
            if (lenses.isEmpty()) probe()
            ensureOpen()
        }
    }

    suspend fun switchLens(index: Int): String? = suspendCoroutine { continuation ->
        handler.post {
            val previous = activeFlow.value
            if (recording != null || pendingFlow.value != 0 || index !in lenses.indices || index == previous || texture == null) {
                return@post continuation.resume(null)
            }
            activeFlow.value = index
            scanFlow.value = null
            clearFocus()
            if (lens?.cameraId == device?.id && (shared != null || wantsDepth)) {
                closeDevice(Next.Reopen)
            } else if (lens?.cameraId == device?.id && stream is Stream.Still) {
                if (!setRepeating()) {
                    activeFlow.value = previous
                    return@post continuation.resume(null)
                }
            } else {
                ensureOpen()
                if (hardware == Device.Closed) {
                    activeFlow.value = previous
                    return@post continuation.resume(null)
                }
            }
            continuation.resume(lens?.cameraId)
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
            val c = catalog.chars(d.id) ?: return@post
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val x = normX.coerceIn(0f, 1f)
            val y = normY.coerceIn(0f, 1f)
            val (pu, pv) =
                when (c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) {
                    90 -> y to 1f - x
                    180 -> 1f - x to 1f - y
                    270 -> 1f - y to x
                    else -> x to y
                }
            val preview = previewSizeFlow.value
            val ratio = preview.width.toFloat() * active.height() / (preview.height.toFloat() * active.width())
            val u = 0.5f + (pu - 0.5f) * min(1f, ratio)
            val v = 0.5f + (pv - 0.5f) * min(1f, 1f / ratio)
            val side = (min(active.width(), active.height()) * 0.12f).toInt().coerceAtLeast(16)
            val left = ((u * active.width()).toInt() - side / 2).coerceIn(0, active.width() - side)
            val top = ((v * active.height()).toInt() - side / 2).coerceIn(0, active.height() - side)
            val rect = arrayOf(MeteringRectangle(left, top, side, side, MeteringRectangle.METERING_WEIGHT_MAX - 1))
            handler.removeCallbacksAndMessages(focusToken)
            afRegions = rect.takeIf { (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 }
            aeRegions = rect.takeIf { (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0 }
            aeLocked = false
            lockedFlow.value = lockAeAf
            if (lockAeAf) shared?.pause()
            setRepeating()
            val trigger = request(d, c) ?: return@post
            trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            if (recording == null) trigger.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            runCatching { s.capture(trigger.build(), if (recording != null) videoCallback else null, handler) }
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
            val c = catalog.chars(d.id) ?: return@post
            request(d, c)?.let { b ->
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                runCatching { session?.capture(b.build(), if (recording != null) videoCallback else null, handler) }
            }
            setRepeating()
            if (stream is Stream.Still) resumeDepth()
        }
    }

    fun captureStill(
        files: SessionFiles,
        nextIndex: () -> Int,
        settings: SettingsState,
        captureOrientationDeg: Int,
        gravity3: FloatArray,
        angularVel: Float,
        ambientCct: Float,
        onQueued: () -> Unit,
        onSaved: (ShotRecord) -> Unit,
        onError: (String) -> Unit,
    ) {
        if (pendingFlow.value >= MAX_PENDING) return onError("Still saving photos. Try again.")
        pendingFlow.update { it + 1 }
        handler.post {
            if (texture == null || recording != null) {
                pendingFlow.update { it - 1 }
                return@post onError(if (texture == null) "The camera is not ready" else "Stop the video to take a photo")
            }
            val shot = Shot(files, captureOrientationDeg, nextIndex, settings, gravity3, angularVel, ambientCct, onQueued, onSaved, onError)
            this.settings = settings
            inflight += shot
            handler.postDelayed({ if (shot.assembly == Assembly.Queued) fail(shot, "Camera is not ready") }, shot, 4000)
            handler.postDelayed({ fail(shot, "The photo timed out") }, shot, 15000)
            ensureOpen()
        }
    }

    fun startVideo(
        files: SessionFiles,
        videoIndex: Int,
        settings: SettingsState,
        captureOrientationDeg: Int,
        onStarted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        handler.post {
            val d = device
            val l = lens
            if (d == null || texture == null || l == null || stream !is Stream.Still) return@post onError("The camera is not ready")
            if (inflight.isNotEmpty()) return@post onError("Wait for the photo to finish")
            val c = catalog.chars(d.id) ?: return@post onError("The camera is not ready")
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return@post onError("The camera is not ready")
            val modes = runCatching { videoModes(c, map, settings) }.getOrNull()
            if (modes.isNullOrEmpty()) return@post onError("This video mode is not supported")
            this.settings = settings
            val attempts = modes.iterator()
            val orientation = c.orientation(captureOrientationDeg)
            val name = "v%03d".format(Locale.US, videoIndex)
            val file = files.video(name).apply { parentFile?.mkdirs() }
            val frames = files.frames(name)
            val preview = files.preview(name).apply { parentFile?.mkdirs() }
            fun next() {
                val tex = texture
                if (device !== d || tex == null) return onError("The camera closed")
                while (attempts.hasNext()) {
                    val mode = attempts.next()
                    val encoder = try {
                        VideoEncoder(mode.codec.name, mode.format(settings.shortGop), file, frames, orientation, encoderHandler, ::encoderFailure)
                    } catch (_: Exception) {
                        file.delete()
                        frames.delete()
                        continue
                    }
                    val rec = Recording(
                        name, file, frames, preview, encoder, mode, d.id, l.physicalId, orientation,
                        settings.previewSize.pixels, ::next, onStarted, onError,
                    )
                    return configureVideo(d, c, map, tex, rec)
                }
                onError("Could not start the video")
                configureIfReady()
            }
            closeSession()
            closeReaders()
            next()
        }
    }

    suspend fun stopVideo(cancel: Boolean): VideoRecord? = suspendCoroutine { continuation ->
        handler.post {
            when (val current = stream) {
                is Stream.Starting -> {
                    stream = Stream.Idle
                    current.rec.release()
                    configureIfReady()
                    continuation.resume(null)
                }

                is Stream.Video -> beginStop(current.rec, cancel).waiters.add(continuation::resume)

                is Stream.Draining -> current.waiters.add(continuation::resume)

                else -> continuation.resume(null)
            }
        }
    }

    suspend fun waitForPendingWrites(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }) {
        suspendCoroutine<Unit> { c -> handler.post { c.resume(Unit) } }
        var total = pendingFlow.value
        pendingFlow.first { left ->
            total = max(total, left)
            onProgress(total - left, total)
            left == 0
        }
    }

    suspend fun closeCamera() = suspendCoroutine<Unit> { c ->
        handler.post {
            texture = null
            closeDevice { c.resume(Unit) }
        }
    }

    suspend fun shutdown() {
        closeCamera()
        workers.shutdown()
        listOf(ioHandler, analysisHandler, encoderHandler, handler).forEach { it.looper.quitSafely() }
    }

    private fun probe() {
        mainLens = catalog.probe()
        activeFlow.value = mainLens
    }

    private fun ensureOpen() {
        val target = lens?.cameraId ?: return
        when (val current = hardware) {
            is Device.Open -> if (current.camera.id == target) return configureIfReady() else closeDevice(Next.Reopen)

            is Device.Opening -> if (current.callback.id != target) closeDevice(Next.Reopen)

            is Device.Closing -> current.next = Next.Reopen

            Device.Closed -> {
                val callback = DeviceCallback(target)
                hardware = Device.Opening(callback)
                if (wantsDepth) {
                    shared = runCatching { openDepth?.invoke(target) }.onFailure {
                        Log.w(TAG, "Depth unavailable", it)
                    }.getOrNull()
                    if (shared == null) openDepth = null
                }
                try {
                    val wrapped = shared?.camera?.createARDeviceStateCallback(callback, handler) ?: callback
                    manager.openCamera(target, cameraExecutor, wrapped)
                } catch (_: SecurityException) {
                    releaseCamera()
                    failInflight("Camera access is off")
                } catch (_: Exception) {
                    val retry = shared != null
                    releaseCamera()
                    if (retry) {
                        openDepth = null
                        return ensureOpen()
                    }
                    failInflight("The camera is not available")
                }
            }
        }
    }

    private fun releaseCamera() {
        shared?.close()
        shared = null
        hardware = Device.Closed
    }

    private fun fallback() {
        openDepth = null
        closeDevice(Next.Reopen)
    }

    private fun resumeDepth() {
        val depth = shared ?: return
        if (depth.running || lockedFlow.value) return
        try {
            depth.resume()
            depth.camera.setCaptureCallback(previewCallback, handler)
            runReady()
        } catch (e: Exception) {
            Log.w(TAG, "Shared camera failed", e)
            fallback()
        }
    }

    private fun closeDevice(next: Next = Next.StayClosed, onClosed: (() -> Unit)? = null) {
        when (val current = stream) {
            is Stream.Starting -> {
                stream = Stream.Idle
                current.rec.release()
                current.rec.onError("The camera closed")
            }

            is Stream.Video -> {
                beginStop(current.rec, false)
                current.rec.onError("The camera closed")
            }

            else -> closeSession()
        }
        inflight.toList().forEach {
            if (next != Next.Reopen || it.assembly != Assembly.Queued) fail(it, "The camera closed")
        }
        clearFocus()
        closeReaders()
        lastResult = null
        if (hardware == Device.Closed) {
            onClosed?.invoke()
            return
        }
        if (onClosed != null) closeWaiters.add(onClosed)
        when (val current = hardware) {
            is Device.Open -> {
                hardware = Device.Closing(current.callback, next)
                current.camera.close()
            }

            is Device.Opening -> hardware = Device.Closing(current.callback, next)

            is Device.Closing -> current.next = next

            Device.Closed -> Unit
        }
    }

    private fun closeSession() {
        val current = stream
        if (current is Stream.Draining) return
        shared?.pause()
        val old = session
        stream = Stream.Idle
        runCatching { old?.close() }
    }

    private fun closeReaders() {
        firstPreview = null
        rawReader?.let { ioHandler.post { it.close() } }
        stillReader?.let { ioHandler.post { it.close() } }
        val reader = yuvReader
        if (reader != null || shared != null) {
            analysisHandler.post {
                reader?.close()
                tracker?.reset()
                synchronized(sharpness) {
                    sharpTimes.fill(0)
                    sharpness.fill(0f)
                }
            }
        }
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
        if (d.id != l.cameraId) return ensureOpen()
        if (stream is Stream.Still) {
            if (shared?.running != false || lockedFlow.value) runReady()
            return
        }
        if (stream != Stream.Idle || tex.isReleased) return
        val c = catalog.chars(d.id) ?: return
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        sensorRotation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val aspect = if (active != null && active.height() > 0) active.width().toFloat() / active.height() else 4f / 3f
        sensorAspect = aspect
        val previews = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
        val preview = pick(previews, aspect, viewLong, 1920 * 1440)
        val compact = pick(previews, aspect, 960, 1280 * 960)
        val sizes = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
        val analysis = sizes.takeIf { it.isNotEmpty() }?.let { pick(it, aspect, 640, 960 * 720) }
        val small = sizes.filter { it.width <= 480 }.maxByOrNull { it.width * it.height }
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
                for (still in stillFormats) {
                    for (yuv in listOf(analysis, small, null)) {
                        add(Plan(preview, yuv, rawFmt, still?.first, still?.second == true))
                    }
                }
                if (rawFmt != null) add(Plan(compact, null, rawFmt, stillFormats.last()?.first, false))
                for (yuv in listOf(analysis, small, null)) add(Plan(compact, yuv, null, ImageFormat.JPEG, false))
                add(Plan(compact, null, null, null, false))
            }.distinct()
        closeSession()
        attemptStill(d, map, aspect, plans, 0, keep)
    }

    private fun attemptStill(
        d: CameraDevice,
        map: StreamConfigurationMap,
        aspect: Float,
        plans: List<Plan>,
        index: Int,
        keep: Boolean,
    ) {
        val tex = texture ?: return
        if (device !== d || tex.isReleased) return
        closeReaders()
        val plan = plans.getOrNull(index)
        if (plan == null) {
            stream = Stream.Idle
            return failInflight("The camera is not ready")
        }
        val depth = shared
        fun next() {
            if (depth == null) return attemptStill(d, map, aspect, plans, index + 1, keep)
            if (plan.yuv == null) return fallback()
            attemptStill(d, map, aspect, listOf(plan.copy(yuv = null)), 0, keep)
        }
        val outputs = try {
            val preview = setPreview(tex, plan.preview)
            rawReader = plan.raw?.let { f -> reader(map.getOutputSizes(f).maxBy { it.width * it.height }, f, 3, onRaw, ioHandler) }
            stillReader = plan.still?.let { f -> reader(stillSize(map.getOutputSizes(f), aspect), f, 3, onStill, ioHandler) }
            yuvReader = plan.yuv?.let { reader(it, ImageFormat.YUV_420_888, 4, onYuv, analysisHandler) }
            depth?.camera?.setAppSurfaces(d.id, listOfNotNull(preview, yuvReader?.surface))
            listOfNotNull(
                OutputConfiguration(preview),
                yuvReader?.let { OutputConfiguration(it.surface) },
                stillReader?.let { OutputConfiguration(it.surface).apply { if (plan.hdr) dynamicRangeProfile = DynamicRangeProfiles.HLG10 } },
                rawReader?.let { OutputConfiguration(it.surface) },
            ) + depth?.camera?.arCoreSurfaces.orEmpty().map { OutputConfiguration(it) }
        } catch (_: Exception) {
            return next()
        }
        val configuring = Stream.Configuring()
        stream = configuring
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d || stream !== configuring) {
                        s.close()
                        return
                    }
                    stream = Stream.Still(s, stillReader != null && (keep || rawReader == null))
                    if (!setRepeating()) {
                        closeSession()
                        return next()
                    }
                    if (depth == null || lockedFlow.value) {
                        runReady()
                    } else {
                        handler.postDelayed({
                            if (session === s && !depth.running && !lockedFlow.value) fallback()
                        }, 2000)
                    }
                }

                override fun onActive(s: CameraCaptureSession) {
                    if (session === s) resumeDepth()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (stream === configuring) next()
                }
            }
        try {
            val wrapped = depth?.camera?.createARSessionStateCallback(callback, handler) ?: callback
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor, wrapped)
            if (!runCatching { d.isSessionConfigurationSupported(config) }.getOrDefault(true)) return next()
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "still session failed", e)
            next()
        }
    }

    private fun runReady() {
        val deadline = SystemClock.uptimeMillis() + 300
        inflight.filter { it.assembly == Assembly.Queued }.forEach {
            it.assembly = Assembly.CheckingSharpness
            gate(it, deadline)
        }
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
            d.createCaptureRequest(if (rec != null || shared != null) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                if (rec != null) {
                    addTarget(rec.encoder.input)
                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, rec.mode.range)
                } else {
                    yuvReader?.let { addTarget(it.surface) }
                    shared?.camera?.arCoreSurfaces?.forEach(::addTarget)
                }
                applyCommon(this, c, rec != null)
            }
        }.getOrNull()
    }

    private fun setRepeating(): Boolean {
        val s = session ?: return false
        if (shared?.running == true) return true
        val d = device ?: return false
        val c = catalog.chars(d.id) ?: return false
        val b = request(d, c) ?: return false
        b.setTag(activeFlow.value)
        return runCatching { s.setRepeatingRequest(b.build(), if (recording != null) videoCallback else previewCallback, handler) }.isSuccess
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
        if (c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, lens?.zoomRatio ?: 1f)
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
        val sweep = video && settings.lockExposureOnSweep
        if (c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked || sweep)
        if (c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true) b.set(CaptureRequest.CONTROL_AWB_LOCK, sweep)
    }

    private fun gate(
        shot: Shot,
        deadline: Long,
    ) {
        if (shot.assembly != Assembly.CheckingSharpness) return
        val analyzing = yuvReader != null || shared?.running == true
        if (analyzing && shot.settings.blurGate && shot.angularVel >= 0.08f && SystemClock.uptimeMillis() < deadline && !sharpNow()) {
            handler.postDelayed({ gate(shot, deadline) }, shot, 15)
            return
        }
        try {
            fire(shot)
        } catch (e: Exception) {
            captureFailed(shot, e.message ?: "The photo failed")
        }
    }

    private fun captureFailed(shot: Shot, message: String) {
        val parts = shot.assembly as? Assembly.Awaiting
        if (shared == null || inflight.size != 1 || parts?.timestamp != null) return fail(shot, message)
        shot.assembly = Assembly.Queued
        fallback()
    }

    private fun fire(shot: Shot) {
        val d = device
        val s = session
        val l = lens
        val c = d?.let { catalog.chars(it.id) }
        val preview = previewSurface
        if (d == null || s == null || l == null || c == null || preview == null) return fail(shot, "The camera is not ready")
        val raw = rawReader?.surface
        val still = stillReader?.surface
        if (raw == null && still == null) return fail(shot, "No supported photo format")
        val parts = Assembly.Awaiting(
            d.id,
            l.physicalId,
            c.orientation(shot.captureOrientationDeg),
            (stream as? Stream.Still)?.keepStill == true,
            raw?.let { Slot.Waiting(it) } ?: Slot.Absent,
            still?.let { Slot.Waiting(it) } ?: Slot.Absent,
        )
        shot.assembly = parts
        val b =
            runCatching { d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE) }.getOrNull()
                ?: return fail(shot, "The camera is not ready")
        b.addTarget(preview)
        listOfNotNull(yuvReader?.surface, raw, still).forEach(b::addTarget)
        val depth = shared?.takeIf { it.running }
        depth?.camera?.arCoreSurfaces?.forEach(b::addTarget)
        applyCommon(b, c, false)
        b.set(CaptureRequest.JPEG_ORIENTATION, parts.orientation)
        b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
        if (c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES)?.contains(CameraMetadata.STATISTICS_OIS_DATA_MODE_ON) == true) {
            b.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, CameraMetadata.STATISTICS_OIS_DATA_MODE_ON)
        }
        if (shot.settings.blurGate && shot.angularVel.isFinite()) shorten(b, c, shot.angularVel)
        val callback =
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long,
                ) {
                    if (shot.assembly !== parts) return
                    parts.depthPass = depth?.onShutter(timestamp)
                    parts.timestamp = timestamp
                    shots[timestamp] = shot
                    orphans.remove(timestamp)?.forEach { attach(parts, it) }
                    shot.onQueued()
                    complete(shot)
                }

                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    if (shot.assembly !== parts) return
                    parts.result = result
                    if (depth != null) updateDepth(result)
                    complete(shot)
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure,
                ) {
                    if (shot.assembly === parts) captureFailed(shot, "The photo failed")
                }

                override fun onCaptureBufferLost(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    target: Surface,
                    frameNumber: Long,
                ) {
                    if (shot.assembly !== parts) return
                    if (target === (parts.raw as? Slot.Waiting)?.surface) parts.raw = Slot.Absent
                    if (target === (parts.still as? Slot.Waiting)?.surface) parts.still = Slot.Absent
                    complete(shot)
                }
            }
        s.capture(b.build(), callback, handler)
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

    private fun release(part: ImagePart) {
        if (part is RawPart) rawPool.release(part.buffer)
    }

    private fun deliver(ts: Long, part: ImagePart) {
        val shot = shots[ts]
        if (shot == null) {
            if (inflight.none { (it.assembly as? Assembly.Awaiting)?.let { a -> a.timestamp == null } == true }) return release(part)
            orphans.getOrPut(ts) {
                handler.postDelayed({ orphans.remove(ts)?.forEach(::release) }, 3000)
                mutableListOf()
            }.add(part)
            return
        }
        val parts = shot.assembly as? Assembly.Awaiting ?: return release(part)
        attach(parts, part)
        complete(shot)
    }

    private fun attach(parts: Assembly.Awaiting, part: ImagePart) {
        when (part) {
            is RawPart -> if (parts.raw is Slot.Waiting) parts.raw = Slot.Ready(part) else release(part)
            is StillPart -> if (parts.still is Slot.Waiting) parts.still = Slot.Ready(part)
        }
    }

    private fun retire(shot: Shot) {
        handler.removeCallbacksAndMessages(shot)
        (shot.assembly as? Assembly.Awaiting)?.timestamp?.let { shots.remove(it) }
        shot.assembly = Assembly.Retired
        inflight -= shot
        if (inflight.isEmpty()) {
            orphans.values.forEach { it.forEach(::release) }
            orphans.clear()
        }
    }

    private fun complete(shot: Shot) {
        val parts = shot.assembly as? Assembly.Awaiting ?: return
        val result = parts.result ?: return
        val ts = parts.timestamp ?: return
        if (parts.raw is Slot.Waiting || parts.still is Slot.Waiting) return
        if (parts.raw !is Slot.Ready && (!parts.keepStill || parts.still !is Slot.Ready)) return fail(shot, "The photo data was lost")
        val index = shot.nextIndex()
        val blur = blurScoreAt(ts)
        val physical = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID) ?: parts.physicalId
        val lensIndex = specs.indexOfFirst { it.physicalId == physical }
        val tracking = tracker?.nearest(ts, lensIndex)
        retire(shot)
        workers.execute {
            try {
                val c = catalog.chars(physical) ?: catalog.chars(parts.cameraId) ?: error("Camera info is missing")
                val record = writePhoto(shot, index, parts, result, c, blur) {
                    tracker?.nearest(ts, lensIndex) ?: tracking
                }
                main.post { shot.onSaved(record) }
            } catch (e: Exception) {
                shot.onError(e.message ?: "Could not save the photo")
            } finally {
                (parts.raw as? Slot.Ready)?.value?.let(::release)
                main.post { pendingFlow.update { it - 1 } }
            }
        }
    }

    private fun fail(shot: Shot, message: String) {
        if (shot.assembly == Assembly.Retired) return
        val parts = shot.assembly as? Assembly.Awaiting
        (parts?.raw as? Slot.Ready)?.value?.let(::release)
        retire(shot)
        pendingFlow.update { it - 1 }
        shot.onError(message)
    }

    private fun failInflight(message: String) {
        inflight.toList().forEach { fail(it, message) }
    }

    private fun sharpNow(): Boolean = synchronized(sharpness) {
        val last = (nextScore + sharpness.lastIndex) % sharpness.size
        if (sharpTimes[last] == 0L) return true
        var best = 0f
        for (i in 0 until 6) best = max(best, sharpness[(last + sharpness.size - i) % sharpness.size])
        sharpness[last] >= best * 0.85f
    }

    private fun blurScoreAt(ts: Long): Float? = synchronized(sharpness) {
        val nearby = sharpTimes.indices.filter { sharpTimes[it] != 0L && abs(sharpTimes[it] - ts) <= 200_000_000L }
        val nearest = nearby.minByOrNull { abs(sharpTimes[it] - ts) } ?: return null
        val best = nearby.maxOf { sharpness[it] }
        if (best <= 0f) return null
        (1f - sharpness[nearest] / best).coerceIn(0f, 1f)
    }

    private fun retryVideo(rec: Recording) {
        val retry = rec.retry ?: return
        handler.removeCallbacks(tick)
        closeSession()
        rec.release()
        retry()
    }

    private fun configureVideo(
        d: CameraDevice,
        c: CameraCharacteristics,
        map: StreamConfigurationMap,
        tex: SurfaceTexture,
        rec: Recording,
    ) {
        val starting = Stream.Starting(rec)
        stream = starting
        val size = rec.mode.size
        val tenBit = rec.mode.tenBit
        val outputs = try {
            val previewSizes = map.getOutputSizes(SurfaceTexture::class.java).orEmpty()
            val area = min(size.width * size.height, 1920 * 1080)
            val preview = setPreview(tex, pick(previewSizes, size.width.toFloat() / size.height, viewLong, area))
            val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            val constraints = if (tenBit) profiles?.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10) else null
            val standardOk = constraints.isNullOrEmpty() || DynamicRangeProfiles.STANDARD in constraints
            listOf(
                OutputConfiguration(preview).apply { if (tenBit && !standardOk) dynamicRangeProfile = DynamicRangeProfiles.HLG10 },
                OutputConfiguration(rec.encoder.input).apply {
                    timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR
                    if (tenBit) dynamicRangeProfile = DynamicRangeProfiles.HLG10
                },
            )
        } catch (_: Exception) {
            return retryVideo(rec)
        }
        val callback =
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== d || stream !== starting) {
                        s.close()
                        return
                    }
                    if (runCatching { rec.encoder.start() }.isFailure) {
                        s.close()
                        return retryVideo(rec)
                    }
                    stream = Stream.Video(s, rec)
                    liveBytesFlow.value = 0L
                    if (!setRepeating()) return retryVideo(rec)
                    handler.postDelayed(tick, 500)
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (stream === starting) retryVideo(rec)
                }

                override fun onClosed(s: CameraCaptureSession) {
                    val draining = stream as? Stream.Draining ?: return
                    if (draining.closing === s) drain(draining)
                }
            }
        val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor, callback)
        if (!runCatching { d.isSessionConfigurationSupported(config) }.getOrDefault(true)) return retryVideo(rec)
        try {
            d.createCaptureSession(config)
        } catch (e: Exception) {
            Log.w(TAG, "video session failed", e)
            retryVideo(rec)
        }
    }

    private fun encoderFailure(encoder: VideoEncoder, e: Exception) {
        handler.post {
            val rec = recording ?: return@post
            if (rec.encoder !== encoder || stream is Stream.Draining) return@post
            if (rec.retry != null) return@post retryVideo(rec)
            beginStop(rec, true)
            rec.onError(e.message ?: "The video encoder failed")
        }
    }

    private fun beginStop(rec: Recording, cancel: Boolean): Stream.Draining {
        handler.removeCallbacks(tick)
        val current = checkNotNull(session)
        val draining = Stream.Draining(rec, cancel, current)
        stream = draining
        handler.postDelayed({ drain(draining) }, draining, 3000)
        runCatching { current.stopRepeating() }
        runCatching { current.close() }
        return draining
    }

    private fun drain(draining: Stream.Draining) {
        if (stream !== draining || draining.closing == null) return
        draining.closing = null
        handler.removeCallbacksAndMessages(draining)
        val rec = draining.rec
        rec.encoder.drain { frames ->
            ioHandler.post {
                if (frames != null && !draining.cancel) writeVideoPreview(rec.file, rec.previewPixels, rec.previewFile)
                handler.post { completeStop(rec, frames) }
            }
        }
    }

    private fun completeStop(rec: Recording, frames: VideoFrames?) {
        val draining = stream as? Stream.Draining ?: return
        if (draining.rec !== rec) return
        stream = Stream.Idle
        liveBytesFlow.value = 0L
        val record =
            if (frames != null && !draining.cancel) {
                VideoRecord(
                    id = rec.name,
                    startNs = frames.startNs,
                    endNs = frames.endNs,
                    cameraId = rec.cameraId,
                    physicalId = rec.physicalId,
                    videoPath = rec.file.path,
                    framesMetaPath = rec.framesFile.path,
                    previewPath = rec.previewFile.takeIf { it.isFile }?.path,
                    width = rec.mode.size.width,
                    height = rec.mode.size.height,
                    fps = rec.mode.range.upper,
                    bitDepth = if (rec.mode.tenBit) 10 else 8,
                    mime = rec.mode.mime,
                    orientationDeg = rec.orientation,
                    bytes = rec.file.length() + rec.framesFile.length() + rec.previewFile.length(),
                    frameCount = frames.count,
                    unmatchedFrames = frames.unmatched,
                )
            } else {
                rec.file.delete()
                rec.framesFile.delete()
                rec.previewFile.delete()
                if (!draining.cancel) rec.onError("The video could not be saved")
                null
            }
        draining.waiters.forEach { it(record) }
        configureIfReady()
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
                matching.filter { max(it.width, it.height) >= settings.previewSize.pixels }.minByOrNull { it.width * it.height } ?: largest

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

    private fun CameraCharacteristics.orientation(captureOrientationDeg: Int) = ((get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) + captureOrientationDeg) % 360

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

    private companion object {
        const val TAG = "ParaleCamera"
        const val MAX_PENDING = 3
        const val BLUR_RAD = 0.001
    }
}
