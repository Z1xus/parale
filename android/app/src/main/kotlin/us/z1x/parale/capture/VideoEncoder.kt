package us.z1x.parale.capture

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicLong

internal class VideoEncoder(
    name: String,
    format: MediaFormat,
    file: File,
    orientation: Int,
    private val handler: Handler,
    private val failed: (VideoEncoder, Exception) -> Unit,
) : MediaCodec.Callback() {
    private sealed interface State {
        data object AwaitingFormat : State
        class Muxing(val track: Int) : State
        class Draining(val track: Int?, val done: (Boolean) -> Unit) : State
        data object Released : State
    }

    private val codec = MediaCodec.createByCodecName(name)
    private val muxer: MediaMuxer

    @Volatile private var state: State = State.AwaitingFormat
    val input: Surface
    val written = AtomicLong()

    init {
        var output: MediaMuxer? = null
        try {
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            output = muxer
            muxer.setOrientationHint(orientation)
            codec.setCallback(this, handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            input = codec.createInputSurface()
        } catch (e: Exception) {
            runCatching { output?.release() }
            runCatching { codec.release() }
            throw e
        }
    }

    fun start() = codec.start()

    fun release() {
        state = State.Released
        handler.removeCallbacksAndMessages(this)
        runCatching { codec.release() }
        runCatching { muxer.release() }
        input.release()
    }

    fun drain(done: (Boolean) -> Unit) {
        handler.post {
            val track = (state as? State.Muxing)?.track
            state = State.Draining(track, done)
            handler.postDelayed({
                runCatching { codec.signalEndOfInputStream() }.onFailure { finish(false) }
            }, this, 200)
            handler.postDelayed({ finish(false) }, this, 3000)
        }
    }

    private fun finish(valid: Boolean) {
        val draining = state as? State.Draining ?: return
        state = State.Released
        runCatching { codec.stop() }
        val saved = draining.track != null && runCatching { muxer.stop() }.isSuccess
        release()
        draining.done(valid && saved)
    }

    private fun fail(e: Exception) {
        when (state) {
            is State.Draining -> finish(false)
            State.Released -> Unit
            else -> failed(this, e)
        }
    }

    override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

    override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
        val track = when (val current = state) {
            State.Released -> return
            State.AwaitingFormat -> null
            is State.Muxing -> current.track
            is State.Draining -> current.track
        }
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val buffer = checkNotNull(codec.getOutputBuffer(index))
                buffer.position(info.offset)
                buffer.limit(info.offset + info.size)
                muxer.writeSampleData(checkNotNull(track), buffer, info)
                written.addAndGet(info.size.toLong())
            }
        } catch (e: Exception) {
            return fail(e)
        } finally {
            runCatching { codec.releaseOutputBuffer(index, false) }
        }
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) finish(true)
    }

    override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
        val current = state
        if (current != State.AwaitingFormat && !(current is State.Draining && current.track == null)) return
        try {
            val track = muxer.addTrack(format)
            muxer.start()
            state = if (current is State.Draining) State.Draining(track, current.done) else State.Muxing(track)
        } catch (e: Exception) {
            fail(e)
        }
    }

    override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail(e)
}
