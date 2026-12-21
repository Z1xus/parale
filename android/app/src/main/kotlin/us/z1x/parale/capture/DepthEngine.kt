package us.z1x.parale.capture

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.DepthRecord
import us.z1x.parale.core.SessionFiles
import us.z1x.parale.core.writeAtomic

class DepthEngine(
    private val context: Context,
) {
    private val tracking = MutableStateFlow(false)
    private val io = Executors.newSingleThreadExecutor { Thread(it, "parale-depth-io") }
    private var nv21 = ByteArray(0)
    private val main = Handler(Looper.getMainLooper())
    private sealed interface State {
        data object Idle : State
        class Prepared(val renderer: Renderer) : State
        class Running(val renderer: Renderer, val view: GLSurfaceView) : State
        data object Stopping : State
    }

    @Volatile private var state: State = State.Idle
    val isTrackingOk: StateFlow<Boolean> = tracking.asStateFlow()

    fun checkAvailability(onResult: (Boolean) -> Unit) {
        fun poll(attempt: Int) {
            val availability = runCatching { ArCoreApk.getInstance().checkAvailability(context) }.getOrNull()
            when {
                availability == null -> onResult(false)
                availability.isTransient && attempt < 25 -> main.postDelayed({ poll(attempt + 1) }, 200)
                else -> onResult(availability == ArCoreApk.Availability.SUPPORTED_INSTALLED)
            }
        }
        main.post { poll(0) }
    }

    fun prepare(
        files: SessionFiles,
        firstIndex: Int,
        onDepthSaved: (DepthRecord) -> Unit,
        onError: (String) -> Unit,
    ) {
        check(state == State.Idle)
        val session = Session(context)
        try {
            session.run {
                configure(
                    config.apply {
                        depthMode =
                            when {
                                isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
                                isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
                                else -> error("Depth is not supported")
                            }
                        planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                        focusMode = Config.FocusMode.AUTO
                        updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    },
                )
                resume()
            }
            files.planes.parentFile?.mkdirs()
            state = State.Prepared(Renderer(session, files, firstIndex, onDepthSaved, onError))
        } catch (e: Exception) {
            runCatching { session.pause() }
            runCatching { session.close() }
            throw e
        }
    }

    fun attach(view: GLSurfaceView) {
        val renderer = (state as? State.Prepared)?.renderer ?: return
        view.setEGLContextClientVersion(3)
        view.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        state = State.Running(renderer, view)
        view.setRenderer(renderer)
        view.onResume()
    }

    suspend fun stopAndExportPlanes(): Int? {
        val current = state
        val renderer = when (current) {
            is State.Prepared -> current.renderer
            is State.Running -> current.renderer
            else -> return null
        }
        state = State.Stopping
        if (current is State.Running) current.view.onPause()
        return withContext(Dispatchers.IO) {
            synchronized(renderer) { exportPlanes(renderer) }
        }
    }

    private fun exportPlanes(renderer: Renderer): Int {
        val s = renderer.session
        try {
            io.submit(Runnable {}).get()
            val planes =
                runCatching {
                    s.getAllTrackables(Plane::class.java).filter { it.trackingState != TrackingState.STOPPED && it.subsumedBy == null }
                }.getOrDefault(emptyList())
            if (planes.isNotEmpty()) {
                val file = renderer.files.planes
                val json = if (file.isFile) JSONObject(file.readText()).getJSONArray("planes") else JSONArray()
                planes.forEachIndexed { i, p ->
                    json.put(
                        JSONObject()
                            .put("pass_id", renderer.passId)
                            .put("id", i)
                            .put("type", p.type.name)
                            .put("tracking", p.trackingState.name)
                            .put("centerPose", JSONArray(renderer.localPose(p.centerPose).toList()))
                            .put("extentX", p.extentX.toDouble())
                            .put("extentZ", p.extentZ.toDouble())
                            .put("polygonXZ", JSONArray(floats(p.polygon).toList())),
                    )
                }
                writeAtomic(file, JSONObject().put("planes", json).toString())
            }
        } catch (e: Exception) {
            renderer.onError(e.message ?: "Could not save depth planes")
        } finally {
            runCatching { s.pause() }
            runCatching { s.close() }
            nv21 = ByteArray(0)
            tracking.value = false
            state = State.Idle
        }
        return maxOf(renderer.nextIndex, renderer.passId + 1)
    }

    fun shutdown() {
        main.removeCallbacksAndMessages(null)
        io.shutdown()
    }

    private fun save(
        renderer: Renderer,
        record: DepthRecord,
        depth: ByteArray,
        conf: ByteArray,
        image: Image?,
    ) {
        val depthFile = File(record.depthPath)
        val confFile = File(record.confPath)
        val color = image?.let { jpeg(it, File(depthFile.parentFile, "${record.id}.jpg")) }
        val depthBytes = gzip(depth, depthFile)
        val confBytes = if (depthBytes >= 0) gzip(conf, confFile) else -1L
        if (depthBytes < 0 || confBytes < 0) {
            depthFile.delete()
            confFile.delete()
            color?.delete()
            renderer.onError("Could not save depth frame")
            return
        }
        val total = depthBytes + confBytes + (color?.length() ?: 0L)
        renderer.onDepthSaved(record.copy(bytes = total, colorPath = color?.path))
    }

    private fun jpeg(image: Image, file: File): File? = try {
        val yuv = image.use { copyColor(it) }
        val bounds = Rect(0, 0, yuv.width, yuv.height)
        check(file.outputStream().use { yuv.compressToJpeg(bounds, 90, it) })
        file
    } catch (_: Exception) {
        file.delete()
        null
    }

    private fun copyColor(image: Image): YuvImage {
        val w = image.width
        val h = image.height
        if (nv21.size != w * h * 3 / 2) nv21 = ByteArray(w * h * 3 / 2)
        image.planes.forEachIndexed { i, plane ->
            val src = plane.buffer
            val start = src.position()
            val rowStride = plane.rowStride
            if (i == 0) {
                for (y in 0 until h) {
                    src.position(start + y * rowStride)
                    src.get(nv21, y * w, w)
                }
            } else {
                val stride = plane.pixelStride
                for (y in 0 until h / 2) {
                    val row = start + y * rowStride
                    val dst = w * h + y * w + (2 - i)
                    for (x in 0 until w / 2) nv21[dst + 2 * x] = src.get(row + stride * x)
                }
            }
        }
        return YuvImage(nv21, ImageFormat.NV21, w, h, null)
    }

    private fun gzip(
        data: ByteArray,
        out: File,
    ): Long {
        val raw = File(out.parentFile, out.name.removeSuffix(".gz") + ".tmp")
        return try {
            raw.writeBytes(data)
            NativeBridge.compressFileGzip(raw.path, out.path)
        } catch (_: java.io.IOException) {
            -1L
        } finally {
            raw.delete()
        }
    }

    private fun packed(
        image: Image,
        bytesPerPixel: Int,
    ): ByteArray {
        val plane = image.planes[0]
        val src = plane.buffer
        val row = image.width * bytesPerPixel
        val out = ByteArray(row * image.height)
        for (y in 0 until image.height) {
            src.position(y * plane.rowStride)
            src.get(out, y * row, row)
        }
        return out
    }

    private fun pose7(p: Pose) = floatArrayOf(p.tx(), p.ty(), p.tz(), p.qx(), p.qy(), p.qz(), p.qw())

    private fun floats(b: FloatBuffer): FloatArray = FloatArray(b.remaining()).also { b.duplicate().get(it) }

    private inner class Renderer(
        val session: Session,
        val files: SessionFiles,
        var nextIndex: Int,
        val onDepthSaved: (DepthRecord) -> Unit,
        val onError: (String) -> Unit,
    ) : GLSurfaceView.Renderer {
        val passId = nextIndex
        private var origin: Anchor? = null

        @Volatile private var saving = false

        private val quad = direct(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val uv = direct(FloatArray(8))
        private var program = 0
        private var texture = 0
        private var bound = false
        private var lastDepthNs = 0L
        private var lastImageNs = 0L
        private var width = 0
        private var height = 0

        fun localPose(pose: Pose) = pose7(origin?.pose?.inverse()?.compose(pose) ?: pose)

        override fun onSurfaceCreated(
            gl: GL10?,
            config: EGLConfig?,
        ) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            texture = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            program =
                GLES30.glCreateProgram().also {
                    GLES30.glAttachShader(it, shader(GLES30.GL_VERTEX_SHADER, VERTEX))
                    GLES30.glAttachShader(it, shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT))
                    GLES30.glBindAttribLocation(it, 0, "a_Position")
                    GLES30.glBindAttribLocation(it, 1, "a_TexCoord")
                    GLES30.glLinkProgram(it)
                }
            bound = false
        }

        override fun onSurfaceChanged(
            gl: GL10?,
            w: Int,
            h: Int,
        ) {
            width = w
            height = h
            GLES30.glViewport(0, 0, w, h)
            bound = false
        }

        @Synchronized
        override fun onDrawFrame(gl: GL10?) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val current = state as? State.Running ?: return
            if (current.renderer !== this) return
            val s = session
            if (!bound) {
                s.setCameraTextureName(texture)
                s.setDisplayGeometry(current.view.display?.rotation ?: 0, width, height)
                bound = true
            }
            val frame = try {
                s.update()
            } catch (e: Exception) {
                return onError(e.message ?: "ARCore stopped")
            }
            if (frame.hasDisplayGeometryChanged()) {
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad.duplicate(), Coordinates2d.TEXTURE_NORMALIZED, uv)
            }
            if (frame.timestamp == 0L) return
            GLES30.glUseProgram(program)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quad.rewind())
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, uv.rewind())
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            val camera = frame.camera
            val ok = camera.trackingState == TrackingState.TRACKING && (origin == null || origin?.trackingState == TrackingState.TRACKING)
            tracking.value = ok
            if (!ok || saving || frame.timestamp - lastDepthNs < 333_000_000L) return
            val depthImage = runCatching { frame.acquireRawDepthImage16Bits() }.getOrNull() ?: return
            try {
                val confImage = runCatching { frame.acquireRawDepthConfidenceImage() }.getOrNull() ?: return
                try {
                    if (depthImage.timestamp <= lastImageNs) return
                    if (nextIndex == passId) {
                        origin = runCatching { s.createAnchor(Pose.makeTranslation(camera.pose.translation)) }.getOrNull()
                    }
                    lastImageNs = depthImage.timestamp
                    lastDepthNs = frame.timestamp
                    val w = depthImage.width
                    val h = depthImage.height
                    val depth = packed(depthImage, 2)
                    val conf = packed(confImage, 1)
                    val ts = depthImage.timestamp
                    val k = camera.imageIntrinsics
                    val dims = k.imageDimensions
                    val sx = w.toFloat() / dims[0]
                    val sy = h.toFloat() / dims[1]
                    val f = k.focalLength
                    val c = k.principalPoint
                    val intrinsics = floatArrayOf(f[0] * sx, f[1] * sy, c[0] * sx, c[1] * sy)
                    val name = "d%04d".format(Locale.US, nextIndex++)
                    val record = DepthRecord(
                        name, ts, files.depth(name).path, files.confidence(name).path, w, h, intrinsics, localPose(camera.pose), 0L,
                        frameTimestampNs = frame.timestamp, passId = passId, cameraTimestampNs = frame.androidCameraTimestamp,
                    )
                    val color = runCatching { frame.acquireCameraImage() }.getOrNull()
                    saving = true
                    io.execute {
                        try {
                            save(this, record, depth, conf, color)
                        } finally {
                            saving = false
                        }
                    }
                } finally {
                    confImage.close()
                }
            } finally {
                depthImage.close()
            }
        }

        private fun shader(
            type: Int,
            source: String,
        ) = GLES30.glCreateShader(type).also {
            GLES30.glShaderSource(it, source)
            GLES30.glCompileShader(it)
        }

        private fun direct(values: FloatArray): FloatBuffer = ByteBuffer
            .allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(values)
            .apply { rewind() }
    }

    private companion object {
        const val VERTEX =
            "#version 300 es\nlayout(location = 0) in vec4 a_Position;\nlayout(location = 1) in vec2 a_TexCoord;\nout vec2 v_TexCoord;\n" +
                "void main() { gl_Position = a_Position; v_TexCoord = a_TexCoord; }\n"
        const val FRAGMENT =
            "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\nprecision mediump float;\n" +
                "uniform samplerExternalOES u_Texture;\nin vec2 v_TexCoord;\nout vec4 o_Color;\n" +
                "void main() { o_Color = texture(u_Texture, v_TexCoord); }\n"
    }
}
