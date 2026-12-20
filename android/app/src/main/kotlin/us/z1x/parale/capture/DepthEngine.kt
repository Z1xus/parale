package us.z1x.parale.capture

import android.content.Context
import android.media.Image
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Plane
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import us.z1x.parale.bridge.NativeBridge
import us.z1x.parale.core.DepthRecord
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class DepthEngine(
    private val context: Context,
) {
    private val tracking = MutableStateFlow(false)
    private val count = MutableStateFlow(0)
    private val bytes = MutableStateFlow(0L)
    private val io = Executors.newSingleThreadExecutor { Thread(it, "parale-depth-io") }
    private val records = mutableListOf<DepthRecord>()
    private val renderer = Renderer()
    private var view: GLSurfaceView? = null

    @Volatile private var session: Session? = null

    @Volatile private var sessionDir: File? = null

    @Volatile private var onDepthSaved: (DepthRecord) -> Unit = {}

    @Volatile private var onError: (String) -> Unit = {}

    val isTrackingOk: StateFlow<Boolean> = tracking.asStateFlow()
    val depthCount: StateFlow<Int> = count.asStateFlow()
    val depthBytes: StateFlow<Long> = bytes.asStateFlow()

    fun checkAvailability(onResult: (Boolean) -> Unit) {
        val main = Handler(Looper.getMainLooper())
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

    fun start(
        sessionDir: File,
        glSurfaceView: GLSurfaceView,
        onDepthSaved: (DepthRecord) -> Unit,
        onError: (String) -> Unit,
    ) {
        val created =
            try {
                Session(context).apply {
                    configure(
                        config.apply {
                            depthMode =
                                when {
                                    isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY) -> Config.DepthMode.RAW_DEPTH_ONLY
                                    isDepthModeSupported(Config.DepthMode.AUTOMATIC) -> Config.DepthMode.AUTOMATIC
                                    else -> Config.DepthMode.DISABLED
                                }
                            planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                            focusMode = Config.FocusMode.AUTO
                            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                        },
                    )
                    resume()
                }
            } catch (e: Exception) {
                onError(e.message ?: "ARCore is not available")
                return
            }
        File(sessionDir, "depth").mkdirs()
        synchronized(records) { records.clear() }
        count.value = 0
        bytes.value = 0L
        this.sessionDir = sessionDir
        this.onDepthSaved = onDepthSaved
        this.onError = onError
        renderer.reset()
        session = created
        if (view !== glSurfaceView) {
            view = glSurfaceView
            glSurfaceView.preserveEGLContextOnPause = true
            glSurfaceView.setEGLContextClientVersion(3)
            glSurfaceView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            glSurfaceView.setRenderer(renderer)
            glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        glSurfaceView.onResume()
    }

    fun stopAndExportPlanes(sessionDir: File): Pair<List<DepthRecord>, File?> {
        view?.onPause()
        val s = session
        session = null
        tracking.value = false
        var planesFile: File? = null
        if (s != null) {
            val planes =
                runCatching {
                    s.getAllTrackables(Plane::class.java).filter { it.trackingState != TrackingState.STOPPED && it.subsumedBy == null }
                }.getOrDefault(emptyList())
            if (planes.isNotEmpty()) {
                val json =
                    JSONArray().apply {
                        planes.forEachIndexed { i, p ->
                            put(
                                JSONObject()
                                    .put("id", i)
                                    .put("type", p.type.name)
                                    .put("tracking", p.trackingState.name)
                                    .put("centerPose", JSONArray(pose7(p.centerPose).toList()))
                                    .put("extentX", p.extentX.toDouble())
                                    .put("extentZ", p.extentZ.toDouble())
                                    .put("polygonXZ", JSONArray(floats(p.polygon).toList())),
                            )
                        }
                    }
                planesFile =
                    File(sessionDir, "depth/planes.json").apply {
                        parentFile?.mkdirs()
                        writeText(JSONObject().put("planes", json).toString())
                    }
            }
            runCatching { s.pause() }
            runCatching { s.close() }
        }
        runCatching { io.submit(Runnable {}).get(30, TimeUnit.SECONDS) }
        return synchronized(records) { records.toList() } to planesFile
    }

    private fun save(
        dir: File,
        index: Int,
        timestampNs: Long,
        width: Int,
        height: Int,
        depth: ByteArray,
        conf: ByteArray,
        intrinsics4: FloatArray,
        pose7: FloatArray,
    ) {
        val name = "d%04d".format(index)
        val depthFile = File(dir, "depth/$name.depth16.gz")
        val confFile = File(dir, "depth/$name.conf8.gz")
        val depthBytes = gzip(depth, depthFile)
        val confBytes = if (depthBytes >= 0) gzip(conf, confFile) else -1L
        if (depthBytes < 0 || confBytes < 0) {
            depthFile.delete()
            confFile.delete()
            onError("Could not save depth frame")
            return
        }
        val total = depthBytes + confBytes
        val record = DepthRecord(name, timestampNs, depthFile.path, confFile.path, width, height, intrinsics4, pose7, total)
        synchronized(records) { records += record }
        count.update { it + 1 }
        bytes.update { it + total }
        onDepthSaved(record)
    }

    private fun gzip(
        data: ByteArray,
        out: File,
    ): Long {
        val raw = File(out.parentFile, out.name.removeSuffix(".gz") + ".tmp")
        raw.writeBytes(data)
        val n = NativeBridge.compressFileGzip(raw.path, out.path)
        raw.delete()
        return if (n < 0) -1L else out.length()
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

    private inner class Renderer : GLSurfaceView.Renderer {
        private val quad = direct(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val uv = direct(FloatArray(8))
        private var program = 0
        private var texture = 0
        private var boundSession: Session? = null
        private var lastDepthNs = 0L
        private var nextIndex = 1
        private var width = 0
        private var height = 0

        fun reset() {
            lastDepthNs = 0L
            nextIndex = 1
        }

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
            boundSession = null
        }

        override fun onSurfaceChanged(
            gl: GL10?,
            w: Int,
            h: Int,
        ) {
            width = w
            height = h
            GLES30.glViewport(0, 0, w, h)
            boundSession = null
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val s = session ?: return
            if (boundSession !== s) {
                s.setCameraTextureName(texture)
                s.setDisplayGeometry(view?.display?.rotation ?: 0, width, height)
                boundSession = s
            }
            val frame = runCatching { s.update() }.getOrNull() ?: return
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
            val ok = camera.trackingState == TrackingState.TRACKING
            tracking.value = ok
            if (!ok || frame.timestamp - lastDepthNs < 333_000_000L) return
            val dir = sessionDir ?: return
            val depthImage = runCatching { frame.acquireRawDepthImage16Bits() }.getOrNull() ?: return
            try {
                val confImage = runCatching { frame.acquireRawDepthConfidenceImage() }.getOrNull() ?: return
                try {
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
                    val pose = pose7(camera.pose)
                    val index = nextIndex++
                    io.execute { save(dir, index, ts, w, h, depth, conf, intrinsics, pose) }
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

        private fun direct(values: FloatArray): FloatBuffer =
            ByteBuffer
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
