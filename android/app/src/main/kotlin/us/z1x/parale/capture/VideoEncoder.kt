package us.z1x.parale.capture

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import us.z1x.parale.core.FRAME_BYTES
import us.z1x.parale.core.SettingsState
import us.z1x.parale.core.VideoFps
import us.z1x.parale.core.VideoResolution

internal data class VideoMode(
    val codec: MediaCodecInfo,
    val mime: String,
    val size: Size,
    val range: Range<Int>,
    val bitrate: Int,
    val tenBit: Boolean = false,
) {
    fun format(shortGop: Boolean): MediaFormat = MediaFormat.createVideoFormat(mime, size.width, size.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, range.upper)
        setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, if (shortGop) 15f / range.upper else 1f)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (tenBit) {
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
    }
}

internal fun videoModes(c: CameraCharacteristics, map: StreamConfigurationMap, settings: SettingsState): List<VideoMode> {
    val width = if (settings.videoRes == VideoResolution.UHD_4K) 3840 else 1920
    val fps = if (settings.videoFps == VideoFps.FPS_60) 60 else 30
    val sizes = map.getOutputSizes(MediaCodec::class.java).orEmpty()
        .filter { it.width <= width }
        .sortedByDescending { it.width * it.height }
    val standard = listOf(Size(3840, 2160), Size(1920, 1080), Size(1280, 720), Size(640, 480))
    val ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        .filter { it.upper in 1..fps }
        .sortedByDescending { it.lower }
        .distinctBy { it.upper }
        .sortedByDescending { it.upper }
    val targets = sizes.flatMap { size ->
        val duration = runCatching { map.getOutputMinFrameDuration(MediaCodec::class.java, size) }.getOrNull() ?: return@flatMap emptyList()
        ranges.filter { duration <= 1_000_000_000L / it.upper + 1000 }.map { size to it }
    }
    val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
    val hlg = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in c.caps() &&
        profiles?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true
    val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder && !it.isAlias }
    val modes = mutableListOf<VideoMode>()
    for (mime in listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)) {
        for (codec in encoders) {
            if (codec.supportedTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val caps = runCatching { codec.getCapabilitiesForType(mime) }.getOrNull() ?: continue
            if (MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
            val video = caps.videoCapabilities ?: continue
            val tenBit = hlg && mime == MediaFormat.MIMETYPE_VIDEO_HEVC &&
                caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            val supported = targets.filter { (size, range) ->
                video.areSizeAndRateSupported(size.width, size.height, range.upper.toDouble())
            }
            val preferred = supported.filter { it.first in standard }.ifEmpty { supported.distinctBy { it.first }.take(3) }
            for ((size, range) in preferred) {
                val base = when {
                    size.width >= 3840 -> 60_000_000
                    size.width >= 1920 -> 20_000_000
                    size.width >= 1280 -> 10_000_000
                    else -> 4_000_000
                }
                val bitrate = video.bitrateRange.clamp(if (range.upper >= 60) base * 8 / 5 else base)
                val mode = VideoMode(codec, mime, size, range, bitrate)
                if (tenBit) modes += mode.copy(tenBit = true)
                modes += mode
            }
        }
    }
    return modes.sortedWith(
        compareByDescending<VideoMode> { it.codec.isHardwareAccelerated }
            .thenByDescending { it.size in standard }
            .thenByDescending { it.size.width * it.size.height }
            .thenByDescending { it.range.upper },
    )
}

internal class VideoEncoder(
    name: String,
    format: MediaFormat,
    file: File,
    framesFile: File,
    orientation: Int,
    private val handler: Handler,
    private val failed: (VideoEncoder, Exception) -> Unit,
) : MediaCodec.Callback() {
    private sealed interface State {
        data object AwaitingFormat : State
        class Muxing(val track: Int) : State
        class Draining(val track: Int?, val done: (VideoFrames?) -> Unit) : State
        data object Released : State
    }

    private val codec = MediaCodec.createByCodecName(name)
    private val muxer: MediaMuxer

    @Volatile private var state: State = State.AwaitingFormat
    val input: Surface
    val written = AtomicLong()
    private val frames: VideoFrames

    init {
        var output: MediaMuxer? = null
        try {
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            output = muxer
            muxer.setOrientationHint(orientation)
            codec.setCallback(this, handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            frames = VideoFrames(framesFile)
            try {
                input = codec.createInputSurface()
            } catch (e: Exception) {
                runCatching { frames.close() }
                throw e
            }
        } catch (e: Exception) {
            runCatching { output?.release() }
            runCatching { codec.release() }
            throw e
        }
    }

    fun start() = codec.start()

    fun frame(timestamp: Long, exposure: Long, skew: Long, focus: Float, iso: Int) {
        handler.post {
            if (state == State.Released) return@post
            try {
                frames.capture(timestamp, exposure, skew, focus, iso)
            } catch (e: Exception) {
                fail(e)
            }
        }
    }

    fun release() {
        state = State.Released
        handler.removeCallbacksAndMessages(this)
        runCatching { codec.release() }
        runCatching { muxer.release() }
        input.release()
        runCatching { frames.close() }
    }

    fun drain(done: (VideoFrames?) -> Unit) {
        handler.post {
            val track = (state as? State.Muxing)?.track
            state = State.Draining(track, done)
            handler.postDelayed({ finish(false) }, this, 3000)
            runCatching { codec.signalEndOfInputStream() }.onFailure { finish(false) }
        }
    }

    private fun finish(valid: Boolean) {
        val draining = state as? State.Draining ?: return
        state = State.Released
        runCatching { codec.stop() }
        val saved = draining.track != null && runCatching { muxer.stop() }.isSuccess
        val complete = valid && saved && runCatching { frames.finish() }.isSuccess
        release()
        draining.done(frames.takeIf { complete && it.count > 0 })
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
                frames.sample(info.presentationTimeUs * 1000)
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

internal class VideoFrames(file: File) {
    private companion object {
        const val MAX_PENDING = 120
        const val TIMESTAMP_TOLERANCE_NS = 1_000_000L
    }

    private val output = file.outputStream().buffered(65536)
    private val captures = ArrayDeque<ByteBuffer>()
    private val samples = ArrayDeque<Long>()
    var count = 0
        private set
    var unmatched = 0
        private set
    var startNs = 0L
        private set
    var endNs = 0L
        private set

    fun capture(timestamp: Long, exposure: Long, skew: Long, focus: Float, iso: Int) {
        captures.addLast(entry(timestamp, exposure, skew, focus, iso))
        match()
        if (captures.size > MAX_PENDING) captures.removeFirst()
    }

    fun sample(timestamp: Long) {
        samples.addLast(timestamp)
        match()
    }

    private fun entry(ts: Long, exposure: Long, skew: Long, focus: Float, iso: Int) = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        .putLong(ts).putLong(exposure).putLong(skew).putFloat(focus).putInt(iso)

    private fun match(final: Boolean = false) {
        while (samples.isNotEmpty()) {
            val ts = samples.first()
            while (captures.isNotEmpty() && captures.first().getLong(0) < ts - TIMESTAMP_TOLERANCE_NS) captures.removeFirst()
            if (captures.isEmpty() && !final && samples.size < MAX_PENDING) return
            val row = if (captures.isNotEmpty() && captures.first().getLong(0) <= ts + TIMESTAMP_TOLERANCE_NS) {
                captures.removeFirst()
            } else {
                unmatched++
                entry(ts, 0, 0, 0f, 0)
            }
            samples.removeFirst()
            val timestamp = row.getLong(0)
            check(timestamp > endNs)
            output.write(row.array())
            if (count == 0) startNs = timestamp
            count++
            endNs = timestamp
        }
    }

    fun finish() {
        match(final = true)
        close()
    }

    fun close() = output.close()
}
